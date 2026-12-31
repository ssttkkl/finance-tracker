//! 已入账订单的来源变化。入账事实、来源原文和手填的收支字段分开处理。
use super::{storage, AppState, Db, Entry, Outcome, PlannedRow, WorkspaceTx};
use crate::cash::Standalone;
use ft_contracts::cash_ledger::OnlineSourceChange;
use ft_core::{FtError, FtResult};
use ft_import::ParsedRow;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone, Copy, Serialize, Deserialize)]
enum AccountChange {
    Missing,
    Protected,
    Apply,
}

#[derive(Serialize, Deserialize)]
pub(super) struct Update {
    pub transaction: i64,
    pub(super) revision: i64,
    entry: String,
    root: i64,
    pub current: Standalone,
    pub effective: Standalone,
    standalone: Standalone,
    pub changes: Vec<OnlineSourceChange>,
    pub can_defer: bool,
    pub party_supplied: bool,
    account: AccountChange,
    issue_key: String,
}

fn invalid() -> FtError {
    FtError::internal("import_source_invalid")
}

fn changed() -> FtError {
    FtError::conflict("plan_changed")
}

fn adopt(
    fields: &mut Standalone,
    manual: &str,
    row: &ParsedRow,
    party_supplied: bool,
    account: AccountChange,
) -> FtResult<AccountChange> {
    let protected: BTreeSet<String> = serde_json::from_str(manual).map_err(|_| invalid())?;
    if !protected.contains("note") {
        fields.note.clone_from(&row.note);
    }
    if party_supplied && !protected.contains("counterparty") {
        fields.counterparty.clone_from(&row.counterparty);
    }
    if matches!(account, AccountChange::Apply) {
        if protected.contains("counterparty_account")
            || protected.contains("counterparty_account_attrs")
        {
            return Ok(AccountChange::Protected);
        }
        fields
            .counterparty_account
            .clone_from(&row.counterparty_account);
        fields
            .counterparty_account_attrs
            .clone_from(&row.counterparty_account_attrs);
    }
    Ok(account)
}

type Cells = BTreeMap<String, String>;

/// 比较展示值，原文独有的变化单列，避免把受保护的收支值显示为将被覆盖。
fn changes(
    source: &str,
    current: &Standalone,
    effective: &Standalone,
    before: &Cells,
    after: &Cells,
    account: Option<&str>,
) -> Vec<OnlineSourceChange> {
    let mut result = Vec::new();
    for (field, old, new) in [
        ("note", &current.note, &effective.note),
        (
            "counterparty_account",
            &current.counterparty_account,
            &effective.counterparty_account,
        ),
        (
            "counterparty",
            &current.counterparty,
            &effective.counterparty,
        ),
    ] {
        if old != new {
            result.push(OnlineSourceChange {
                field: field.into(),
                source_field: None,
                before: old.clone(),
                after: new.clone(),
            });
        }
    }
    let header = after.keys().cloned().collect::<Vec<_>>();
    let (party, note) = ft_import::tabular::display_columns(&header, source);
    for (field, new) in after {
        let old = before.get(field).map_or("", String::as_str);
        if old != new
            && !result.iter().any(|c| {
                let column = match c.field.as_str() {
                    "counterparty" => party,
                    "counterparty_account" => account,
                    "note" => note,
                    _ => None,
                };
                if column != Some(field.as_str()) {
                    return false;
                }
                // 只有账号变化的到账卡、账号户名合列只列一次。银行或户名也改变时保留原文差异。
                (c.before == old && c.after == *new)
                    || (c.field == "counterparty_account"
                        && !c.before.is_empty()
                        && old.replacen(&c.before, &c.after, 1) == *new)
            })
        {
            result.push(OnlineSourceChange {
                field: "source_payload".into(),
                source_field: Some(field.clone()),
                before: old.to_owned(),
                after: new.clone(),
            });
        }
    }
    result
}

pub(super) struct StoredStatement<'a> {
    pub id: i64,
    pub revision: i64,
    pub original: &'a str,
}

