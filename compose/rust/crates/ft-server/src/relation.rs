//! 导入预览与确认共用的单账户关联匹配。人工关联使用同一套端点校验。
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};
use ft_contracts::ImportRelationAction;
use ft_core::{
    cash::{
        graph::{self, Part},
        projection::Kind,
        Amount,
    },
    FtError, FtResult, LedgerTime,
};
use serde_json::json;
use std::collections::BTreeMap;

mod decision;
mod orders;
mod transfers;
pub use decision::decide;
pub(crate) use decision::{merge, set_state};

struct Side {
    part: Part,
    source: String,
    record_id: String,
    order: Option<orders::Order>,
    revision: i64,
    account_number: String,
    account_attrs: String,
    counterparty: String,
    occurred: LedgerTime,
}

const DAY: i64 = 86_400_000_000;
const REFUND_WINDOW: i64 = 30 * DAY;
const RETURN_WINDOW: i64 = 60 * DAY;

// 这里只处理独立、完整的正式流水，已参与关联或投资划转的组成项不可再用。
const ELIGIBLE: &str = "SELECT CAST(t.id AS BIGINT), t.row_revision, t.record_type, t.record_subtype,
    CAST(t.amount AS TEXT), t.counterparty, CAST(t.occurred_at AS TEXT),
    CAST(c.id AS BIGINT), CAST(c.account_id AS BIGINT), c.currency, CAST(c.amount AS TEXT), t.source_type,
      CASE WHEN t.source_type IN ('wechat','alipay') AND t.record_type IN ('refund','consumption','transfer_reversal') THEN CAST(t.relation_metadata AS TEXT) ELSE NULL END,
      t.counterparty_account, CAST(t.counterparty_account_attrs AS TEXT), t.record_id
    FROM cash_transactions t JOIN cash_transaction_components c
      ON c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id AND c.ordinal=0
    JOIN accounts a ON a.workspace_id=t.workspace_id AND a.id=t.account_id AND a.active
    WHERE t.workspace_id=$1 AND t.deleted_at IS NULL AND t.record_origin='import'
      AND t.state='posted' AND t.cash_granularity='atomic' AND t.account_id=c.account_id
      AND upper(c.currency)=upper(t.currency) AND t.amount IS NOT NULL AND c.amount IS NOT NULL
      AND t.occurred_at IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM transaction_relations r WHERE r.workspace_id=t.workspace_id
          AND r.active AND (r.primary_transaction_id=t.id OR r.secondary_transaction_id=t.id)
          AND NOT COALESCE((r.state='draft' AND r.created_by='matcher' AND r.decision_source='rule'
              AND r.decision_group_id IS NULL AND (r.primary_transaction_id IN (SELECT id FROM changed)
                  OR r.secondary_transaction_id IN (SELECT id FROM changed))), false))
      AND NOT EXISTS (SELECT 1 FROM cash_investment_funding_relations f WHERE f.workspace_id=c.workspace_id
          AND f.cash_transaction_component_id=c.id AND f.status='accepted' AND f.active_slot='active')";

type Row = (
    i64,
    i64,
    String,
    String,
    String,
    String,
    String,
    i64,
    i64,
    String,
    String,
    Option<String>,
    Option<String>,
    String,
    String,
    String,
);

