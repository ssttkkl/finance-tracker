use super::{stale, storage, WorkspaceTx};
use ft_core::{cash::projection::Projection, FtError, FtResult};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

#[derive(serde::Serialize)]
struct Entry {
    revision: i64,
    id: String,
    identity: i64,
    root: i64,
    values: Value,
    manual: Vec<String>,
    size: i64,
}

fn fields(
    category: Option<String>,
    note: String,
    party: String,
    account: String,
    attrs: String,
) -> FtResult<Value> {
    let attrs: Vec<Value> = serde_json::from_str(&attrs).map_err(|_| stale())?;
    Ok(
        json!({"category_id":category,"note":note,"counterparty":party,
        "counterparty_account":account,"counterparty_account_attrs":attrs}),
    )
}

#[derive(Default)]
struct Candidates(BTreeMap<String, Vec<Value>>);

impl Candidates {
    fn add(&mut self, manual: &[String], values: &Value) -> FtResult<()> {
        let mut keys: BTreeSet<_> = manual.iter().map(String::as_str).collect();
        // 账号和属性必须来自同一条记录。读取配套字段不改变手填标记。
        if keys.contains("counterparty_account") || keys.contains("counterparty_account_attrs") {
            keys.extend(["counterparty_account", "counterparty_account_attrs"]);
        }
        for key in keys {
            let value = values.get(key).ok_or_else(stale)?;
            let options = self.0.entry(key.to_string()).or_default();
            if !options.contains(value) {
                options.push(value.clone());
            }
        }
        Ok(())
    }
}

