//! 无编号流水的出现位置只用于复导。跨文件增加正式流水必须有可比较的完整范围。
use super::{storage, AppState, Db, Entry, Line, Outcome, PlannedRow, WorkspaceTx};
use ft_core::{FtError, FtResult, LedgerTime};
use ft_import::identity::{valid_provider_id, PROVIDER_PREFIX};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};

const STRATEGY: &str = "bank-occurrences-v1";
struct Scope<'a> {
    source: &'a str,
    account: &'a str,
    key: String,
}

fn scope<'a>(entry: &'a Entry, line: &Line) -> Option<Scope<'a>> {
    let group = &entry.data.scan.groups[line.parts.first()?.group?];
    group.identifier.as_ref()?;
    let (source, row) = entry.row(line);
    if valid_provider_id(&row.provider_id).is_some() {
        return None;
    }
    let account = group.key.as_str();
    let mut hash = Sha256::new();
    for field in [
        STRATEGY,
        source,
        account,
        &row.occurred_at,
        &row.amount,
        &row.currency,
    ] {
        hash.update(field.as_bytes());
        hash.update([0]);
    }
    Some(Scope {
        source,
        account,
        key: format!("{:x}", hash.finalize()),
    })
}

#[derive(Default)]
struct Prior {
    keys: HashSet<String>,
    incomplete: bool,
}

impl Prior {
    fn include(&mut self, id: String, complete: bool) {
        self.keys.insert(id);
        self.incomplete |= !complete;
    }
    fn can_extend(&self, current: &HashSet<String>) -> bool {
        !self.incomplete && self.keys.is_subset(current)
    }
}

// 旧绑定必须能证明这笔流水所在的自然日完整，不能单凭 complete 或某个文件的首尾行推断。
fn covers(value: &serde_json::Value, time: Option<&str>) -> bool {
    let parse = |field: &str| {
        value[field]
            .as_str()
            .and_then(|s| LedgerTime::parse_stored_text(s).ok())
    };
    let (Some(at), Some(start), Some(end)) = (
        time.and_then(|s| LedgerTime::parse_stored_text(s).ok()),
        parse("start"),
        parse("end"),
    ) else {
        return false;
    };
    value["complete"] == true
        && value["start_inclusive"] == true
        && value["end_inclusive"] == false
        && value["time_precision"] == "day"
        && value["strategy_version"] == "bank-table-coverage-v1"
        && value["filters"] == json!({"export_type":"all"})
        && value["evidence"] == "bank-declared-range-sequence-v1"
        && (start.micros()..end.micros()).contains(&at.micros())
}