fn decode(row: Row, update: Option<&Incoming<'_>>) -> FtResult<Option<Side>> {
    let (
        parent,
        revision,
        record_type,
        subtype,
        raw,
        counterparty,
        time,
        id,
        account,
        currency,
        component,
        source,
        meta,
        account_number,
        account_attrs,
        record_id,
    ) = row;
    let (revision, counterparty, meta) = match update {
        Some(change) => (
            revision
                .checked_add(1)
                .ok_or_else(|| FtError::conflict("plan_changed"))?,
            change.row.counterparty.clone(),
            Some(change.metadata.to_owned()),
        ),
        None => (revision, counterparty, meta),
    };
    let amount = Amount::from_fact(&raw)?;
    if amount.is_zero()
        || amount != Amount::from_fact(&component)?
        || !graph::valid_record_type(Some(&record_type), Some(&subtype))
    {
        return Ok(None);
    }
    let source = source.unwrap_or_default();
    let metadata = meta
        .as_deref()
        .map(serde_json::from_str::<serde_json::Value>)
        .transpose()
        .map_err(|_| FtError::internal("import_source_invalid"))?
        .unwrap_or_default();
    if record_type == "refund" && amount.negative() && !original_expense(&source, &metadata) {
        return Ok(None);
    }
    let Ok(occurred) = LedgerTime::parse_stored_text(&time) else {
        return Ok(None);
    };
    Ok(Some(Side {
        order: orders::Order::read(&source, &metadata),
        source,
        record_id,
        part: Part {
            id,
            parent,
            account,
            currency,
            amount,
            record_type,
            subtype,
        },
        revision,
        account_number,
        account_attrs,
        counterparty,
        occurred,
    }))
}

// 仅微信明确标记为原支出的负向退款能作为自动发现的消费端。
fn original_expense(source: &str, meta: &serde_json::Value) -> bool {
    if source != "wechat" || meta["_wechat_direction"] != "支出" {
        return false;
    }
    let Some(status) = meta["platform_status"].as_str().map(str::trim) else {
        return false;
    };
    if matches!(status, "已全额退款" | "对方已退还") {
        return true;
    }
    // 微信状态可在金额前后带说明。这里仅识别金额起始，实际抵扣金额取现金组成项。
    let spaces = |c: char| c.is_ascii_whitespace() || c == '\u{b}';
    status.split("已退款").skip(1).any(|suffix| {
        let after_bracket = suffix
            .strip_prefix(['(', '（'])
            .unwrap_or(suffix)
            .trim_start_matches(spaces);
        let amount = after_bracket
            .strip_prefix('¥')
            .unwrap_or(after_bracket)
            .trim_start_matches(spaces);
        amount.as_bytes().first().is_some_and(u8::is_ascii_digit)
    })
}

#[derive(Clone, PartialEq, Eq, PartialOrd, Ord)]
struct Key {
    kind: Kind,
    negative: bool,
    amount: Amount,
    currency: String,
    account: Option<i64>,
    reversal: bool,
}

impl Side {
    fn key(&self) -> Option<Key> {
        let negative = self.part.amount.negative();
        let reversal = self.part.record_type == "transfer_reversal";
        let kind = match (self.part.record_type.as_str(), negative) {
            ("consumption" | "investment_out", true) | ("refund", _) => Kind::RefundOffset,
            ("transfer_reversal", _) if self.source == "wechat" && self.order.is_some() => {
                Kind::RefundOffset
            }
            ("transfer_in" | "withdrawal_in" | "fx_in", false)
            | ("transfer_out" | "withdrawal_out" | "fx_out", true)
            | ("repayment", _) => Kind::TransferPair,
            _ => return None,
        };
        Some(Key {
            kind,
            negative,
            amount: self.part.amount.magnitude(),
            currency: self.part.currency.to_ascii_uppercase(),
            account: (kind == Kind::RefundOffset).then_some(self.part.account),
            reversal,
        })
    }
}

/// 新流水在计划内用来源行定位，写入时才分配正式主键。
pub(crate) struct Incoming<'a> {
    pub index: usize,
    pub identity: &'a str,
    pub account: i64,
    pub row: &'a ft_import::ParsedRow,
    pub occurred: &'a str,
    pub source: &'a str,
    pub metadata: &'a str,
    pub account_number: &'a str,
    pub attrs: &'a [String],
}

pub(crate) fn planned_id(index: usize) -> i64 {
    // 来源行从 0 开始。负数仅用于内存图，和正式流水的正数主键分开。
    i64::MIN + index as i64
}

impl Incoming<'_> {
    fn side(&self) -> FtResult<Option<Side>> {
        let id = planned_id(self.index);
        let row = self.row;
        decode(
            (
                id,
                1,
                row.record_type.clone(),
                row.record_subtype.clone(),
                row.amount.clone(),
                row.counterparty.clone(),
                self.occurred.into(),
                id,
                self.account,
                row.currency.clone(),
                row.amount.clone(),
                Some(self.source.into()),
                Some(self.metadata.into()),
                self.account_number.into(),
                json!(self.attrs).to_string(),
                self.identity.into(),
            ),
            None,
        )
    }
}

