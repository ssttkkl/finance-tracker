use super::SESSION_LIMIT;
use ft_core::{time::LedgerTime, FtError, FtResult};
use futures_util::TryStreamExt;
use object_store::{
    aws::{AmazonS3, AmazonS3Builder, S3ConditionalPut},
    client::{HttpClient, HttpConnector},
    list::{PaginatedListOptions, PaginatedListStore},
    path::Path,
    Attribute, ClientOptions, GetOptions, ObjectStore, ObjectStoreExt, PutMode, PutOptions,
    RetryConfig,
};
use std::time::Duration;

pub(crate) struct R2 {
    pub(super) reads: std::sync::Arc<tokio::sync::Semaphore>,
    bucket: AmazonS3,
    prefix: String,
}

fn invalid() -> FtError {
    FtError::new(500, "import_session_storage_config_invalid")
}
fn unavailable() -> FtError {
    FtError::new(503, "import_session_storage_unavailable")
}
fn expiry() -> Attribute {
    Attribute::Metadata("expires-at".into())
}

#[derive(Debug)]
struct Transport(reqwest::Client);
impl HttpConnector for Transport {
    fn connect(&self, _: &ClientOptions) -> object_store::Result<HttpClient> {
        Ok(HttpClient::new(self.0.clone()))
    }
}