pub(super) async fn prepare(
    state: &AppState,
    workspace: &str,
    existing: StoredStatement<'_>,
    source: &str,
    row: &ParsedRow,
    planned: &mut PlannedRow,
) -> FtResult<Outcome> {
    let StoredStatement {
        id,
        revision,
        original: previous,
    } = existing;
    let raw = row.original.json()?;
    if raw == previous {
        return Ok(Outcome::Existing);
    }
    let Ok(before) = serde_json::from_str::<Cells>(previous) else {
        return Ok(Outcome::ExistingConflict);
    };
    let after: Cells = serde_json::from_str(raw).map_err(|_| invalid())?;
    if before == after {
        return Ok(Outcome::Existing);
    }
    let aliases = ft_import::tabular::account_names(source, row.record_type == "withdrawal_out");
    let header: Vec<_> = after.keys().cloned().collect();
    let account_column =
        ft_import::tabular::column(&header, aliases).map(|index| header[index].as_str());
    let fixed = |key: &&String| !ft_import::tabular::named(key, aliases);
    if !before.keys().filter(fixed).eq(after.keys().filter(fixed)) {
        return Ok(Outcome::ExistingConflict);
    }
    if revision == i64::MAX {
        return Ok(Outcome::ExistingConflict);
    }
    let issue_key = format!(
        "import:source:{}",
        ft_core::json::canonical_digest(&json!(after))
    );
    type Existing = (
        String,
        i64,
        Option<String>,
        String,
        String,
        String,
        String,
        String,
        String,
        String,
        bool,
        String,
    );
    const SQL: &str = "SELECT e.id,CAST(e.root_transaction_id AS BIGINT),e.category_id,e.note,e.counterparty,
        e.counterparty_account,CAST(e.counterparty_account_attrs AS TEXT),CAST(e.manual_fields AS TEXT),
        CAST(m.standalone_values AS TEXT),CAST(m.standalone_manual_fields AS TEXT),
        NOT EXISTS(SELECT 1 FROM cash_entry_members other WHERE other.workspace_id=m.workspace_id
            AND other.entry_id=m.entry_id AND other.transaction_id<>m.transaction_id),
        COALESCE(CAST(t.relation_metadata AS TEXT),'{}')
        FROM cash_entry_members m JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
        JOIN cash_transactions t ON t.workspace_id=m.workspace_id AND t.id=m.transaction_id
        WHERE m.workspace_id=$1 AND m.transaction_id=$2 AND t.row_revision=$3 AND t.deleted_at IS NULL";
    let (
        entry,
        root,
        category_id,
        note,
        counterparty,
        counterparty_account,
        attrs,
        manual,
        saved,
        flags,
        can_defer,
        metadata,
    ) = match &state.db {
        Db::Sqlite(db) => sqlx::query_as::<_, Existing>(SQL)
            .bind(workspace)
            .bind(id)
            .bind(revision)
            .fetch_optional(db)
            .await
            .map_err(storage)?,
        Db::Postgres(db) => sqlx::query_as::<_, Existing>(SQL)
            .bind(workspace)
            .bind(id)
            .bind(revision)
            .fetch_optional(db)
            .await
            .map_err(storage)?,
    }
    .ok_or_else(changed)?;
    let current = Standalone {
        category_id,
        note,
        counterparty,
        counterparty_account,
        counterparty_account_attrs: serde_json::from_str(&attrs).map_err(|_| invalid())?,
    };
    let mut standalone: Standalone = serde_json::from_str(&saved).map_err(|_| invalid())?;
    let party_supplied = ft_import::tabular::display_columns(&header, source)
        .0
        .is_some();
    let account = if account_column.is_some() {
        AccountChange::Apply
    } else {
        AccountChange::Missing
    };
    let account = adopt(&mut standalone, &flags, row, party_supplied, account)?;
    let mut effective = current.clone();
    if root == id {
        adopt(&mut effective, &manual, row, party_supplied, account)?;
    }
    let diffs = changes(
        source,
        &current,
        &effective,
        &before,
        &after,
        account_column,
    );
    if diffs.is_empty() {
        return Ok(Outcome::Existing);
    }
    planned.metadata = Some(ft_import::effects::reimport(
        source,
        row,
        &serde_json::from_str(&metadata).map_err(|_| invalid())?,
    )?);
    planned.update = Some(Box::new(Update {
        transaction: id,
        revision,
        entry,
        root,
        current,
        effective,
        standalone,
        changes: diffs,
        can_defer,
        party_supplied,
        account,
        issue_key,
    }));
    Ok(Outcome::Updated)
}

