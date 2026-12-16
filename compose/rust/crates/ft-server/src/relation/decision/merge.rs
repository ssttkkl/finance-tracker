use super::{stale, storage, WorkspaceTx};
use ft_core::{cash::projection::Projection, FtError, FtResult};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

struct Entry {
    id: String,
    identity: i64,
    root: i64,
    values: Value,
    manual: Vec<String>,
    size: i64,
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
    );
    const GET:&str="SELECT e.id,CAST(e.identity_transaction_id AS BIGINT),CAST(e.root_transaction_id AS BIGINT),
      e.category_id,e.note,e.counterparty,e.counterparty_account,CAST(e.counterparty_account_attrs AS TEXT),CAST(e.manual_fields AS TEXT),
      (SELECT count(*) FROM cash_entry_members m WHERE m.workspace_id=e.workspace_id AND m.entry_id=e.id),
      t.category_id,t.note,t.counterparty,t.counterparty_account,CAST(t.counterparty_account_attrs AS TEXT)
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
    ) = match tx {
        WorkspaceTx::Sqlite(db) => get!(db),
        WorkspaceTx::Postgres(db) => get!(db),
    }
    .ok_or_else(stale)?;
    fn fields(
        category: Text,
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
    let values = fields(category, note, party, account, attrs)?;
    Ok((
        Entry {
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
    let mut manual = BTreeSet::new();
    for old in previous.values() {
        for key in &old.manual {
            let value = old.values.get(key).ok_or_else(stale)?;
            if !manual.insert(key) && &fields[key] != value {
                return Err(FtError::conflict("common_field_conflict"));
            }
            fields[key] = value.clone();
        }
    }
    let revision =
        i64::from(previous.len() > 1 || keep.root != group.root) + i64::from(keep.values != fields);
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
                .bind(group.root)
                .bind(revision)
                .bind(fields["category_id"].as_str())
                .bind(fields["note"].as_str())
                .bind(fields["counterparty"].as_str())
                .bind(fields["counterparty_account"].as_str())
                .bind(fields["counterparty_account_attrs"].to_string())
                .bind(json!(manual).to_string())
                .bind(w)
                .bind(&keep.id)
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
    for old in previous.values().filter(|e| e.id != keep.id) {
        if tx
            .execute(
                "UPDATE cash_entry_members SET entry_id=$1 WHERE workspace_id=$2 AND entry_id=$3",
                &[&keep.id, w, &old.id],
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
