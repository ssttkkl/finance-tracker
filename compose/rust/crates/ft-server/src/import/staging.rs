use super::{Entry, WorkspaceTx};
use crate::parsed_document::document;
use ft_core::{money::Money, FtError, FtResult};
use serde::{ser::SerializeSeq, Serialize, Serializer};
use std::{
    collections::HashMap,
    io,
    sync::{Arc, Mutex},
    time::Instant,
};

mod r2;
mod snapshot;
pub(crate) use r2::R2;
fn expired() -> FtError {
    FtError::new(410, "import_batch_expired")
}

pub(super) fn read_amount<'de, D: serde::Deserializer<'de>>(
    d: D,
) -> Result<Option<Money>, D::Error> {
    use serde::Deserialize;
    Option::<String>::deserialize(d)?
        .map(|s| {
            Money::from_stored_text(&s).map_err(|_| serde::de::Error::custom("invalid amount"))
        })
        .transpose()
}

const DOCUMENT_LIMIT: usize = 25 * 1024 * 1024;
const SESSION_LIMIT: usize = 128 * 1024 * 1024;
const MEMORY_LIMIT: usize = 256 * 1024 * 1024;

struct Counter {
    used: usize,
    limit: usize,
}

impl io::Write for Counter {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.len() > self.limit - self.used {
            return Err(io::Error::other("import_session_draft_too_large"));
        }
        self.used += bytes.len();
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn encoded_size(value: &impl Serialize, limit: usize) -> FtResult<usize> {
    let mut writer = Counter { used: 0, limit };
    serde_json::to_writer(&mut writer, value).map_err(|err| {
        if err.is_io() {
            FtError::new(422, "import_session_draft_too_large")
        } else {
            FtError::internal("import_staging_encode_failed")
        }
    })?;
    Ok(writer.used)
}

pub(super) fn amount<S: Serializer>(
    value: &Option<Money>,
    serializer: S,
) -> Result<S::Ok, S::Error> {
    value.map(|m| m.canonical_text()).serialize(serializer)
}

pub(super) fn check_document(doc: &ft_import::ParsedDocument) -> FtResult<()> {
    encoded_size(&document(doc), DOCUMENT_LIMIT).map(|_| ())
}

struct Lines<'a>(&'a [ft_import::funding::Line]);
impl Serialize for Lines<'_> {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        let mut seq = serializer.serialize_seq(Some(self.0.len()))?;
        for line in self.0 {
            let parts = line
                .parts
                .iter()
                .map(|p| (p.group, &p.amount))
                .collect::<Vec<_>>();
            seq.serialize_element(&(line.file, line.row, line.issue, parts))?;
        }
        seq.end()
    }
}

impl Serialize for Entry {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        let files = self
            .data
            .files
            .iter()
            .map(|file| {
                (
                    &file.reference,
                    &file.digest,
                    file.order,
                    file.issue,
                    document(&file.document),
                )
            })
            .collect::<Vec<_>>();
        let groups = self
            .data
            .scan
            .groups
            .iter()
            .map(|g| {
                (
                    g.source,
                    &g.key,
                    &g.name,
                    g.count,
                    g.reusable,
                    &g.identifier,
                )
            })
            .collect::<Vec<_>>();
        (
            self.expires_micros,
            files,
            groups,
            Lines(&self.data.scan.lines),
            &self.data.selections,
            self.online.as_deref(),
            &self.accounts,
            &*self.plan,
        )
            .serialize(serializer)
    }
}

fn rejected_commit(code: &str) -> bool {
    // PostgreSQL 约束、回滚与触发器拒绝，SQLite 扩展错误码的低八位为 BUSY、LOCKED 或 CONSTRAINT。
    code.starts_with("23") && code.len() == 5
        || matches!(code, "40001" | "40P01" | "P0001")
        || code.len() < 5
            && code
                .parse::<u32>()
                .is_ok_and(|n| matches!(n & 255, 5 | 6 | 19))
}

#[derive(Clone, Default)]
pub struct Staging {
    r2: Option<Arc<R2>>,
    max_rows: usize,
    inner: Arc<Mutex<HashMap<String, (Entry, usize)>>>,
}

