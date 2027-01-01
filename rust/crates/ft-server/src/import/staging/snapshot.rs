use super::{encoded_size, expired, Entry, SESSION_LIMIT};
use crate::{
    import::{files::File, pages::Index, Plan, Prepared},
    parsed_document::Document,
};
use ft_core::{time::LedgerTime, FtError, FtResult};
use ft_import::{
    funding::{Group, Line, Part, Scan},
    SourceType,
};
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    sync::Arc,
    time::{Duration, Instant},
};

const VERSION: u8 = 27;

pub(super) fn digest(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

pub(super) fn encode(entry: &Entry) -> FtResult<Vec<u8>> {
    let payload = (VERSION, entry);
    let size = encoded_size(&payload, SESSION_LIMIT)?;
    let mut bytes = Vec::with_capacity(size);
    serde_json::to_writer(&mut bytes, &payload)
        .map_err(|_| FtError::internal("import_staging_encode_failed"))?;
    Ok(bytes)
}

// 与 Entry 的私有序列化顺序一致。修改结构时同时更换版本。
type StoredFile = (
    String,
    String,
    crate::import::files::FileOrder,
    Option<String>,
    Document,
);
type StoredGroup = (SourceType, String, String, usize, bool, Option<String>);
type StoredLine = (
    usize,
    usize,
    Option<String>,
    Vec<(Option<usize>, Option<String>)>,
);
type StoredEntry = (
    i64,
    Vec<StoredFile>,
    Vec<StoredGroup>,
    Vec<StoredLine>,
    HashMap<String, Option<i64>>,
    Option<Index>,
    Vec<Option<i64>>,
    Plan,
);

pub(super) fn decode(key: &str, bytes: &[u8], max_rows: usize) -> FtResult<Entry> {
    let (_, expected) = key.rsplit_once('/').ok_or_else(expired)?;
    if expected.len() != 64 {
        return Err(expired());
    }
    if bytes.len() > SESSION_LIMIT || digest(bytes) != expected {
        return Err(FtError::new(503, "import_session_storage_unavailable"));
    }
    let (version, (expires_micros, files, groups, lines, selections, online, accounts, plan)): (
        u8,
        StoredEntry,
    ) = serde_json::from_slice(bytes).map_err(|_| expired())?;
    if version != VERSION || lines.len() > max_rows {
        return Err(expired());
    }
    let mut remaining = max_rows;
    let files = files
        .into_iter()
        .map(|(reference, digest, order, issue, doc)| {
            let issue = match issue.as_deref() {
                None => None,
                Some("import_password_required") => Some("import_password_required"),
                Some("import_password_invalid") => Some("import_password_invalid"),
                Some("import_source_account_invalid") => Some("import_source_account_invalid"),
                Some("import_channel_unrecognized") => Some("import_channel_unrecognized"),
                Some("statement_unreadable") => Some("statement_unreadable"),
                _ => return Err(expired()),
            };
            let document = doc.unpack(remaining).map_err(|_| expired())?;
            remaining -= document.rows.len();
            if issue.is_none() != document.source_type.is_some() {
                return Err(expired());
            }
            Ok(Arc::new(File {
                reference,
                digest,
                order,
                issue,
                document,
            }))
        })
        .collect::<FtResult<Vec<_>>>()?;
    let groups: Vec<_> = groups
        .into_iter()
        .map(|(source, key, name, count, reusable, identifier)| Group {
            source,
            key,
            name,
            count,
            reusable,
            identifier,
        })
        .collect();
    let lines = lines
        .into_iter()
        .map(|(file, row, issue, parts)| {
            let doc = &files.get(file).ok_or_else(expired)?.document;
            let partial = doc.source_type == Some(SourceType::Alipay)
                && parts.iter().any(|(i, _)| i.is_some());
            if row >= doc.rows.len()
                || parts.iter().any(|(i, _)| match i {
                    Some(pos) => groups.get(*pos).map(|g| g.source) != doc.source_type,
                    None => !partial,
                })
            {
                return Err(expired());
            }
            let issue = match issue.as_deref() {
                None => None,
                Some("funding_unrecognized") => Some("funding_unrecognized"),
                _ => return Err(expired()),
            };
            let parts = parts
                .into_iter()
                .map(|(group, amount)| Part { group, amount })
                .collect();
            Ok(Line {
                file,
                row,
                issue,
                parts,
            })
        })
        .collect::<FtResult<Vec<_>>>()?;
    if (!plan.outcomes.is_empty()
        && (plan.outcomes.len() != lines.len() || accounts.len() != groups.len()))
        || plan.rows.iter().any(|r| {
            r.index >= lines.len()
                || r.assigned
                    .parts
                    .iter()
                    .map(|part| part.group)
                    .ne(lines[r.index].parts.iter().map(|part| part.group))
        })
    {
        return Err(expired());
    }
    let start = Instant::now();
    let ttl = expires_micros.saturating_sub(LedgerTime::now().micros());
    if !(1..=1_800_000_000).contains(&ttl) {
        return Err(expired());
    }
    let mut entry = Entry {
        data: Arc::new(Prepared {
            _staging_read: None,
            files,
            scan: Scan { groups, lines },
            selections,
        }),
        plan: Arc::new(plan),
        online: None,
        accounts,
        expires_micros,
        expires_at: start + Duration::from_micros(ttl as u64),
    };
    if let Some(mut index) = online {
        index.restore_groups(&entry)?;
        entry.online = Some(Arc::new(index));
    }
    Ok(entry)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn old_online_snapshot_recovers_review_groups() {
        let mut entry = super::super::tests::entry();
        entry.expires_micros = LedgerTime::now().micros() + 100_000_000;
        let mut index = Index::new(&entry, vec![], Default::default()).unwrap();
        index.names.insert(7, "account".into());
        entry.online = Some(Arc::new(index));
        let mut old = serde_json::to_value((VERSION, &entry)).unwrap();
        old[1][5].as_object_mut().unwrap().remove("groups").unwrap();
        let bytes = serde_json::to_vec(&old).unwrap();
        let restored = decode(&format!("id/{}", digest(&bytes)), &bytes, 100).unwrap();
        let index = restored.online.unwrap();
        assert_eq!(index.names[&7], "account");
        assert_eq!(
            serde_json::to_value(&*index).unwrap()["groups"]["draft"],
            serde_json::json!([])
        );
    }

    #[test]
    fn snapshot_survives_restart_and_rejects_other_versions() {
        let mut entry = super::super::tests::entry();
        entry.expires_micros = LedgerTime::now().micros() + 100_000_000;
        let encoded = encode(&entry).unwrap();
        let key = format!("id/{}", digest(&encoded));
        let copy = decode(&key, &encoded, 100).unwrap();
        assert_eq!(entry.expires_micros, copy.expires_micros);
        assert!(decode("id/other", &encoded, 100).is_err());
        assert!(decode(&key, &encoded[1..], 100).is_err());
        let old = serde_json::to_vec(&(VERSION - 1, &entry)).unwrap();
        assert!(decode(&format!("id/{}", digest(&old)), &old, 100).is_err());
        entry.expires_micros = 1;
        let expired = encode(&entry).unwrap();
        assert_eq!(
            decode(&format!("id/{}", digest(&expired)), &expired, 100)
                .err()
                .unwrap()
                .status,
            410
        );
    }
}