impl Update {
    pub fn cli_changes(&self, source: &str, original: &ft_import::OriginalRow) -> FtResult<Value> {
        let hidden = |value: &str| -> FtResult<bool> {
            Ok(ft_import::tabular::cli_counterparty(source, value, original)? != value)
        };
        let mut changes = json!({});
        for field in &self.changes {
            let sensitive = field.field == "counterparty_account"
                || field
                    .source_field
                    .as_deref()
                    .is_some_and(ft_import::tabular::sensitive_column)
                || (field.field == "counterparty"
                    && (hidden(&field.before)? || hidden(&field.after)?));
            let diff = if sensitive {
                json!({"changed":true})
            } else {
                json!({"before":field.before, "after":field.after})
            };
            if let Some(key) = &field.source_field {
                changes["source_payload"][key] = diff;
            } else {
                changes[&field.field] = diff;
            }
        }
        Ok(changes)
    }

    pub(super) async fn save(
        &self,
        tx: &mut WorkspaceTx,
        w: &str,
        entry: &Entry,
        planned: &PlannedRow,
    ) -> FtResult<()> {
        let (_, row) = entry.row(&entry.data.scan.lines[planned.index]);
        let id = self.transaction;
        let raw = row.original.json()?;
        let rev = self.revision;
        let key = &self.issue_key;
        macro_rules! write {
            ($sq:literal, $pg:literal, $($arg:expr),+) => {{
                match tx {
                    WorkspaceTx::Sqlite(db) => sqlx::query($sq)$(.bind($arg))+.execute(&mut **db).await.map(|r|r.rows_affected()),
                    WorkspaceTx::Postgres(db) => sqlx::query($pg)$(.bind($arg))+.execute(&mut **db).await.map(|r|r.rows_affected()),
                }.map_err(storage)?
            }};
        }
        if matches!(entry.plan.outcomes[planned.index], Outcome::Later) {
            let mut fields = json!({"_source_payload_present":true, "note": row.note});
            if self.party_supplied {
                fields["counterparty"] = json!(row.counterparty);
            }
            if !matches!(self.account, AccountChange::Missing) {
                fields["counterparty_account"] = json!(row.counterparty_account);
                fields["counterparty_account_attrs"] = json!(row.counterparty_account_attrs);
            }
            let fields = fields.to_string();
            let n = write!("INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,pending_source_payload,origin,created_at,updated_at)
            SELECT ?1,?2,?3,'source_update_pending',?4,?5,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
            FROM cash_transactions WHERE workspace_id=?1 AND id=?2 AND row_revision=?6 AND deleted_at IS NULL
            ON CONFLICT(workspace_id,transaction_id,issue_key) DO UPDATE SET pending_fields=excluded.pending_fields,
                revision=cash_transaction_issues.revision+CASE WHEN CAST(cash_transaction_issues.pending_fields AS TEXT)=CAST(excluded.pending_fields AS TEXT) THEN 0 ELSE 1 END,
                updated_at=excluded.updated_at
            WHERE cash_transaction_issues.code=excluded.code AND (cash_transaction_issues.revision<9223372036854775807
                OR CAST(cash_transaction_issues.pending_fields AS TEXT)=CAST(excluded.pending_fields AS TEXT))",
            "INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,pending_source_payload,origin,created_at,updated_at)
            SELECT $1,$2,$3,'source_update_pending',$4::json,$5::json,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
            FROM cash_transactions WHERE workspace_id=$1 AND id=$2 AND row_revision=$6 AND deleted_at IS NULL
            ON CONFLICT(workspace_id,transaction_id,issue_key) DO UPDATE SET pending_fields=excluded.pending_fields,
                revision=cash_transaction_issues.revision+CASE WHEN CAST(cash_transaction_issues.pending_fields AS TEXT)=CAST(excluded.pending_fields AS TEXT) THEN 0 ELSE 1 END,
                updated_at=excluded.updated_at
            WHERE cash_transaction_issues.code=excluded.code AND (cash_transaction_issues.revision<9223372036854775807
                OR CAST(cash_transaction_issues.pending_fields AS TEXT)=CAST(excluded.pending_fields AS TEXT))",w,id,key,fields,raw,rev);
            if n == 0 {
                return Err(changed());
            }
            return Ok(());
        }
        if !entry.plan.relations.disabled {
            crate::relation::retire_suggestions(tx, w, id).await?;
        }
        let metadata = planned.metadata()?;
        let apply = matches!(self.account, AccountChange::Apply);
        let account = apply.then_some(&row.counterparty_account);
        let attrs = apply.then(|| json!(row.counterparty_account_attrs).to_string());
        let party = self.party_supplied.then_some(&row.counterparty);
        let n = write!("UPDATE cash_transactions SET source_payload=?4,relation_metadata=?5,note=?6,counterparty=COALESCE(?7,counterparty),
        counterparty_account=COALESCE(?8,counterparty_account),counterparty_account_attrs=COALESCE(?9,counterparty_account_attrs),row_revision=row_revision+1
        WHERE workspace_id=?1 AND id=?2 AND row_revision=?3 AND state='posted' AND deleted_at IS NULL",
        "UPDATE cash_transactions SET source_payload=$4::json,relation_metadata=$5::json,note=$6,counterparty=COALESCE($7,counterparty),
        counterparty_account=COALESCE($8,counterparty_account),counterparty_account_attrs=COALESCE($9::json,counterparty_account_attrs),row_revision=row_revision+1
        WHERE workspace_id=$1 AND id=$2 AND row_revision=$3 AND state='posted' AND deleted_at IS NULL",
        w,id,rev,raw,metadata,&row.note,party,account,attrs);
        if n != 1 {
            return Err(changed());
        }
        let standalone = serde_json::to_string(&self.standalone).map_err(|_| invalid())?;
        let n = write!(
            "UPDATE cash_entry_members SET standalone_values=?4 WHERE workspace_id=?1 AND transaction_id=?2 AND entry_id=?3",
            "UPDATE cash_entry_members SET standalone_values=$4::json WHERE workspace_id=$1 AND transaction_id=$2 AND entry_id=$3",
            w,
            id,
            &self.entry,
            standalone
        );
        if n != 1 {
            return Err(changed());
        }
        if self.root == id {
            let n = write!(
                "UPDATE cash_entries SET revision=revision+1,note=?4,counterparty=?5,counterparty_account=?6,counterparty_account_attrs=?7 WHERE workspace_id=?1 AND id=?2 AND root_transaction_id=?3 AND revision<9223372036854775807",
                "UPDATE cash_entries SET revision=revision+1,note=$4,counterparty=$5,counterparty_account=$6,counterparty_account_attrs=$7::json WHERE workspace_id=$1 AND id=$2 AND root_transaction_id=$3 AND revision<9223372036854775807",
                w,
                &self.entry,
                id,
                &self.effective.note,
                &self.effective.counterparty,
                &self.effective.counterparty_account,
                json!(self.effective.counterparty_account_attrs).to_string()
            );
            if n != 1 {
                return Err(changed());
            }
        }
        write!(
            "DELETE FROM cash_transaction_issues WHERE workspace_id=?1 AND transaction_id=?2 AND issue_key=?3",
            "DELETE FROM cash_transaction_issues WHERE workspace_id=$1 AND transaction_id=$2 AND issue_key=$3",
            w,
            id,
            key
        );
        Ok(())
    }
}