pub(super) struct Pending {
    pub key: String,
    entry: Entry,
    bytes: Option<Vec<u8>>,
}
impl Staging {
    pub(crate) fn new(config: &crate::config::Config) -> Self {
        Self {
            r2: config.r2.clone(),
            max_rows: config.max_rows,
            ..Self::default()
        }
    }
    pub(super) async fn prepare(&self, key: String, entry: Entry) -> FtResult<Pending> {
        if self.r2.is_none() {
            return Ok(Pending {
                key,
                entry,
                bytes: None,
            });
        }
        crate::diagnostics::blocking(move || {
            let bytes = snapshot::encode(&entry)?;
            // 两库 staged_key 上限为 128 字符，远端只需要随机版本和完整摘要。
            let key = format!("{}/{}", uuid::Uuid::new_v4(), snapshot::digest(&bytes));
            debug_assert!(key.len() <= 128);
            Ok(Pending {
                key,
                entry,
                bytes: Some(bytes),
            })
        })
        .await
        .map_err(|_| FtError::internal("import_staging_encode_failed"))?
    }

    pub(super) async fn publish(
        &self,
        tx: WorkspaceTx,
        next: Option<Pending>,
        previous: Option<&str>,
    ) -> FtResult<()> {
        let mut staged = None;
        if let Some(Pending { key, entry, bytes }) = next {
            let expires = entry.expires_at;
            if expires <= Instant::now() {
                return Err(expired());
            }
            match (&self.r2, bytes) {
                (Some(remote), Some(body)) => remote.put(&key, body, entry.expires_micros).await?,
                (None, None) => self.put(&key, entry).await?,
                _ => return Err(FtError::internal("import_staging_encode_failed")),
            }
            if expires <= Instant::now() {
                self.remove(&key).await;
                return Err(expired());
            }
            staged = Some(key);
        }
        let committed = match tx {
            WorkspaceTx::Sqlite(db) => db.commit().await,
            WorkspaceTx::Postgres(db) => db.commit().await,
        };
        if let Err(error) = committed {
            // 连接断开时可能已提交，不能移除数据库仍在引用的版本。
            if let (Some(key), Some(db)) = (staged, error.as_database_error()) {
                if db.code().is_some_and(|code| rejected_commit(&code)) {
                    self.remove(&key).await;
                }
            }
            return Err(super::diagnostic::storage(&error)
                .unwrap_or_else(|| FtError::new(503, "storage_unavailable")));
        }
        if let Some(key) = previous {
            self.remove(key).await;
        }
        Ok(())
    }

    async fn put(&self, key: &str, entry: Entry) -> FtResult<()> {
        let (entry, bytes) = crate::diagnostics::blocking(move || {
            encoded_size(&entry, SESSION_LIMIT).map(|bytes| (entry, bytes))
        })
        .await
        .map_err(|_| FtError::internal("import_staging_encode_failed"))??;
        self.reserve(key, entry, bytes, MEMORY_LIMIT)
    }

    #[cfg(test)]
    fn put_with_limit(&self, key: &str, entry: Entry, limit: usize) -> FtResult<()> {
        let bytes = encoded_size(&entry, SESSION_LIMIT)?;
        self.reserve(key, entry, bytes, limit)
    }

    fn reserve(&self, key: &str, entry: Entry, bytes: usize, limit: usize) -> FtResult<()> {
        let mut entries = self.inner.lock().expect("staging mutex");
        let now = Instant::now();
        if entry.expires_at <= now {
            return Err(FtError::new(410, "import_batch_expired"));
        }
        entries.retain(|_, (entry, _)| entry.expires_at > now);
        if entries.contains_key(key) {
            return Err(FtError::conflict("session_changed"));
        }
        if entries.values().map(|(_, size)| size).sum::<usize>() + bytes > limit {
            return Err(FtError::new(503, "import_session_capacity_exceeded"));
        }
        entries.insert(key.to_owned(), (entry, bytes));
        Ok(())
    }