async fn existing(
    state: &AppState,
    workspace: &str,
    keys: &[String],
) -> FtResult<HashMap<String, Prior>> {
    if keys.is_empty() {
        return Ok(HashMap::new());
    }
    // 只读取本次触及的候选集合，已删除的流水不参与计数。
    macro_rules! select {
        ($pool:expr,$list:literal,$keys:expr) => {
            sqlx::query_as::<_,(String,String,String,Option<String>)>(concat!(
                "SELECT b.stable_evidence_key,b.identity_key,CAST(b.coverage AS TEXT),CAST(t.occurred_at AS TEXT)
                 FROM cash_source_bindings b JOIN cash_transactions t ON t.workspace_id=b.workspace_id AND t.id=b.transaction_id
                 WHERE b.workspace_id=$1 AND b.strategy_version=$2 AND t.deleted_at IS NULL AND b.stable_evidence_key ",$list))
                 .bind(workspace).bind(STRATEGY).bind($keys).fetch_all($pool).await.map_err(storage)?
        }
    }
    let rows = match &state.db {
        Db::Sqlite(pool) => select!(
            pool,
            "IN (SELECT value FROM json_each($3))",
            json!(keys).to_string()
        ),
        Db::Postgres(pool) => select!(pool, "= ANY($3)", keys),
    };
    let mut prior = HashMap::<_, Prior>::new();
    for (key, identity, raw, at) in rows {
        let coverage: serde_json::Value =
            serde_json::from_str(&raw).map_err(|_| FtError::internal("import_source_invalid"))?;
        let complete = covers(&coverage, at.as_deref());
        prior
            .entry(key)
            .or_default()
            .include(format!("{PROVIDER_PREFIX}{identity}"), complete);
    }
    Ok(prior)
}

pub(super) async fn review(
    state: &AppState,
    workspace: &str,
    entry: &Entry,
    rows: &mut [PlannedRow],
    outcomes: &mut [Outcome],
) -> FtResult<()> {
    if rows.is_empty() {
        return Ok(());
    }
    // 同组的所有文件一起判断。相同内容的第 n 次出现是一个位置，不能用于认定旧流水的可变字段。
    let mut groups = HashMap::<String, HashMap<usize, HashSet<String>>>::new();
    let mut observed = HashMap::<String, HashSet<String>>::new();
    for (i, (line, id)) in entry.identified().enumerate() {
        if let Some(ctx) = scope(entry, line) {
            if matches!(outcomes[i], Outcome::Existing | Outcome::ExistingConflict) {
                observed
                    .entry(ctx.key.clone())
                    .or_default()
                    .insert(id.clone());
            }
            groups
                .entry(ctx.key)
                .or_default()
                .entry(line.file)
                .or_default()
                .insert(id);
        }
    }
    let keys = groups.keys().cloned().collect::<Vec<_>>();
    let prior = existing(state, workspace, &keys).await?;
    let mut pending = HashSet::new();
    let mut proofs = HashMap::new();
    for (key, files) in groups {
        let old = prior.get(&key);
        // 每份文件必须证明同一笔交易落在完整范围内，只保留已验证范围的交集。
        let proof = files
            .keys()
            .map(|i| entry.data.files[*i].document.coverage.as_ref())
            .collect::<Option<Vec<_>>>()
            .and_then(|ranges| {
                let start = ranges.iter().map(|c| &c.start).max()?;
                let end = ranges.iter().map(|c| &c.end).min()?;
                (start < end).then(|| ft_import::Coverage {
                    start: start.clone(),
                    end: end.clone(),
                })
            });
        let mut ordered = files.into_values().collect::<Vec<_>>();
        ordered.sort_unstable_by_key(|ids| ids.len());
        let comparable = ordered.windows(2).all(|pair| pair[0].is_subset(&pair[1]));
        let complete = proof.is_some() && comparable;
        if let Some(proof) = proof.filter(|_| comparable) {
            proofs.insert(key.clone(), proof);
        }
        let known = observed
            .get(&key)
            .is_none_or(|hits| old.is_some_and(|p| hits.is_subset(&p.keys)));
        if !known || old.is_some_and(|p| !complete || !p.can_extend(&ordered[ordered.len() - 1])) {
            pending.extend(ordered.into_iter().flatten());
            continue;
        }
        if ordered.len() == 1 || complete {
            continue;
        }
        let mut counts = HashMap::<String, usize>::new();
        let file_count = ordered.len();
        for id in ordered.into_iter().flatten() {
            *counts.entry(id).or_default() += 1;
        }
        pending.extend(
            counts
                .into_iter()
                .filter_map(|(id, n)| (n < file_count).then_some(id)),
        );
    }
    for row in rows {
        if !proofs.is_empty() {
            if let Some(ctx) = scope(entry, &entry.data.scan.lines[row.index]) {
                row.coverage = proofs.get(&ctx.key).cloned();
            }
        }
        if pending.contains(&row.identity) {
            row.assigned.draft = true;
            outcomes[row.index] = Outcome::Ambiguous;
        }
    }
    Ok(())
}

pub(super) async fn persist(
    tx: &mut WorkspaceTx,
    workspace: &str,
    entry: &Entry,
    saved: &[(usize, i64)],
) -> FtResult<()> {
    let mut ambiguous = Vec::new();
    for (row, (_, id)) in entry.plan.rows.iter().zip(saved) {
        if matches!(entry.plan.outcomes[row.index], Outcome::Ambiguous) {
            ambiguous.push((row, *id))
        } else {
            bind(tx, workspace, entry, row, *id).await?
        }
    }
    // 先记录全部候选，随后写入本批身份草稿的绑定，避免它们互为合并目标。
    for &(row, transaction) in &ambiguous {
        let ctx = scope(entry, &entry.data.scan.lines[row.index])
            .ok_or_else(|| FtError::internal("import_source_invalid"))?;
        macro_rules! candidates {
            ($db:expr)=>{{
                sqlx::query("INSERT INTO cash_issue_candidates(workspace_id,issue_id,candidate_transaction_id,expected_row_revision)
                  SELECT DISTINCT i.workspace_id,i.id,t.id,t.row_revision FROM cash_transaction_issues i
                  JOIN cash_source_bindings b ON b.workspace_id=i.workspace_id AND b.stable_evidence_key=$3 AND b.strategy_version=$4
                  JOIN cash_transactions t ON t.workspace_id=b.workspace_id AND t.id=b.transaction_id
                  WHERE i.workspace_id=$1 AND i.transaction_id=$2 AND i.code='source_identity_ambiguous'
                    AND t.id<>i.transaction_id AND t.deleted_at IS NULL")
                    .bind(workspace).bind(transaction).bind(&ctx.key).bind(STRATEGY)
                    .execute(&mut **$db).await.map_err(storage)?;

            }}
        }
        match tx {
            WorkspaceTx::Sqlite(db) => candidates!(db),
            WorkspaceTx::Postgres(db) => candidates!(db),
        }
    }
    for (row, id) in ambiguous {
        bind(tx, workspace, entry, row, id).await?
    }
    Ok(())
}

async fn bind(
    tx: &mut WorkspaceTx,
    workspace: &str,
    entry: &Entry,
    row: &PlannedRow,
    transaction: i64,
) -> FtResult<()> {
    let Some(ctx) = scope(entry, &entry.data.scan.lines[row.index]) else {
        return Ok(());
    };
    let identity = row
        .identity
        .strip_prefix(PROVIDER_PREFIX)
        .ok_or_else(|| FtError::internal("import_source_invalid"))?;
    let coverage=row.coverage.as_ref().map(|proof|json!({
        "complete":true,"start":proof.start,"end":proof.end,"start_inclusive":true,"end_inclusive":false,
        "filters":{"export_type":"all"},"strategy_version":"bank-table-coverage-v1",
        "time_precision":"day","evidence":"bank-declared-range-sequence-v1"
    })).unwrap_or_else(||json!({}));
    macro_rules! write {
        ($db:expr,$coverage:literal) => {{
            sqlx::query(concat!("INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,source_scope_key,
                identity_kind,identity_key,identity_strength,stable_evidence_key,strategy_version,coverage,created_at,updated_at)
                VALUES($1,$2,$3,'account',$4,'file_occurrence',$5,'file_local',$6,$7,",$coverage,",CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"))
                .bind(workspace).bind(transaction).bind(ctx.source).bind(ctx.account).bind(identity)
                .bind(&ctx.key).bind(STRATEGY).bind(coverage.to_string()).execute(&mut **$db).await.map_err(storage)?;
        }}
    }
    match tx {
        WorkspaceTx::Sqlite(db) => write!(db, "$8"),
        WorkspaceTx::Postgres(db) => write!(db, "$8::json"),
    }
    Ok(())
}