async fn stored(
    tx: &mut WorkspaceTx,
    workspace: &str,
    ids: &[i64],
    replacing: &[i64],
) -> FtResult<Vec<Row>> {
    if ids.is_empty() {
        return Ok(Vec::new());
    }
    let filter = match tx {
        WorkspaceTx::Sqlite(_) => "t.id IN (SELECT value FROM json_each($2))",
        WorkspaceTx::Postgres(_) => {
            "t.id IN (SELECT CAST(value AS BIGINT) FROM json_array_elements_text($2::json))"
        }
    };
    let sql = format!("{} AND {filter} ORDER BY t.id", eligible(tx, 3));
    let raw = json!(ids).to_string();
    let changes = json!(replacing).to_string();
    let rows = match tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_as::<_, Row>(sqlx::AssertSqlSafe(sql))
                .bind(workspace)
                .bind(&raw)
                .bind(&changes)
                .fetch_all(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_as::<_, Row>(sqlx::AssertSqlSafe(sql))
                .bind(workspace)
                .bind(&raw)
                .bind(&changes)
                .fetch_all(&mut **db)
                .await
        }
    }
    .map_err(storage)?;
    Ok(rows)
}

// 来源更新会撤下相关的规则建议。读取预览时排除同一批将撤下的边，不修改账本。
fn eligible(tx: &WorkspaceTx, parameter: usize) -> String {
    let changed = match tx {
        WorkspaceTx::Sqlite(_) => format!("SELECT value AS id FROM json_each(${parameter})"),
        WorkspaceTx::Postgres(_) => {
            format!("SELECT value::bigint AS id FROM json_array_elements_text(${parameter}::json)")
        }
    };
    format!("WITH changed AS ({changed}) {ELIGIBLE}")
}

type Index = BTreeMap<Key, BTreeMap<(i64, i64), Side>>;
async fn scan(
    tx: &mut WorkspaceTx,
    workspace: &str,
    sides: Vec<Side>,
    excluded: &std::collections::BTreeSet<i64>,
    replacing: &[i64],
    transfers: &mut transfers::Transfers,
) -> FtResult<(BTreeMap<i64, (Key, i64)>, Index)> {
    let mut index = Index::new();
    let mut anchors = BTreeMap::new();
    let mut low = i64::MAX;
    let mut high = i64::MIN;
    for side in sides {
        let Some(mut key) = side.key() else { continue };
        let time = side.occurred.micros();
        low = low.min(time);
        high = high.max(time);
        if key.kind == Kind::TransferPair {
            transfers.track(side, true);
            continue;
        }
        anchors.insert(side.part.parent, (key.clone(), time));
        index
            .entry(key.clone())
            .or_default()
            .insert((time, side.part.parent), side);
        key.negative = !key.negative;
        index.entry(key).or_default();
    }
    if low > high {
        return Ok((anchors, index));
    }
    // 两种落库时间格式允许带时区。数据库粗筛为时区偏移和日期分隔符各多留一天，精确窗口统一在 UTC 下判断。
    let first = LedgerTime::parse_stored_text("0001-01-01T00:00:00Z")?.micros();
    let last = LedgerTime::parse_stored_text("9999-12-31T23:59:59.999999Z")?.micros();
    let start = LedgerTime::from_micros((low - RETURN_WINDOW - 2 * DAY).max(first))?.sqlite_text();
    let end = LedgerTime::from_micros((high + RETURN_WINDOW + 2 * DAY).min(last))?.sqlite_text();
    let range = match tx {
        WorkspaceTx::Sqlite(_) => "t.occurred_at BETWEEN $3 AND $4",
        WorkspaceTx::Postgres(_) => "t.occurred_at BETWEEN $3::timestamptz AND $4::timestamptz",
    };
    let scopes: std::collections::BTreeSet<_> = index.keys().map(orders::Scope::from).collect();
    let sql = format!(
        "{} AND t.id>$2 AND {range} ORDER BY t.id LIMIT 512",
        eligible(tx, 5)
    );
    let changes = json!(replacing).to_string();
    let mut last = 0i64;
    loop {
        macro_rules! page {
            ($db:expr) => {
                sqlx::query_as::<_, Row>(sqlx::AssertSqlSafe(sql.as_str()))
                    .bind(workspace)
                    .bind(last)
                    .bind(&start)
                    .bind(&end)
                    .bind(&changes)
                    .fetch_all(&mut **$db)
                    .await
            };
        }
        let rows = match tx {
            WorkspaceTx::Sqlite(db) => page!(db),
            WorkspaceTx::Postgres(db) => page!(db),
        }
        .map_err(storage)?;
        let done = rows.len() < 512;
        for row in rows {
            last = row.0;
            if excluded.contains(&last) {
                continue;
            }
            let Some(side) = decode(row, None)? else {
                continue;
            };
            let Some(key) = side.key() else { continue };
            if key.kind == Kind::TransferPair {
                transfers.track(side, false);
            } else if scopes.contains(&orders::Scope::from(&key)) {
                index
                    .entry(key)
                    .or_default()
                    .insert((side.occurred.micros(), last), side);
            }
        }
        if done {
            break;
        }
    }
    Ok((anchors, index))
}