/// 新收支取本次编辑值，已入账收支保留手填值。仅双方都可能有手填值时检查冲突。
pub(crate) async fn import_conflicts(
    tx: &mut WorkspaceTx,
    w: &str,
    groups: impl Iterator<Item = Vec<i64>>,
    entries: &mut BTreeMap<i64, (Vec<String>, Value)>,
) -> FtResult<BTreeMap<usize, Vec<String>>> {
    let check: Vec<_> = groups
        .enumerate()
        .filter_map(|(index, members)| {
            let ids: Vec<_> = members
                .into_iter()
                .filter(|id| *id > 0 || entries.contains_key(id))
                .collect();
            (ids.len() >= 2).then_some((index, ids))
        })
        .collect();
    let ids: Vec<_> = check
        .iter()
        .flat_map(|(_, ids)| ids.iter().copied())
        .filter(|id| *id > 0 && !entries.contains_key(id))
        .collect();
    let mut conflicts = BTreeMap::new();
    let filter = match tx {
        WorkspaceTx::Sqlite(_) => "SELECT value FROM json_each($2)",
        WorkspaceTx::Postgres(_) => {
            "SELECT CAST(value AS BIGINT) FROM json_array_elements_text($2::json)"
        }
    };
    let sql = format!("SELECT CAST(m.transaction_id AS BIGINT), CAST(e.manual_fields AS TEXT),
        e.category_id, e.note, e.counterparty, e.counterparty_account, CAST(e.counterparty_account_attrs AS TEXT)
        FROM cash_entry_members m JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
        WHERE m.workspace_id=$1 AND m.transaction_id IN ({filter})");
    type Row = (i64, String, Option<String>, String, String, String, String);
    macro_rules! read {
        ($db:expr) => {
            sqlx::query_as::<_, Row>(sqlx::AssertSqlSafe(sql))
                .bind(w)
                .bind(json!(ids).to_string())
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let rows = match tx {
        _ if ids.is_empty() => Vec::new(),
        WorkspaceTx::Sqlite(db) => read!(db),
        WorkspaceTx::Postgres(db) => read!(db),
    };
    for (id, flags, category, note, party, account, attrs) in rows {
        let manual: Vec<String> = serde_json::from_str(&flags).map_err(|_| stale())?;
        entries.insert(id, (manual, fields(category, note, party, account, attrs)?));
    }
    for (index, members) in check {
        let mut candidates = Candidates::default();
        for member in members {
            let (manual, values) = entries.get(&member).ok_or_else(stale)?;
            candidates.add(manual, values)?;
        }
        let names: Vec<_> = candidates
            .0
            .into_iter()
            .filter_map(|(name, values)| (values.len() > 1).then_some(name))
            .collect();
        if !names.is_empty() {
            conflicts.insert(index, names);
        }
    }
    Ok(conflicts)
}

async fn entry(tx: &mut WorkspaceTx, w: &str, member: i64) -> FtResult<(Entry, Value)> {
    type Text = Option<String>;
    type Row = (
        String,
        i64,
        i64,
        Text,
        String,
        String,
        String,
        String,
        String,
        i64,
        Text,
        String,
        String,
        String,
        String,
        i64,
    );
    const GET:&str="SELECT e.id,CAST(e.identity_transaction_id AS BIGINT),CAST(e.root_transaction_id AS BIGINT),
      e.category_id,e.note,e.counterparty,e.counterparty_account,CAST(e.counterparty_account_attrs AS TEXT),CAST(e.manual_fields AS TEXT),
      (SELECT count(*) FROM cash_entry_members m WHERE m.workspace_id=e.workspace_id AND m.entry_id=e.id),
      t.category_id,t.note,t.counterparty,t.counterparty_account,CAST(t.counterparty_account_attrs AS TEXT),CAST(e.revision AS BIGINT)
      FROM cash_entry_members b JOIN cash_entries e ON e.workspace_id=b.workspace_id AND e.id=b.entry_id
      JOIN cash_transactions t ON t.workspace_id=b.workspace_id AND t.id=b.transaction_id
      WHERE b.workspace_id=$1 AND b.transaction_id=$2";
    macro_rules! get {
        ($db:expr) => {
            sqlx::query_as::<_, Row>(GET)
                .bind(w)
                .bind(member)
                .fetch_optional(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let (
        id,
        identity,
        root,
        category,
        note,
        party,
        account,
        attrs,
        manual,
        size,
        cat,
        n,
        p,
        a,
        attributes,
        revision,
    ) = match tx {
        WorkspaceTx::Sqlite(db) => get!(db),
        WorkspaceTx::Postgres(db) => get!(db),
    }
    .ok_or_else(stale)?;
    let values = fields(category, note, party, account, attrs)?;
    Ok((
        Entry {
            revision,
            id,
            identity,
            root,
            values,
            manual: serde_json::from_str(&manual).map_err(|_| stale())?,
            size,
        },
        fields(cat, n, p, a, attributes)?,
    ))
}

pub(super) async fn apply(tx: &mut WorkspaceTx, w: &str, group: &Projection) -> FtResult<()> {
    let merge = prepare(tx, w, group, None).await?;
    save(tx, w, &merge).await
}

#[derive(serde::Serialize)]
pub(crate) struct Merge {
    previous: BTreeMap<String, Entry>,
    keep: String,
    root: i64,
    revision: i64,
    manual: BTreeSet<String>,
    pub fields: Value,
    pub conflicts: BTreeMap<String, Vec<Value>>,
}

pub(crate) fn valid_account(account: &str, attrs: &[String]) -> bool {
    match attrs {
        [] => account.trim().is_empty(),
        [kind] => !account.trim().is_empty() && matches!(kind.as_str(), "full" | "tail" | "masked"),
        _ => false,
    }
}

pub(crate) async fn prepare(
    tx: &mut WorkspaceTx,
    w: &str,
    group: &Projection,
    choices: Option<&serde_json::Map<String, Value>>,
) -> FtResult<Merge> {
    let mut previous = BTreeMap::new();
    let mut values = None;
    for &member in &group.members {
        let (old, source) = entry(tx, w, member).await?;
        if member == group.root {
            values = Some(source);
        }
        previous.insert(old.id.clone(), old);
    }
    // 决定只能合并完整条目，不能拆走同一条目下的其他成员。
    if previous.values().map(|e| e.size).sum::<i64>() != group.members.len() as i64 {
        return Err(stale());
    }
    let keep = previous
        .values()
        .filter(|e| group.members.contains(&e.identity))
        .min_by_key(|e| (!group.roots.contains(&e.identity), &e.id))
        .ok_or_else(stale)?;
    let mut fields = values.ok_or_else(stale)?;
    let account = "counterparty_account";
    let attrs = "counterparty_account_attrs";
    let mut manual = BTreeSet::new();
    let mut candidates = Candidates::default();
    for old in previous.values() {
        manual.extend(old.manual.iter().cloned());
        candidates.add(&old.manual, &old.values)?;
    }
    let candidates = candidates.0;
    let mut conflicts = BTreeMap::new();
    let invalid = || FtError::new(422, "common_field_conflict");
    let clear_account = candidates
        .get(account)
        .is_some_and(|values| values.len() > 1)
        && choices.is_some_and(|map| map.get(account) == Some(&json!("")));
    if choices.is_some_and(|map| {
        map.keys().any(|key| {
            !(clear_account && key == attrs)
                && candidates.get(key).is_none_or(|values| values.len() < 2)
        })
    }) {
        return Err(invalid());
    }
    for (field, options) in candidates {
        let chosen = choices.and_then(|map| map.get(&field));
        if options.len() == 1 {
            fields[&field] = options[0].clone();
        } else if let Some(value) = chosen {
            let clear = match field.as_str() {
                "category_id" => Value::Null,
                "counterparty_account_attrs" => json!([]),
                _ => json!(""),
            };
            if !options.contains(value) && value != &clear {
                return Err(invalid());
            }
            fields[&field] = value.clone();
            manual.insert(field);
        } else {
            conflicts.insert(field, options);
        }
    }
    if clear_account {
        fields[attrs] = json!([]);
        conflicts.remove(attrs);
        manual.insert(attrs.to_string());
    }
    if conflicts.is_empty() && (manual.contains(account) || manual.contains(attrs)) {
        let text = fields[account].as_str().ok_or_else(invalid)?;
        let values: Vec<String> =
            serde_json::from_value(fields[attrs].clone()).map_err(|_| invalid())?;
        if !valid_account(text, &values)
            || !text.is_empty()
                && !previous.values().any(|entry| {
                    entry.values[account] == fields[account] && entry.values[attrs] == fields[attrs]
                })
        {
            return Err(invalid());
        }
    }
    if choices.is_some_and(|map| map.iter().any(|(k, v)| fields.get(k) != Some(v))) {
        return Err(invalid());
    }
    let revision =
        i64::from(previous.len() > 1 || keep.root != group.root) + i64::from(keep.values != fields);
    keep.revision.checked_add(revision).ok_or_else(stale)?;
    Ok(Merge {
        keep: keep.id.clone(),
        previous,
        root: group.root,
        revision,
        manual,
        fields,
        conflicts,
    })
}

pub(crate) async fn save(tx: &mut WorkspaceTx, w: &str, merge: &Merge) -> FtResult<()> {
    if !merge.conflicts.is_empty() {
        return Err(FtError::conflict("common_field_conflict"));
    }
    let Merge {
        keep,
        previous,
        root,
        revision,
        manual,
        fields,
        ..
    } = merge;
    let update=match tx{
        WorkspaceTx::Sqlite(_)=>"UPDATE cash_entries SET root_transaction_id=$1,revision=revision+$2,
          category_id=$3,note=$4,counterparty=$5,counterparty_account=$6,counterparty_account_attrs=$7,manual_fields=$8
          WHERE workspace_id=$9 AND id=$10",
        WorkspaceTx::Postgres(_)=>"UPDATE cash_entries SET root_transaction_id=$1,revision=revision+$2,
          category_id=$3,note=$4,counterparty=$5,counterparty_account=$6,counterparty_account_attrs=$7::text::json,manual_fields=$8::text::json
          WHERE workspace_id=$9 AND id=$10",
    };
    macro_rules! save {
        ($db:expr) => {
            sqlx::query(update)
                .bind(root)
                .bind(revision)
                .bind(fields["category_id"].as_str())
                .bind(fields["note"].as_str())
                .bind(fields["counterparty"].as_str())
                .bind(fields["counterparty_account"].as_str())
                .bind(fields["counterparty_account_attrs"].to_string())
                .bind(json!(manual).to_string())
                .bind(w)
                .bind(keep)
                .execute(&mut **$db)
                .await
                .map_err(storage)?
                .rows_affected()
        };
    }
    let changed = match tx {
        WorkspaceTx::Sqlite(db) => save!(db),
        WorkspaceTx::Postgres(db) => save!(db),
    };
    if changed != 1 {
        return Err(stale());
    }
    for old in previous.values().filter(|e| &e.id != keep) {
        if tx
            .execute(
                "UPDATE cash_entry_members SET entry_id=$1 WHERE workspace_id=$2 AND entry_id=$3",
                &[keep, w, &old.id],
            )
            .await?
            != old.size as u64
        {
            return Err(stale());
        }
        if tx
            .execute(
                "DELETE FROM cash_entries WHERE workspace_id=$1 AND id=$2",
                &[w, &old.id],
            )
            .await?
            != 1
        {
            return Err(stale());
        }
    }
    Ok(())
}