impl R2 {
    pub(crate) fn load(env: impl Fn(&str) -> Option<String>) -> FtResult<Self> {
        let required = |key| {
            env(key)
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty())
                .ok_or_else(invalid)
        };
        let endpoint = required("FT_R2_ENDPOINT")?;
        let uri = endpoint.parse::<axum::http::Uri>().map_err(|_| invalid())?;
        let url = reqwest::Url::parse(&endpoint).map_err(|_| invalid())?;
        if url.scheme() != "https"
            || !url.has_host()
            || url.fragment().is_some()
            || uri.authority().is_none_or(|a| a.as_str().contains('@'))
            || uri.path() != "/"
            || uri.query().is_some()
            || endpoint.contains('\\')
        {
            return Err(invalid());
        }
        let prefix = env("FT_R2_PREFIX").unwrap_or_else(|| "cash-import".into());
        let prefix = prefix.trim().trim_matches('/');
        let bucket = required("FT_R2_BUCKET")?;
        let region = env("FT_R2_REGION").unwrap_or_else(|| "auto".into());
        let clean = |s: &str| {
            !s.is_empty()
                && s.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b))
        };
        if !prefix.split('/').all(clean) || !clean(&region) || !bucket.split('.').all(clean) {
            return Err(invalid());
        }
        let http = reqwest::Client::builder()
            .https_only(true)
            .redirect(reqwest::redirect::Policy::none())
            .no_gzip()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(30))
            .build()
            .map_err(|_| invalid())?;
        let bucket = AmazonS3Builder::new()
            .with_bucket_name(bucket)
            .with_disable_bulk_delete(true)
            .with_region(region)
            .with_endpoint(endpoint.trim_end_matches('/'))
            .with_access_key_id(required("FT_R2_ACCESS_KEY_ID")?)
            .with_secret_access_key(required("FT_R2_SECRET_ACCESS_KEY")?)
            .with_http_connector(Transport(http))
            .with_conditional_put(S3ConditionalPut::ETagMatch)
            .with_retry(RetryConfig {
                max_retries: 0,
                ..Default::default()
            })
            .build()
            .map_err(|_| invalid())?;
        Ok(Self {
            reads: std::sync::Arc::new(tokio::sync::Semaphore::new(4)),
            bucket,
            prefix: format!("{prefix}/parsed/"),
        })
    }

    fn path(&self, key: &str) -> Path {
        Path::from(format!(
            "{}{}/session",
            self.prefix,
            super::snapshot::digest(key.as_bytes())
        ))
    }

    pub(super) async fn put(&self, key: &str, body: Vec<u8>, expires: i64) -> FtResult<()> {
        let deadline = LedgerTime::from_micros(expires)?
            .utc()
            .to_rfc3339_opts(chrono::SecondsFormat::Micros, true);
        let options = PutOptions {
            mode: PutMode::Create,
            attributes: [
                (expiry(), deadline),
                (Attribute::ContentType, "application/json".to_owned()),
            ]
            .into_iter()
            .collect(),
            ..Default::default()
        };
        self.bucket
            .put_opts(&self.path(key), body.into(), options)
            .await
            .map_err(|err| match err {
                object_store::Error::AlreadyExists { .. }
                | object_store::Error::Precondition { .. } => FtError::conflict("session_changed"),
                _ => unavailable(),
            })?;
        Ok(())
    }

    pub(super) async fn get(&self, key: &str) -> FtResult<Vec<u8>> {
        let response = self
            .bucket
            .get(&self.path(key))
            .await
            .map_err(|err| match err {
                object_store::Error::NotFound { .. } => super::expired(),
                _ => unavailable(),
            })?;
        let size = response.meta.size;
        if size > SESSION_LIMIT as u64 || response.meta.e_tag.as_deref().is_none_or(str::is_empty) {
            return Err(unavailable());
        }
        let mut bytes = Vec::with_capacity(size as usize);
        let mut stream = response.into_stream();
        while let Some(chunk) = stream.try_next().await.map_err(|_| unavailable())? {
            if bytes.len() + chunk.len() > size as usize {
                return Err(unavailable());
            }
            bytes.extend_from_slice(&chunk);
        }
        if bytes.len() != size as usize {
            return Err(unavailable());
        }
        Ok(bytes)
    }

    pub(super) async fn remove(&self, key: &str) {
        if self.bucket.delete(&self.path(key)).await.is_err() {
            tracing::warn!("导入暂存删除失败，等待到期清理");
        }
    }

    fn owns(&self, path: &Path) -> bool {
        path.as_ref()
            .strip_prefix(&self.prefix)
            .and_then(|s| s.strip_suffix("/session"))
            .is_some_and(|id| {
                id.len() == 64
                    && id
                        .bytes()
                        .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            })
    }

    async fn cleanup_object(&self, path: &Path) -> FtResult<()> {
        if !self.owns(path) {
            return Ok(());
        }
        let head = match self
            .bucket
            .get_opts(
                path,
                GetOptions {
                    head: true,
                    ..Default::default()
                },
            )
            .await
        {
            Ok(value) => value,
            Err(object_store::Error::NotFound { .. }) => return Ok(()),
            Err(_) => return Err(unavailable()),
        };
        let limit = head
            .meta
            .last_modified
            .timestamp_micros()
            .saturating_add(1_800_000_000);
        let deadline = head
            .attributes
            .get(&expiry())
            .and_then(|s| LedgerTime::parse_stored_text(s.as_ref()).ok())
            .map_or(limit, |t| t.micros().min(limit));
        if LedgerTime::now().micros() >= deadline {
            self.bucket.delete(path).await.map_err(|_| unavailable())?;
        }
        Ok(())
    }

    pub(super) async fn sweep(&self, page: usize) -> FtResult<()> {
        let page = page.min(1000);
        let mut cursor = None;
        let mut failed = false;
        loop {
            let list = self
                .bucket
                .list_paginated(
                    Some(&self.prefix),
                    PaginatedListOptions {
                        max_keys: Some(page),
                        page_token: cursor.clone(),
                        ..Default::default()
                    },
                )
                .await
                .map_err(|_| unavailable())?;
            if list.result.objects.len() > page
                || list
                    .page_token
                    .as_ref()
                    .is_some_and(|s| s.is_empty() || Some(s) == cursor.as_ref())
            {
                return Err(unavailable());
            }
            for object in list.result.objects {
                failed |= self.cleanup_object(&object.location).await.is_err();
            }
            cursor = list.page_token;
            if cursor.is_none() {
                break;
            }
        }
        if failed {
            Err(unavailable())
        } else {
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests;