    pub(super) async fn get(&self, key: &str) -> FtResult<Entry> {
        if let Some(remote) = &self.r2 {
            let permit = tokio::time::timeout(
                std::time::Duration::from_secs(1),
                remote.reads.clone().acquire_owned(),
            )
            .await
            .ok()
            .and_then(Result::ok)
            .ok_or_else(|| FtError::new(503, "import_session_capacity_exceeded"))?;
            let bytes = remote.get(key).await?;
            let max = self.max_rows;
            let key = key.to_owned();
            return crate::diagnostics::blocking(move || {
                let mut entry = snapshot::decode(&key, &bytes, max)?;
                Arc::get_mut(&mut entry.data)
                    .ok_or_else(|| FtError::internal("import_staging_decode_failed"))?
                    ._staging_read = Some(permit);
                Ok(entry)
            })
            .await
            .map_err(|_| FtError::internal("import_staging_decode_failed"))?;
        }
        self.local(key)
    }
    fn local(&self, key: &str) -> FtResult<Entry> {
        self.inner
            .lock()
            .expect("staging mutex")
            .get(key)
            .filter(|(entry, _)| entry.expires_at > Instant::now())
            .map(|(entry, _)| entry.clone())
            .ok_or_else(|| FtError::new(410, "import_batch_expired"))
    }

    pub(super) async fn remove(&self, key: &str) {
        if let Some(remote) = &self.r2 {
            return remote.remove(key).await;
        }
        self.inner.lock().expect("staging mutex").remove(key);
    }

    fn sweep_page(&self, page: usize) -> usize {
        let mut entries = self.inner.lock().expect("staging mutex");
        let now = Instant::now();
        let keys: Vec<_> = entries
            .iter()
            .filter(|(_, (entry, _))| entry.expires_at <= now)
            .take(page)
            .map(|(key, _)| key.clone())
            .collect();
        let removed: Vec<_> = keys.iter().filter_map(|key| entries.remove(key)).collect();
        drop(entries);
        removed.len()
    }

    pub(crate) fn start_cleanup(
        &self,
        interval: std::time::Duration,
        page: usize,
    ) -> tokio::task::JoinHandle<()> {
        let store = self.clone();
        tokio::spawn(async move {
            loop {
                tokio::time::sleep(interval).await;
                if let Some(remote) = &store.r2 {
                    if remote.sweep(page).await.is_err() {
                        tracing::warn!("导入暂存清理未完成");
                    }
                    continue;
                }
                while store.sweep_page(page) == page {
                    tokio::task::yield_now().await;
                }
            }
        })
    }

    pub async fn currencies(&self, key: &str) -> FtResult<Vec<String>> {
        let entry = self.get(key).await?;
        Ok(entry
            .data
            .files
            .iter()
            .flat_map(|file| &file.document.rows)
            .filter(|row| row.issue.is_none())
            .map(|row| row.currency.as_str())
            .collect::<std::collections::BTreeSet<_>>()
            .into_iter()
            .map(str::to_owned)
            .collect())
    }