/// 更新来源后，自动建议必须重新取证。已决定的关联与手工方案保持原样。
pub(crate) async fn retire_suggestions(
    tx: &mut WorkspaceTx,
    workspace: &str,
    transaction: i64,
) -> FtResult<()> {
    const SQL: &str = "SELECT CAST(id AS BIGINT) FROM transaction_relations
        WHERE workspace_id=$1 AND (primary_transaction_id=$2 OR secondary_transaction_id=$2)
          AND active AND state='draft' AND created_by='matcher' AND decision_source='rule'
          AND decision_group_id IS NULL";
    macro_rules! suggestions {
        ($db:expr) => {
            sqlx::query_scalar::<_, i64>(SQL)
                .bind(workspace)
                .bind(transaction)
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let ids = match tx {
        WorkspaceTx::Sqlite(db) => suggestions!(db),
        WorkspaceTx::Postgres(db) => suggestions!(db),
    };
    for id in ids {
        let id = id.to_string();
        let changed = tx.execute(
            "UPDATE transaction_relations SET active=false,row_revision=row_revision+1
             WHERE workspace_id=$1 AND id=CAST(CAST($2 AS TEXT) AS BIGINT) AND row_revision<9223372036854775807",
            &[workspace, &id],
        ).await?;
        if changed != 1 {
            return Err(FtError::conflict("plan_changed"));
        }
        tx.execute(
            "UPDATE cash_relation_candidates SET validity='stale'
             WHERE workspace_id=$1 AND relation_id=CAST(CAST($2 AS TEXT) AS BIGINT) AND validity='valid'",
            &[workspace, &id],
        ).await?;
    }
    Ok(())
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
pub(crate) struct Endpoint {
    pub transaction: i64,
    source: String,
    record_id: String,
    record_type: String,
    subtype: String,
    component: i64,
    pub revision: i64,
    pub account: i64,
    pub amount: String,
    pub currency: String,
    pub occurred: i64,
}

impl From<&Side> for Endpoint {
    fn from(side: &Side) -> Self {
        Self {
            transaction: side.part.parent,
            source: side.source.clone(),
            record_id: side.record_id.clone(),
            record_type: side.part.record_type.clone(),
            subtype: side.part.subtype.clone(),
            component: side.part.id,
            revision: side.revision,
            account: side.part.account,
            amount: side.part.amount.to_string(),
            currency: side.part.currency.clone(),
            occurred: side.occurred.micros(),
        }
    }
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
pub(crate) struct Proposal {
    pub kind: String,
    pub primary: Endpoint,
    pub secondary: Endpoint,
    roles: (String, String),
    pub order_verified: bool,
}

impl Proposal {
    /// 单对独立流水在局部图中用 1、2 标识。正式 ID 只在导入事务内分配。
    pub(crate) fn projection(&self) -> FtResult<ft_core::cash::projection::Projection> {
        use ft_core::cash::projection::{self, Fact, Relation};

        let member = |id, side: &Endpoint| -> FtResult<Fact> {
            Ok(Fact {
                id,
                account: Some(side.account),
                occurred: Some(LedgerTime::from_micros(side.occurred)?),
                created: None,
                amount: Some(Amount::from_fact(&side.amount)?),
                currency: Some(side.currency.clone()),
                source: side.source.clone(),
                source_key: vec![side.source.clone(), side.record_id.clone()],
                funding: None,
                aggregate: false,
                draft: false,
                attention: false,
                record_type: side.record_type.clone(),
                subtype: side.subtype.clone(),
            })
        };
        let kind = self.kind.parse()?;
        let facts = [member(1, &self.primary)?, member(2, &self.secondary)?];
        let edge = Relation {
            id: 1,
            kind,
            primary: 1,
            secondary: 2,
            applied: (kind == Kind::RefundOffset)
                .then(|| facts[1].amount.clone())
                .flatten(),
            allocation: None,
        };
        let groups = projection::build(&facts, &[edge])?;
        let [group] = groups
            .try_into()
            .map_err(|_| FtError::conflict("plan_changed"))?;
        Ok(group)
    }

    fn new(kind: &str, primary: &Side, secondary: &Side, roles: (String, String)) -> Self {
        Self {
            kind: kind.into(),
            primary: primary.into(),
            secondary: secondary.into(),
            roles,
            order_verified: false,
        }
    }
}

pub(crate) async fn preview(
    tx: &mut WorkspaceTx,
    workspace: &str,
    rows: &[Incoming<'_>],
    updates: &BTreeMap<i64, Incoming<'_>>,
) -> FtResult<Vec<Proposal>> {
    let ids: Vec<_> = updates.keys().copied().collect();
    let mut sides = Vec::new();
    for row in rows {
        if let Some(side) = row.side()? {
            sides.push(side);
        }
    }
    for row in stored(tx, workspace, &ids, &ids).await? {
        let change = updates
            .get(&row.0)
            .ok_or_else(|| FtError::conflict("plan_changed"))?;
        if let Some(side) = decode(row, Some(change))? {
            sides.push(side);
        }
    }
    discover(tx, workspace, sides, &ids, &ids).await
}

async fn discover(
    tx: &mut WorkspaceTx,
    workspace: &str,
    mut sides: Vec<Side>,
    exclude: &[i64],
    replacing: &[i64],
) -> FtResult<Vec<Proposal>> {
    if sides.is_empty() {
        return Ok(Vec::new());
    }
    sides.sort_unstable_by_key(|side| side.part.parent);
    let mut ids: Vec<_> = sides.iter().map(|s| s.part.parent).collect();
    let mut transfers = transfers::Transfers::default();
    let (anchors, mut index) = scan(
        tx,
        workspace,
        sides,
        &exclude.iter().copied().collect(),
        replacing,
        &mut transfers,
    )
    .await?;
    let mut created = transfers.suggest(tx, workspace).await?;
    let preferred = orders::preferred(&index);
    // 普通建议只在商户相同的流水中查找。商户名不参与判断订单是否唯一。
    let mut merchants = BTreeMap::<_, std::collections::BTreeSet<_>>::new();
    for (key, bucket) in &index {
        if key.reversal {
            continue;
        }
        for (position, side) in bucket {
            let name = side.counterparty.trim().to_lowercase();
            if !name.is_empty() && !preferred.contains_key(&position.1) {
                merchants
                    .entry((key.clone(), name))
                    .or_default()
                    .insert(*position);
            }
        }
    }
    ids.sort_by_key(|id| !preferred.contains_key(id));
    for id in &ids {
        let Some((key, time)) = anchors.get(id) else {
            continue;
        };
        let time = *time;
        let Some(side) = index.get(key).and_then(|b| b.get(&(time, *id))) else {
            continue;
        };
        let mut opposite = key.clone();
        opposite.negative = !key.negative;
        let window = REFUND_WINDOW;
        let (lo, hi) = if key.negative {
            (time, time + window)
        } else {
            (time - window, time)
        };
        let Some(bucket) = index.get(&opposite) else {
            continue;
        };
        let name = side.counterparty.trim().to_lowercase();
        let verified = preferred.get(id);
        let position = if let Some(&position) = verified {
            position
        } else {
            let Some(refs) = merchants.get(&(opposite.clone(), name.clone())) else {
                continue;
            };
            let mut candidates = refs.range((lo, i64::MIN)..=(hi, i64::MAX));
            let candidate = if key.negative {
                candidates.next()
            } else {
                candidates
                    .next_back()
                    .and_then(|(at, _)| refs.range((*at, i64::MIN)..).next())
            };
            let Some(&position) = candidate else { continue };
            position
        };
        let Some(other) = bucket.get(&position) else {
            continue;
        };
        let (primary, secondary) = if key.negative {
            (side, other)
        } else {
            (other, side)
        };
        let Ok(edge) = graph::propose(key.kind, &primary.part, &secondary.part) else {
            continue;
        };
        let mut proposal = Proposal::new("refund_offset", primary, secondary, edge.roles);
        proposal.order_verified = verified.is_some();
        if proposal.order_verified {
            proposal.projection()?;
        } else {
            if let Some(refs) = merchants.get_mut(&(key.clone(), name.clone())) {
                refs.remove(&(time, *id));
            }
            if let Some(refs) = merchants.get_mut(&(opposite.clone(), name)) {
                refs.remove(&position);
            }
        }
        created.push(proposal);
        index.get_mut(key).and_then(|b| b.remove(&(time, *id)));
        index.get_mut(&opposite).and_then(|b| b.remove(&position));
    }
    Ok(created)
}

#[derive(Clone, Copy, serde::Serialize, serde::Deserialize)]
pub(crate) enum Decision {
    Automatic,
    Explicit(ImportRelationAction),
}

impl Decision {
    pub fn action(self) -> ImportRelationAction {
        match self {
            Self::Automatic => ImportRelationAction::Accept,
            Self::Explicit(action) => action,
        }
    }
}

/// 在导入事务中用实际写入的事实重算。候选改变时整批失效，不改选其他流水。
pub(crate) async fn commit(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    ids: &[i64],
    new_rows: &BTreeMap<i64, usize>,
    expected: &[Proposal],
    decisions: &BTreeMap<usize, Decision>,
) -> FtResult<Vec<i64>> {
    let workspace = &access.workspace;
    let mut sides = Vec::new();
    let mut bindings = BTreeMap::new();
    for row in stored(tx, workspace, ids, &[]).await? {
        let Some(mut side) = decode(row, None)? else {
            continue;
        };
        if let Some(index) = new_rows.get(&side.part.parent) {
            let local = planned_id(*index);
            bindings.insert(local, (side.part.parent, side.part.id));
            side.part.parent = local;
            side.part.id = local;
        }
        sides.push(side);
    }
    let actual = discover(tx, workspace, sides, ids, &[]).await?;
    if actual != expected {
        return Err(FtError::conflict("plan_changed"));
    }
    let mut created = Vec::with_capacity(actual.len());
    let mut targets = Vec::with_capacity(decisions.len());
    for (index, mut proposal) in actual.into_iter().enumerate() {
        for end in [&mut proposal.primary, &mut proposal.secondary] {
            if end.transaction < 0 {
                (end.transaction, end.component) = *bindings
                    .get(&end.transaction)
                    .ok_or_else(|| FtError::conflict("plan_changed"))?;
            }
        }
        let decision = decisions.get(&index).copied();
        if matches!(decision, Some(Decision::Automatic)) && !proposal.order_verified {
            return Err(FtError::conflict("plan_changed"));
        }
        let id = persist_relation(tx, workspace, proposal).await?;
        match decision {
            Some(Decision::Automatic) => targets.push((id, "confirmed", "matcher")),
            Some(Decision::Explicit(ImportRelationAction::Accept)) => {
                targets.push((id, "confirmed", access.user_id.as_str()))
            }
            Some(Decision::Explicit(ImportRelationAction::Ignore)) => {
                targets.push((id, "ignored", access.user_id.as_str()))
            }
            Some(Decision::Explicit(ImportRelationAction::Defer)) | None => {}
        }
        created.push(id);
    }
    decision::apply(tx, access, &targets).await?;
    Ok(created)
}

async fn persist_relation(
    tx: &mut WorkspaceTx,
    workspace: &str,
    proposal: Proposal,
) -> FtResult<i64> {
    let Proposal {
        kind,
        primary,
        secondary,
        roles: (primary_role, secondary_role),
        order_verified,
    } = proposal;
    let amount = Amount::from_fact(&primary.amount)?.magnitude().to_string();
    let evidence = json!({
        "rule": kind,
        "order_verified":order_verified,
        "amount": &amount,
        "gap_days": (secondary.occurred-primary.occurred) / DAY,
    })
    .to_string();
    let now = LedgerTime::now();
    let relation_id = match tx {
        WorkspaceTx::Sqlite(conn) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_component_id, secondary_component_id, anchor_component_id, primary_role, secondary_role, applied_amount, created_by, created_at, state, active, evidence, row_revision, decision_source) VALUES (?1, ?2, ?3, ?4, ?3, ?5, ?6, ?5, ?7, ?8, ?9, 'matcher', ?10, 'draft', 1, ?11, 1, 'rule') RETURNING id",
        )
        .bind(workspace)
        .bind(kind)
        .bind(primary.transaction)
        .bind(secondary.transaction)
        .bind(primary.component)
        .bind(secondary.component)
        .bind(primary_role)
        .bind(secondary_role)
        .bind(&amount)
        .bind(now.sqlite_text())
        .bind(&evidence)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
        WorkspaceTx::Postgres(conn) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_component_id, secondary_component_id, anchor_component_id, primary_role, secondary_role, applied_amount, created_by, created_at, state, active, evidence, row_revision, decision_source) VALUES ($1, $2, $3, $4, $3, $5, $6, $5, $7, $8, $9::numeric, 'matcher', $10::timestamptz, 'draft', true, $11::json, 1, 'rule') RETURNING id::bigint",
        )
        .bind(workspace)
        .bind(kind)
        .bind(primary.transaction)
        .bind(secondary.transaction)
        .bind(primary.component)
        .bind(secondary.component)
        .bind(primary_role)
        .bind(secondary_role)
        .bind(&amount)
        .bind(now.sqlite_text())
        .bind(&evidence)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
    };
    for side in [primary, secondary] {
        match tx {
            WorkspaceTx::Sqlite(conn) => {
                sqlx::query("INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'valid')")
                    .bind(workspace)
                    .bind(relation_id)
                    .bind(side.transaction)
                    .bind(side.component)
                    .bind(side.revision)
                    .bind(&evidence)
                    .execute(&mut **conn)
                    .await
                    .map_err(storage)?;
            }
            WorkspaceTx::Postgres(conn) => {
                sqlx::query("INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES ($1, $2, $3, $4, $5, $6::json, 'valid')")
                    .bind(workspace)
                    .bind(relation_id)
                    .bind(side.transaction)
                    .bind(side.component)
                    .bind(side.revision)
                    .bind(&evidence)
                    .execute(&mut **conn)
                    .await
                    .map_err(storage)?;
            }
        }
    }
    Ok(relation_id)
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wechat_original_expense_evidence() {
        let valid = |status: &str| {
            original_expense(
                "wechat",
                &json!({"platform_status":status,"_wechat_direction":"支出"}),
            )
        };
        for status in [
            "已全额退款",
            "对方已退还",
            "已退款(¥\t18.00)",
            "已退款¥18",
            "已完成，已退款（¥18.00）至零钱",
        ] {
            assert!(valid(status), "{status}");
        }
        for status in [
            "退款处理中",
            "已退款",
            "已退款(¥　18.00)",
            "已退款¥¥18",
            "已退款　18",
        ] {
            assert!(!valid(status), "{status}");
        }
    }
}
