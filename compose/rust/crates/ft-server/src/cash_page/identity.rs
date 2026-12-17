use super::snapshot::rows;
use crate::workspace_access::WorkspaceTx;
use ft_core::{json::canonical_digest, FtError, FtResult};
use serde::Serialize;
use serde_json::{json, Value};
use sqlx::{Decode, FromRow, Row, Type};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Serialize)]
struct Binding {
    id: i64,
    source: String,
    scope_kind: String,
    scope_key: String,
    kind: String,
    key: String,
    strength: String,
    evidence: Option<String>,
    strategy: String,
    coverage: String,
    revision: i64,
    created: String,
    updated: String,
}

impl<'a, R: Row> FromRow<'a, R> for Binding
where
    i64: Decode<'a, R::Database> + Type<R::Database>,
    String: Decode<'a, R::Database> + Type<R::Database>,
    Option<String>: Decode<'a, R::Database> + Type<R::Database>,
    &'static str: sqlx::ColumnIndex<R>,
{
    fn from_row(row: &'a R) -> Result<Self, sqlx::Error> {
        Ok(Self {
            id: row.try_get("id")?,
            source: row.try_get("source_type")?,
            scope_kind: row.try_get("source_scope_kind")?,
            scope_key: row.try_get("source_scope_key")?,
            kind: row.try_get("identity_kind")?,
            key: row.try_get("identity_key")?,
            strength: row.try_get("identity_strength")?,
            evidence: row.try_get("stable_evidence_key")?,
            strategy: row.try_get("strategy_version")?,
            coverage: row.try_get("coverage")?,
            revision: row.try_get("revision")?,
            created: row.try_get("created_at")?,
            updated: row.try_get("updated_at")?,
        })
    }
}

fn valid_digest(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|c| c.is_ascii_digit() || matches!(c, b'a'..=b'f'))
}

#[derive(Default)]
struct Documents {
    positions: BTreeMap<String, String>,
    pages: BTreeMap<(String, String, u64), String>,
}

impl Documents {
    fn include(&mut self, binding: &Binding) -> Option<()> {
        let raw: Value = serde_json::from_str(&binding.coverage).ok()?;
        if raw.is_null() {
            return Some(());
        }
        let fields = raw.as_object()?;
        for (key, value) in fields {
            let valid = match key.as_str() {
                "complete" | "start_inclusive" | "end_inclusive" => value.is_boolean(),
                "filters" | "page_fingerprints" => value
                    .as_object()
                    .is_some_and(|map| map.values().all(Value::is_string)),
                "start" | "end" | "evidence" | "time_precision" | "strategy_version"
                | "document_key" => value.is_string(),
                "page_total" => value.is_u64(),
                _ => return None,
            };
            if !valid && !value.is_null() {
                return None;
            }
        }
        if raw["document_key"].is_null() {
            return (raw["page_total"].is_null()
                && (raw["page_fingerprints"].is_null()
                    || raw["page_fingerprints"].as_object()?.is_empty()))
            .then_some(());
        }
        let doc = raw["document_key"].as_str().filter(|s| valid_digest(s))?;
        let total = raw["page_total"]
            .as_u64()
            .filter(|n| (1..=2000).contains(n))?;
        let pages = raw["page_fingerprints"]
            .as_object()
            .filter(|p| !p.is_empty())?;
        let scope = canonical_digest(&json!([
            "source-document-v1",
            binding.source,
            binding.strategy,
            doc
        ]));
        if binding.scope_kind == "file_local"
            && binding.kind == "file_occurrence"
            && binding.scope_key == scope
            && self
                .positions
                .insert(scope, binding.key.clone())
                .is_some_and(|old| old != binding.key)
        {
            return None;
        }
        for (number, fingerprint) in pages {
            let page = number.parse::<u64>().ok()?;
            if page == 0 || page > total || page.to_string() != *number {
                return None;
            }
            let digest = fingerprint.as_str().filter(|s| valid_digest(s))?;
            let key = (binding.strategy.clone(), doc.to_owned(), page);
            if self
                .pages
                .insert(key, digest.to_owned())
                .is_some_and(|old| old != digest)
            {
                return None;
            }
        }
        Some(())
    }
}

fn compatible(source: &str, bindings: &[Binding]) -> bool {
    let mut scopes = BTreeSet::new();
    let mut providers = BTreeSet::new();
    let mut evidence = BTreeSet::new();
    let mut documents = Documents::default();
    for b in bindings {
        if b.source != source || documents.include(b).is_none() {
            return false;
        }
        if b.scope_kind == "account" {
            scopes.insert(&b.scope_key);
            if b.kind == "provider_id" {
                providers.insert(&b.key);
            }
        }
        if let Some(key) = b.evidence.as_deref().filter(|s| !s.is_empty()) {
            evidence.insert(key);
        }
    }
    scopes.len() <= 1 && providers.len() <= 1 && evidence.len() <= 1
}

// 仅以当前绑定证明来源。旧草稿没有绑定时，不从可编辑原文恢复编号。
pub(super) async fn independent(
    tx: &mut WorkspaceTx,
    w: &str,
    id: i64,
) -> FtResult<Option<String>> {
    let Some((source,)) = rows!(
        tx,
        w,
        (String,),
        "SELECT COALESCE(source_type,'') FROM cash_transactions
          WHERE workspace_id=$1 AND id=$2 AND state='draft' AND deleted_at IS NULL",
        id
    )
    .pop() else {
        return Ok(None);
    };
    let bindings = rows!(tx,w,Binding,
        "SELECT CAST(id AS BIGINT) AS id,source_type,source_scope_kind,source_scope_key,identity_kind,identity_key,
            identity_strength,stable_evidence_key,strategy_version,CAST(coverage AS TEXT) AS coverage,revision,
            CAST(created_at AS TEXT) AS created_at,CAST(updated_at AS TEXT) AS updated_at
         FROM cash_source_bindings WHERE workspace_id=$1 AND transaction_id=$2 ORDER BY id",id);
    if !compatible(&source, &bindings) {
        return Ok(None);
    }
    // 完整身份键在工作区内唯一。另查其他活动流水是否占用了相同稳定证据。
    if !rows!(tx,w,(i64,),
        "SELECT CAST(b.transaction_id AS BIGINT) FROM cash_source_bindings a
         JOIN cash_source_bindings b ON b.workspace_id=a.workspace_id AND b.stable_evidence_key=a.stable_evidence_key
         JOIN cash_transactions t ON t.workspace_id=b.workspace_id AND t.id=b.transaction_id
         WHERE a.workspace_id=$1 AND a.transaction_id=$2 AND a.stable_evidence_key<>''
         AND b.transaction_id<>$2 AND t.deleted_at IS NULL LIMIT 1", id).is_empty() {return Ok(None);}
    let candidates = rows!(tx,w,(i64,i64,i64,i64),
        "SELECT CAST(c.id AS BIGINT),CAST(c.issue_id AS BIGINT),CAST(c.candidate_transaction_id AS BIGINT),c.expected_row_revision
         FROM cash_issue_candidates c JOIN cash_transaction_issues i ON i.workspace_id=c.workspace_id AND i.id=c.issue_id
         WHERE i.workspace_id=$1 AND i.transaction_id=$2 ORDER BY c.id",id);
    Ok(Some(canonical_digest(&json!([
        source, bindings, candidates
    ]))))
}