    pub async fn row_count(&self, key: Option<&str>) -> FtResult<Option<usize>> {
        let Some(key) = key else { return Ok(None) };
        match self.get(key).await {
            Ok(entry) => Ok(Some(entry.data.scan.lines.len())),
            Err(e) if e.status == 410 => Ok(None),
            Err(e) => Err(e),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::import::{Plan, Prepared};
    use std::time::Duration;

    pub(super) fn entry() -> Entry {
        Entry {
            data: Arc::new(Prepared {
                _staging_read: None,
                files: vec![],
                selections: Default::default(),
                scan: Default::default(),
            }),
            plan: Arc::new(Plan::default()),
            accounts: vec![],
            online: None,
            expires_at: Instant::now() + Duration::from_secs(60),
            expires_micros: 123456,
        }
    }

    #[tokio::test]
    async fn sweeps_pages_without_new_requests() {
        let store = Staging::default();
        for key in ["a", "b", "c", "live"] {
            store.put_with_limit(key, entry(), MEMORY_LIMIT).unwrap();
        }
        for key in ["a", "b", "c"] {
            store
                .inner
                .lock()
                .unwrap()
                .get_mut(key)
                .unwrap()
                .0
                .expires_at = Instant::now();
        }
        assert_eq!(store.sweep_page(1), 1);
        assert_eq!(store.inner.lock().unwrap().len(), 3);
        let cleanup = store.start_cleanup(Duration::from_millis(10), 1);
        tokio::time::timeout(Duration::from_secs(1), async {
            while store.inner.lock().unwrap().len() > 1 {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .unwrap();
        assert!(store.local("live").is_ok());
        cleanup.abort();
    }

    #[test]
    fn staging_keeps_transfer_skip_reason_and_source_position_private() {
        let text = "微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-01-31 18:47:09,转账,朋友,午饭,,7.40,银行卡,转账成功,WX01,M01,";
        let mut doc = ft_import::csv_source::parse_bytes(text.as_bytes()).unwrap();
        doc.position = Some(ft_import::SourcePosition::WorksheetRow(12));
        doc.rows[0].card = Some("6225****1234".into());
        assert!(doc.rows[0].issue == Some(ft_import::RowIssue::Direction));
        let public = serde_json::to_value(&doc.rows[0]).unwrap();
        for key in ["original", "card", "issue"] {
            assert!(public.get(key).is_none());
        }
        let bytes = serde_json::to_vec(&document(&doc)).unwrap();
        assert_eq!(
            encoded_size(&document(&doc), DOCUMENT_LIMIT).unwrap(),
            bytes.len()
        );
        let decode = || serde_json::from_slice::<crate::parsed_document::Document>(&bytes).unwrap();
        assert_eq!(
            decode().unpack(0).unwrap_err().code,
            "import_rows_too_large"
        );
        let copy = decode().unpack(1).unwrap();
        assert!(matches!(
            copy.position,
            Some(ft_import::SourcePosition::WorksheetRow(12))
        ));
        assert!(copy.rows[0].issue == Some(ft_import::RowIssue::Direction));
        assert_eq!(copy.rows[0].card, doc.rows[0].card);
        assert_eq!(copy.rows[0].original, doc.rows[0].original);
        assert_eq!(serde_json::to_vec(&document(&copy)).unwrap(), bytes);
    }

    #[test]
    fn actual_encoded_bytes_include_escaping_and_preview() {
        let payload = "换行\n".repeat(40);
        let size = serde_json::to_vec(&payload).unwrap().len();
        assert_eq!(encoded_size(&payload, size).unwrap(), size);
        let err = encoded_size(&payload, size - 1).unwrap_err();
        assert_eq!(
            (err.status, err.code),
            (422, "import_session_draft_too_large")
        );
        let mut item = entry();
        let empty = encoded_size(&item, SESSION_LIMIT).unwrap();
        item.plan = Arc::new(Plan {
            preview_input_id: None,
            relations: Default::default(),
            rows: vec![],
            outcomes: vec![super::super::Outcome::Repeated],
        });
        assert!(encoded_size(&item, empty).is_err());
    }

    #[test]
    fn ambiguous_commit_cannot_discard_either_version() {
        for code in ["08007", "40003", "57P01", "10"] {
            assert!(!rejected_commit(code));
        }
        for code in ["23503", "40001", "P0001", "787", "5", "6", "517"] {
            assert!(rejected_commit(code));
        }
    }

    #[tokio::test]
    async fn rejected_commit_releases_new_key_and_retains_old() {
        let store = Staging::default();
        let budget = encoded_size(&entry(), SESSION_LIMIT).unwrap() * 2;
        store.put_with_limit("old", entry(), budget).unwrap();
        let pool = sqlx::SqlitePool::connect("sqlite::memory:").await.unwrap();
        let mut tx = pool.begin().await.unwrap();
        sqlx::raw_sql(
            "CREATE TABLE parent (id INTEGER PRIMARY KEY);
            CREATE TABLE child (id INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED);
            INSERT INTO child VALUES (1);",
        )
        .execute(&mut *tx)
        .await
        .unwrap();
        let result = super::super::diagnostic::preparing("file_read", async {
            store
                .publish(
                    WorkspaceTx::Sqlite(tx),
                    Some(store.prepare("new".into(), entry()).await.unwrap()),
                    Some("old"),
                )
                .await?;
            Ok(axum::Json(()))
        })
        .await;
        let error = result.unwrap_err().0;
        assert_eq!(error.status, 500);
        let details = error.details.unwrap();
        assert!(details.get("commit_state").is_none());
        assert_eq!(details["diagnostic"]["stage"], "file_read");
        assert!(store.local("old").is_ok());
        assert!(store.local("new").is_err());
        store.put_with_limit("retry", entry(), budget).unwrap();
    }

    #[tokio::test]
    async fn busy_sqlite_commit_does_not_consume_capacity() {
        let path = std::env::temp_dir().join(format!("ft-{}.db", uuid::Uuid::new_v4()));
        let options = sqlx::sqlite::SqliteConnectOptions::new()
            .filename(&path)
            .create_if_missing(true)
            .journal_mode(sqlx::sqlite::SqliteJournalMode::Delete)
            .busy_timeout(Duration::from_millis(25));
        let pool = sqlx::SqlitePool::connect_with(options).await.unwrap();
        sqlx::query("CREATE TABLE sample (value INTEGER)")
            .execute(&pool)
            .await
            .unwrap();
        let mut reader = pool.begin().await.unwrap();
        sqlx::query("SELECT * FROM sample")
            .fetch_all(&mut *reader)
            .await
            .unwrap();
        let mut writer = pool.begin_with("BEGIN IMMEDIATE").await.unwrap();
        sqlx::query("INSERT INTO sample VALUES (1)")
            .execute(&mut *writer)
            .await
            .unwrap();
        let store = Staging::default();
        let result = super::super::diagnostic::preparing("row_planning", async {
            store
                .publish(
                    WorkspaceTx::Sqlite(writer),
                    Some(store.prepare("blocked".into(), entry()).await.unwrap()),
                    None,
                )
                .await?;
            Ok(axum::Json(()))
        })
        .await;
        reader.rollback().await.unwrap();
        pool.close().await;
        std::fs::remove_file(path).unwrap();
        let error = result.unwrap_err().0;
        assert_eq!(error.status, 503);
        let details = error.details.unwrap();
        assert!(details.get("commit_state").is_none());
        assert_eq!(details["diagnostic"]["stage"], "row_planning");
        assert!(store.local("blocked").is_err());
    }

    #[test]
    fn concurrent_publications_share_one_budget() {
        let store = Staging::default();
        let budget = encoded_size(&entry(), SESSION_LIMIT).unwrap();
        let barrier = Arc::new(std::sync::Barrier::new(4));
        let jobs: Vec<_> = (0..4)
            .map(|i| {
                let store = store.clone();
                let barrier = barrier.clone();
                std::thread::spawn(move || {
                    barrier.wait();
                    store.put_with_limit(&i.to_string(), entry(), budget)
                })
            })
            .collect();
        let results: Vec<_> = jobs.into_iter().map(|j| j.join().unwrap()).collect();
        assert_eq!(results.iter().filter(|r| r.is_ok()).count(), 1);
        assert!(results
            .into_iter()
            .filter_map(Result::err)
            .all(|e| e.status == 503));
    }

    #[tokio::test]
    async fn rejected_publication_keeps_the_previous_version() {
        let store = Staging::default();
        let original = entry();
        let budget = encoded_size(&original, SESSION_LIMIT).unwrap();
        store
            .put_with_limit("one", original.clone(), budget)
            .unwrap();
        assert_eq!(
            store
                .put_with_limit("one", original.clone(), budget)
                .unwrap_err()
                .status,
            409
        );
        let error = store
            .put_with_limit("two", original.clone(), budget)
            .unwrap_err();
        assert_eq!(
            (error.status, error.code),
            (503, "import_session_capacity_exceeded")
        );
        assert!(store.local("one").is_ok());
        assert!(store.local("two").is_err());
        store.remove("one").await;
        store.put_with_limit("two", original, budget).unwrap();
    }
}
