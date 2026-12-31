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
mod events;
mod joint;
mod mirrors;
mod orders;
mod refunds;
mod transfers;
pub(crate) use decision::{merge, set_state};

struct Side {
    pending_payment: bool,
    mirror: Option<i64>,
    remaining: Option<Amount>,
    pending_amount: Amount,
    part: Part,
    source: String,
    record_id: String,
    order: orders::Order,
    revision: i64,
    account_number: String,
    account_attrs: String,
    counterparty: String,
    occurred: LedgerTime,
}

const DAY: i64 = 86_400_000_000;
const REFUND_WINDOW: i64 = 30 * DAY;
const RETURN_WINDOW: i64 = 60 * DAY;

const FIELDS: &str = "CAST(t.id AS BIGINT), t.row_revision, t.record_type, t.record_subtype,
    CAST(t.amount AS TEXT), t.counterparty, CAST(t.occurred_at AS TEXT),
    CAST(c.id AS BIGINT), CAST(c.account_id AS BIGINT), c.currency, CAST(c.amount AS TEXT), t.source_type,
      CASE WHEN t.record_type IN ('refund','consumption','transfer_reversal')
          OR (t.record_type='transfer_out' AND t.source_type='wechat') THEN CAST(t.relation_metadata AS TEXT) ELSE NULL END,
      COALESCE(own.counterparty_account,t.counterparty_account),
      COALESCE(CAST(own.counterparty_account_attrs AS TEXT),CAST(t.counterparty_account_attrs AS TEXT)), t.record_id";
// 旧版只保存标准商户单号。仅为缺号的平台消费和退款核对原文，不从原文补造订单或时间。
const MISSING_REFERENCE: &str = "CASE WHEN t.source_type IN ('alipay','wechat')
    AND t.record_type IN ('consumption','refund')
    AND (COALESCE(TRIM(t.relation_metadata ->> 'merchant_order_id'),'') IN ('','/','-','--')
         OR LENGTH(t.relation_metadata ->> 'merchant_order_id') > 512)
    AND (t.relation_metadata ->> 'payment_merchant_alias') IS NULL
    THEN COALESCE(CAST(t.source_payload AS TEXT),'null') END AS original_payment";
// 转出侧优先用独立收支上的有效账号。详情手填或清空不会改写原始来源流水。
const SOURCE: &str = "FROM cash_transactions t JOIN cash_transaction_components c
      ON c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id AND c.ordinal=0
    JOIN accounts a ON a.workspace_id=t.workspace_id AND a.id=t.account_id AND a.active
    LEFT JOIN cash_entry_members member ON member.workspace_id=t.workspace_id AND member.transaction_id=t.id
      AND t.record_type IN ('transfer_out','withdrawal_out','fx_out','repayment')
    LEFT JOIN cash_entries own ON own.workspace_id=member.workspace_id AND own.id=member.entry_id AND own.root_transaction_id=t.id";
// 单值子查询让 PostgreSQL 在执行时取得工作区编号，避免新工作区未被采样时按一行估算后反复扫描。
const POSTED: &str = "WHERE t.workspace_id=(SELECT $1) AND t.deleted_at IS NULL AND t.record_origin='import'
      AND t.state='posted' AND t.cash_granularity='atomic' AND t.account_id=c.account_id
      AND upper(c.currency)=upper(t.currency) AND t.amount IS NOT NULL AND c.amount IS NOT NULL
      AND t.occurred_at IS NOT NULL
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
    let (revision, counterparty, meta, account_number, account_attrs) = match update {
        Some(change) => (
            revision
                .checked_add(1)
                .ok_or_else(|| FtError::conflict("plan_changed"))?,
            if change.party_supplied {
                change.row.counterparty.clone()
            } else {
                counterparty
            },
            Some(change.metadata.to_owned()),
            change.account_number.to_owned(),
            json!(change.attrs).to_string(),
        ),
        None => (revision, counterparty, meta, account_number, account_attrs),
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
        pending_payment: false,
        mirror: None,
        remaining: None,
        pending_amount: Amount::default(),
        order: orders::Order::read(&metadata),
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
    ft_import::record_type::wechat_refunded_status(status)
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

// 时间相同的流水按来源和业务行标识排列。parent 只用于定位当前扫描中的事实。
#[derive(Clone, Default, PartialEq, Eq, PartialOrd, Ord)]
struct MatchPosition {
    time: i64,
    source: String,
    record_id: String,
    parent: i64,
}

impl MatchPosition {
    fn window(start: i64, end: i64) -> std::ops::Range<Self> {
        let first = |time| Self {
            time,
            ..Self::default()
        };
        first(start)..first(end + 1)
    }
}

impl Side {
    fn order_key(&self) -> (i64, &str, &str) {
        (self.occurred.micros(), &self.source, &self.record_id)
    }

    // 从最近的流水开始查找，普通退款优先取得最近的合格消费。同一时刻按来源正序。
    fn refund_priority(&self) -> (std::cmp::Reverse<i64>, &str, &str) {
        let (time, source, record_id) = self.order_key();
        (std::cmp::Reverse(time), source, record_id)
    }

    fn position(&self) -> MatchPosition {
        MatchPosition {
            time: self.occurred.micros(),
            source: self.source.clone(),
            record_id: self.record_id.clone(),
            parent: self.part.parent,
        }
    }

    fn event(&self) -> i64 {
        self.mirror
            .map_or(self.part.parent, |id| self.part.parent.min(id))
    }

    fn transfer_return(&self) -> bool {
        self.part.record_type == "transfer_reversal"
            || (self.source == "wechat"
                && self.part.record_type == "transfer_out"
                && self.part.subtype == "ordinary_transfer"
                && self.part.amount.negative()
                && self.order.returned_transfer)
    }

    fn key(&self) -> Option<Key> {
        let negative = self.part.amount.negative();
        let reversal = self.transfer_return();
        let kind = match (self.part.record_type.as_str(), negative) {
            ("consumption" | "investment_out", true) | ("refund", _) => Kind::RefundOffset,
            _ if reversal => {
                if self.source != "wechat" || self.order.transaction.is_none() {
                    return None;
                }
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
    pub party_supplied: bool,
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

enum Selection<'a> {
    Available { replacing: &'a [i64] },
    ExistingTransfer,
}

async fn stored(
    tx: &mut WorkspaceTx,
    workspace: &str,
    ids: &[i64],
    selection: Selection<'_>,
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
    let changed = changed_ids(tx, 3);
    let (available, replacing) = match selection {
        Selection::Available { replacing } => (available(""), replacing),
        Selection::ExistingTransfer => ("TRUE".to_owned(), &[] as &[i64]),
    };
    let sql = format!(
        "WITH changed AS ({changed}) SELECT {FIELDS} {SOURCE} {POSTED}
        AND {available} AND {filter} ORDER BY t.id"
    );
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
fn retained(alias: &str) -> String {
    format!("NOT COALESCE(({alias}.state='draft' AND {alias}.created_by='matcher' AND {alias}.decision_source='rule'
                  AND {alias}.decision_group_id IS NULL AND ({alias}.primary_transaction_id IN (SELECT id FROM changed)
                      OR {alias}.secondary_transaction_id IN (SELECT id FROM changed))), false)")
}

fn changed_ids(tx: &WorkspaceTx, parameter: usize) -> String {
    match tx {
        WorkspaceTx::Sqlite(_) => format!("SELECT value AS id FROM json_each(${parameter})"),
        WorkspaceTx::Postgres(_) => {
            format!("SELECT value::bigint AS id FROM json_array_elements_text(${parameter}::json)")
        }
    }
}

fn available(except: &str) -> String {
    // 两个端点分别使用工作区与流水编号索引，避免按每笔消费遍历工作区的所有关系。
    let available = |column: &str| {
        let retained = retained("r");
        format!(
            "NOT EXISTS (SELECT 1 FROM transaction_relations r
            WHERE r.workspace_id=t.workspace_id AND r.{column}=t.id AND r.active {except}
              AND {retained})"
        )
    };
    format!(
        "{} AND {}",
        available("primary_transaction_id"),
        available("secondary_transaction_id")
    )
}

fn history_query(tx: &WorkspaceTx, refunds: bool) -> String {
    let changed = changed_ids(tx, 5);
    // 只取两端仍有效的独立规则建议。消费端由 previous_expenses 收齐全部占用后再匹配。
    // 旧建议须能依次写入分组、确认与解除。
    const PENDING_REFUND: &str = "OR (t.record_type='refund' AND s.state='draft'
        AND s.created_by='matcher' AND s.decision_source='rule' AND s.decision_group_id IS NULL
        AND s.row_revision <= 9223372036854775807 - 3
        AND s.primary_transaction_id NOT IN (SELECT id FROM changed)
        AND s.secondary_transaction_id NOT IN (SELECT id FROM changed)
        AND EXISTS (
            SELECT 1 FROM cash_relation_candidates candidate
            JOIN cash_transactions member ON member.workspace_id=candidate.workspace_id
                AND member.id=candidate.candidate_transaction_id
            WHERE candidate.workspace_id=s.workspace_id AND candidate.relation_id=s.id
            GROUP BY candidate.workspace_id,candidate.relation_id
            HAVING COUNT(*)=2 AND COUNT(*) FILTER (WHERE candidate.validity='valid'
                AND candidate.expected_row_revision=member.row_revision
                AND ((member.id=s.primary_transaction_id AND candidate.candidate_component_id=s.primary_component_id)
                  OR (member.id=s.secondary_transaction_id AND candidate.candidate_component_id=s.secondary_component_id)))=2
        ))";
    let joined = |alias: &str, column: &str, draft: &str| {
        if !refunds {
            return String::new();
        }
        let retained = retained(alias);
        format!(
            "LEFT JOIN transaction_relations {alias}
            ON {alias}.workspace_id=t.workspace_id AND {alias}.{column}=t.id
            AND {alias}.active AND ({alias}.state='confirmed' {draft}
                OR ({alias}.kind='payment_mirror' AND {alias}.state IN ('draft','ignored')
                    AND {alias}.decision_group_id IS NULL AND {alias}.created_by='matcher'
                    AND {retained}))
            AND (({alias}.kind='payment_mirror' AND t.record_type='consumption')
              OR ({alias}.kind='refund_offset' AND {alias}.primary_role='expense'
                AND {alias}.secondary_role='refund' AND t.record_type IN ('consumption','refund')))"
        )
    };
    let extra = if refunds {
        ", CAST(COALESCE(p.id,s.id) AS BIGINT) AS related_id,
           CASE WHEN COALESCE(p.kind,s.kind)='payment_mirror' AND COALESCE(p.state,s.state)<>'confirmed'
                THEN 'pending_payment' ELSE COALESCE(p.kind,s.kind) END AS related_kind, CAST(COALESCE(p.applied_amount,s.applied_amount) AS TEXT) AS applied"
    } else {
        ""
    };
    // 已有关联只限制本次可选范围，不能排除用于判断唯一性的账单证据。
    let free = available(if refunds {
        "AND (COALESCE(p.id,s.id) IS NULL OR r.id <> COALESCE(p.id,s.id))"
    } else {
        ""
    });
    // 已拒绝的独立转账只能作为历史端。stored 仍排除原来的两端，因此不会把旧组合重新交给排序。
    let transfer_only = available(
        "AND NOT (r.kind='transfer_pair' AND r.state='ignored' AND r.created_by='matcher'
            AND r.decision_source='rule' AND r.decision_group_id IS NULL
            AND r.secondary_transaction_id IS NOT NULL AND r.anchor_component_id IS NOT NULL
            AND r.primary_component_id IS NOT NULL AND r.secondary_component_id IS NOT NULL
            AND NOT EXISTS (SELECT 1 FROM cash_relation_candidates x
                WHERE x.workspace_id=r.workspace_id AND x.relation_id=r.id
                  AND (x.candidate_component_id IS NULL
                       OR x.candidate_component_id NOT IN (r.primary_component_id,r.secondary_component_id))))",
    );
    format!(
        "WITH changed AS ({changed}) SELECT {FIELDS}, {MISSING_REFERENCE}{extra},
            CASE WHEN {free} THEN 'available' WHEN {transfer_only} THEN 'transfer_pair' END AS eligible
            {SOURCE} {} {} {POSTED}",
        joined("p", "primary_transaction_id", ""),
        joined("s", "secondary_transaction_id", PENDING_REFUND)
    )
}

#[derive(Default)]
struct Scan {
    prior: events::Prior,
    anchors: Anchors,
    index: Index,
    peers: events::Peers,
    history: events::History,
}
type Anchors = BTreeMap<i64, (Key, i64)>;
type Index = BTreeMap<Key, BTreeMap<(i64, i64), Side>>;
// 只有本批已作为匹配对象读取的流水才从历史中排除。已有决定的更新仍提供账单证据。
struct Batch<'a> {
    selected: std::collections::BTreeSet<i64>,
    updates: &'a BTreeMap<i64, Incoming<'a>>,
}

impl Batch<'_> {
    fn changed_ids(&self) -> String {
        json!(self.updates.keys().collect::<Vec<_>>()).to_string()
    }

    fn historical(&self, row: Row, original: Option<String>) -> FtResult<Option<Side>> {
        if self.selected.contains(&row.0) {
            return Ok(None);
        }
        let change = self.updates.get(&row.0);
        let Some(mut side) = decode(row, change)? else {
            return Ok(None);
        };
        if let (None, Some(raw)) = (change, original) {
            side.order.check_merchant_alias(&side.source, &raw);
        }
        Ok(Some(side))
    }
}

async fn scan(
    tx: &mut WorkspaceTx,
    workspace: &str,
    sides: Vec<Side>,
    batch: &Batch<'_>,
    transfers: &mut transfers::Transfers,
) -> FtResult<Scan> {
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
            transfers.batch(side);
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
        return Ok(Scan::default());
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
    let refunds = anchors.values().any(|(k, _)| !k.reversal);
    let scopes: std::collections::BTreeSet<_> = index.keys().map(orders::Scope::from).collect();
    let mut history = events::History::default();
    let sql = format!(
        "{} AND t.id>$2 AND {range} ORDER BY t.id LIMIT 512",
        history_query(tx, refunds)
    );
    let changes = batch.changed_ids();
    let mut last = 0i64;
    loop {
        macro_rules! page {
            ($db:expr, $backend:ty) => {
                sqlx::query::<$backend>(sqlx::AssertSqlSafe(sql.as_str()))
                    .bind(workspace)
                    .bind(last)
                    .bind(&start)
                    .bind(&end)
                    .bind(&changes)
                    .try_map(|row| {
                        use sqlx::{FromRow, Row as _};
                        let related = if refunds {
                            row.try_get::<Option<i64>, _>("related_id")?
                                .map(|id| {
                                    Ok::<_, sqlx::Error>((
                                        id,
                                        row.try_get::<String, _>("related_kind")?,
                                        row.try_get::<Option<String>, _>("applied")?,
                                    ))
                                })
                                .transpose()?
                        } else {
                            None
                        };
                        let eligible = row.try_get::<Option<&str>, _>("eligible")?;
                        Ok((
                            Row::from_row(&row)?,
                            row.try_get::<Option<String>, _>("original_payment")?,
                            related,
                            eligible == Some("available"),
                            eligible == Some("transfer_pair"),
                        ))
                    })
                    .fetch_all(&mut **$db)
                    .await
            };
        }
        let rows = match tx {
            WorkspaceTx::Sqlite(db) => page!(db, sqlx::Sqlite),
            WorkspaceTx::Postgres(db) => page!(db, sqlx::Postgres),
        }
        .map_err(storage)?;
        let done = rows.len() < 512;
        for (row, original, related, available, transfer_only) in rows {
            last = row.0;
            let Some(mut side) = batch.historical(row, original)? else {
                continue;
            };
            let Some(key) = side.key() else { continue };
            if key.kind == Kind::TransferPair {
                if available || transfer_only {
                    transfers.history(side, transfer_only);
                }
                continue;
            }
            if !scopes.contains(&orders::Scope::from(&key)) {
                continue;
            }
            if !available {
                history.observe(side);
                continue;
            }
            if let Some((id, kind, applied)) = related {
                if kind != "pending_payment" {
                    history.collect(id, &kind, applied, side)?;
                    continue;
                }
                // 待核对或忽略的同笔支付不共用退款额度，也不再推荐新的合并。
                side.pending_payment = true;
            }
            index
                .entry(key)
                .or_default()
                .insert((side.occurred.micros(), last), side);
        }
        if done {
            break;
        }
    }
    let peers = history.include_payments(&mut index);
    let prior =
        events::previous_expenses(tx, workspace, &start, &end, &index, &anchors, batch).await?;
    Ok(Scan {
        prior,
        anchors,
        index,
        peers,
        history,
    })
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
        retire_suggestion(tx, workspace, id).await?;
    }
    Ok(())
}

pub(crate) async fn retire_suggestion(
    tx: &mut WorkspaceTx,
    workspace: &str,
    id: i64,
) -> FtResult<()> {
    let id = id.to_string();
    let changed = tx.execute(
            "UPDATE transaction_relations SET active=false,row_revision=row_revision+1
             WHERE workspace_id=$1 AND id=CAST(CAST($2 AS TEXT) AS BIGINT) AND row_revision<9223372036854775807
             AND active AND state='draft' AND created_by='matcher' AND decision_source='rule' AND decision_group_id IS NULL",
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
    Ok(())
}

/// 详情采用来源时仅核对已有的两个端点，不能搜索新对侧或改为自动确认。
pub(crate) async fn transfer_still_matches(
    tx: &mut WorkspaceTx,
    w: &str,
    outgoing: i64,
    incoming: i64,
    updated_outgoing: Option<(&str, &str, Option<&str>)>,
) -> FtResult<bool> {
    let mut transfers = transfers::Transfers::default();
    for row in stored(tx, w, &[outgoing, incoming], Selection::ExistingTransfer).await? {
        if let Some(mut side) = decode(row, None)? {
            if let Some((account, attrs, metadata)) =
                updated_outgoing.filter(|_| side.part.parent == outgoing)
            {
                account.clone_into(&mut side.account_number);
                attrs.clone_into(&mut side.account_attrs);
                if let Some(raw) = metadata {
                    let metadata = serde_json::from_str(raw)
                        .map_err(|_| FtError::internal("import_source_invalid"))?;
                    side.order = orders::Order::read(&metadata);
                }
            }
            if side.key().is_some_and(|k| k.kind == Kind::TransferPair) {
                transfers.batch(side);
            }
        }
    }
    Ok(transfers
        .suggest(tx, w)
        .await?
        .iter()
        .any(|pair| pair.primary.transaction == outgoing && pair.secondary.transaction == incoming))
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

impl Endpoint {
    fn fact(&self, id: i64) -> FtResult<ft_core::cash::projection::Fact> {
        Ok(ft_core::cash::projection::Fact {
            id,
            account: Some(self.account),
            occurred: Some(LedgerTime::from_micros(self.occurred)?),
            created: None,
            amount: Some(Amount::from_fact(&self.amount)?),
            currency: Some(self.currency.clone()),
            source: self.source.clone(),
            source_key: vec![self.source.clone(), self.record_id.clone()],
            imported: true,
            funding: None,
            aggregate: false,
            draft: false,
            attention: false,
            record_type: self.record_type.clone(),
            subtype: self.subtype.clone(),
        })
    }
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
#[serde(rename_all = "snake_case")]
enum Proof {
    OriginalOrder,
    PaymentReference,
    Merchant,
    JointRefundMerchant,
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
enum RefundEvent {
    Saved,
    Incoming(i64),
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
enum Fixed {
    Primary,
    Secondary,
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
pub(crate) struct SavedRefund {
    pub relation: i64,
    pub expense: i64,
    pub returned: Endpoint,
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
pub(crate) struct Proposal {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub saved_refund: Option<Box<SavedRefund>>,
    pub event: i64,
    refund_event: Option<RefundEvent>,
    remaining: Option<String>,
    pub kind: String,
    pub primary: Endpoint,
    pub secondary: Endpoint,
    roles: (String, String),
    proof: Option<Proof>,
    fixed: Fixed,
    alternatives: Vec<Endpoint>,
}

impl Proposal {
    pub(crate) fn opposite(&self, transaction: i64) -> FtResult<&Endpoint> {
        if self.primary.transaction == transaction {
            Ok(&self.secondary)
        } else if self.secondary.transaction == transaction {
            Ok(&self.primary)
        } else {
            Err(FtError::conflict("plan_changed"))
        }
    }

    pub(crate) fn same_batch_payment(&self) -> bool {
        self.kind == "payment_mirror"
            && self.primary.transaction < 0
            && self.secondary.transaction < 0
    }

    pub(crate) fn verified(&self) -> bool {
        self.proof.is_some()
    }

    pub(crate) fn projection(&self) -> FtResult<ft_core::cash::projection::Projection> {
        Self::project_group(&[self])
    }

    pub(crate) fn project_group(
        links: &[&Self],
    ) -> FtResult<ft_core::cash::projection::Projection> {
        use ft_core::cash::projection::{self, Relation};
        let first = links
            .first()
            .ok_or_else(|| FtError::conflict("plan_changed"))?;
        let mut primary = first.primary.fact(1)?;
        if let Some(amount) = first
            .remaining
            .as_ref()
            .filter(|_| first.saved_refund.is_none())
        {
            primary.amount = Some(Amount::from_fact(amount)?);
        }
        // 已抵扣的对侧退款已经计入剩余金额。还原本次试算涉及的已抵扣额，
        // 再让投影按退款事件各算一次，避免重算或把零余额当成新消费。
        for link in links {
            if matches!(link.refund_event, Some(RefundEvent::Saved)) {
                *primary
                    .amount
                    .as_mut()
                    .ok_or_else(|| FtError::conflict("plan_changed"))? -=
                    &Amount::from_fact(&link.secondary.amount)?;
            }
        }
        let mut facts = vec![primary];
        let mut edges = Vec::new();
        let mut seen = std::collections::BTreeSet::new();
        for link in links {
            if let Some(RefundEvent::Incoming(id)) = link.refund_event {
                if !seen.insert(id) {
                    continue;
                }
            }
            let kind = link.kind.parse()?;
            let id = facts.len() as i64;
            let fact = link.secondary.fact(id + 1)?;
            edges.push(Relation {
                id: id.into(),
                kind,
                primary: if first.kind == "payment_mirror"
                    && link.primary.transaction == first.secondary.transaction
                {
                    2
                } else {
                    1
                },
                secondary: id + 1,
                applied: (kind == Kind::RefundOffset)
                    .then(|| fact.amount.clone())
                    .flatten(),
                allocation: None,
            });
            facts.push(fact);
        }
        if let Some(saved) = &first.saved_refund {
            let returned = saved.returned.fact(facts.len() as i64 + 1)?;
            edges.push(Relation {
                id: edges.len() as i128 + 1,
                kind: Kind::RefundOffset,
                primary: if saved.expense == first.primary.transaction {
                    1
                } else {
                    2
                },
                secondary: returned.id,
                applied: returned.amount.clone(),
                allocation: None,
            });
            facts.push(returned);
        }
        let groups = projection::build(&facts, &edges)?;
        let [group] = groups
            .try_into()
            .map_err(|_| FtError::conflict("plan_changed"))?;
        Ok(group)
    }

    fn new(kind: &str, primary: &Side, secondary: &Side, roles: (String, String)) -> Self {
        Self {
            kind: kind.into(),
            event: primary.event(),
            refund_event: None,
            saved_refund: None,
            remaining: primary.remaining.as_ref().map(ToString::to_string),
            primary: primary.into(),
            secondary: secondary.into(),
            roles,
            proof: None,
            fixed: Fixed::Primary,
            alternatives: Vec::new(),
        }
    }
}

#[derive(Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub(crate) struct Discovery {
    pub pairs: Vec<Proposal>,
    pub joints: Vec<joint::Joint>,
}

pub(crate) async fn preview(
    tx: &mut WorkspaceTx,
    workspace: &str,
    rows: &[Incoming<'_>],
    updates: &BTreeMap<i64, Incoming<'_>>,
) -> FtResult<Discovery> {
    let ids: Vec<_> = updates.keys().copied().collect();
    let mut sides = Vec::new();
    for row in rows {
        if let Some(side) = row.side()? {
            sides.push(side);
        }
    }
    for row in stored(
        tx,
        workspace,
        &ids,
        Selection::Available { replacing: &ids },
    )
    .await?
    {
        let change = updates
            .get(&row.0)
            .ok_or_else(|| FtError::conflict("plan_changed"))?;
        if let Some(side) = decode(row, Some(change))? {
            sides.push(side);
        }
    }
    let selected = sides.iter().map(|side| side.part.parent).collect();
    discover(tx, workspace, sides, Batch { selected, updates }).await
}

async fn discover(
    tx: &mut WorkspaceTx,
    workspace: &str,
    sides: Vec<Side>,
    batch: Batch<'_>,
) -> FtResult<Discovery> {
    if sides.is_empty() {
        return Ok(Discovery::default());
    }
    let mut transfers = transfers::Transfers::default();
    let Scan {
        prior,
        anchors,
        mut index,
        peers,
        history,
    } = scan(tx, workspace, sides, &batch, &mut transfers).await?;
    let mut created = transfers.suggest(tx, workspace).await?;
    let mut matches = orders::preferred(&index, &peers, &prior.expenses, &history);
    let mut refunds = history.refunds(prior);
    refunds.count_candidates(&index, &peers);
    matches.take_partial(&mut index, &anchors, &peers, &mut refunds, &mut created);
    let mut preferred = matches.full;
    events::unique_refunds(&mut preferred, &peers);
    refunds::suggest(
        &mut index,
        &anchors,
        &preferred,
        &peers,
        &mut refunds,
        &mut created,
    )?;
    let payments = mirrors::suggest(&index, &anchors, &peers, &refunds, &created)?;
    created.extend(payments);
    Ok(Discovery {
        pairs: created,
        joints: refunds.match_channels()?,
    })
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
    expected: &Discovery,
    active_joints: &std::collections::BTreeSet<usize>,
    decisions: &BTreeMap<usize, Decision>,
) -> FtResult<Vec<i64>> {
    let workspace = &access.workspace;
    let mut sides = Vec::new();
    let mut bindings = BTreeMap::new();
    let mut selected = std::collections::BTreeSet::new();
    for row in stored(tx, workspace, ids, Selection::Available { replacing: &[] }).await? {
        let Some(mut side) = decode(row, None)? else {
            continue;
        };
        selected.insert(side.part.parent);
        if let Some(index) = new_rows.get(&side.part.parent) {
            let local = planned_id(*index);
            bindings.insert(local, (side.part.parent, side.part.id));
            side.part.parent = local;
            side.part.id = local;
        }
        sides.push(side);
    }
    let batch = Batch {
        selected,
        updates: &BTreeMap::new(),
    };
    let actual = discover(tx, workspace, sides, batch).await?;
    if &actual != expected {
        return Err(FtError::conflict("plan_changed"));
    }
    let mut created = Vec::with_capacity(actual.pairs.len() + 2 * active_joints.len());
    let mut targets = Vec::with_capacity(decisions.len());
    let bind = |mut proposal: Proposal| -> FtResult<Proposal> {
        for end in [&mut proposal.primary, &mut proposal.secondary]
            .into_iter()
            .chain(&mut proposal.alternatives)
        {
            if end.transaction < 0 {
                (end.transaction, end.component) = *bindings
                    .get(&end.transaction)
                    .ok_or_else(|| FtError::conflict("plan_changed"))?;
            }
        }
        Ok(proposal)
    };
    for (index, proposal) in actual.pairs.into_iter().enumerate() {
        let mut proposal = bind(proposal)?;
        let decision = decisions.get(&index).copied();
        // 导入时的明确决定只涉及预览列出的两端。只有延后处理才需要保存备选。
        if matches!(
            decision,
            Some(Decision::Explicit(
                ImportRelationAction::Accept | ImportRelationAction::Ignore
            ))
        ) {
            proposal.alternatives.clear();
        }
        if matches!(decision, Some(Decision::Automatic)) && !proposal.verified() {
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
    let mut groups = Vec::new();
    for (index, joint) in actual.joints.into_iter().enumerate() {
        let confirmed = active_joints.contains(&index);
        let action = |p: usize| {
            decisions
                .get(&p)
                .map_or(ImportRelationAction::Defer, |d| d.action())
        };
        let group_action = joint.action(action);
        if confirmed && group_action != ImportRelationAction::Accept {
            return Err(FtError::conflict("plan_changed"));
        }
        // 消费还没合并时，本次已接受的抵扣独立生效。
        // 只有未决定的抵扣才和待合并的流水一起留给详情处理。
        let mut ids = Vec::new();
        if !confirmed {
            match group_action {
                ImportRelationAction::Ignore => continue,
                ImportRelationAction::Accept if joint.payment.is_none() => {
                    return Err(FtError::conflict("common_field_conflict"));
                }
                ImportRelationAction::Accept => continue,
                ImportRelationAction::Defer => {}
            }
            ids.extend_from_slice(&joint.pending);
            ids.extend(
                joint
                    .requires()
                    .filter(|&p| action(p) == ImportRelationAction::Defer)
                    .map(|p| created[p]),
            );
        } else if joint.payment.is_none() {
            // 消费之前就已合并。撤销新退款时不能拆开原消费。
            ids.extend(joint.requires().map(|p| created[p]));
        }
        for proposal in joint
            .payment
            .into_iter()
            .chain(joint.refunds.into_iter().map(|r| r.pair))
            .chain(joint.previous)
        {
            let id = persist_relation(tx, workspace, bind(proposal)?).await?;
            ids.push(id);
            if confirmed {
                targets.push((id, "confirmed", "matcher"));
            }
            created.push(id);
        }
        groups.push((ids, confirmed));
    }
    decision::apply(tx, access, &targets).await?;
    for (ids, confirmed) in groups {
        let group = uuid::Uuid::new_v4().to_string();
        let sql = format!(
            "UPDATE transaction_relations SET decision_group_id=$1, row_revision=row_revision+1
            WHERE workspace_id=$2 AND id IN ({})
            AND state=$4 AND active AND decision_group_id IS NULL AND row_revision<9223372036854775807",
            changed_ids(tx, 3)
        );
        macro_rules! update {
            ($db:expr) => {
                sqlx::query(sqlx::AssertSqlSafe(sql.as_str()))
                    .bind(group)
                    .bind(workspace)
                    .bind(json!(ids).to_string())
                    .bind(if confirmed { "confirmed" } else { "draft" })
                    .execute(&mut **$db)
                    .await
                    .map_err(storage)?
                    .rows_affected()
            };
        }
        let affected = match tx {
            WorkspaceTx::Sqlite(db) => update!(db),
            WorkspaceTx::Postgres(db) => update!(db),
        };
        if affected != ids.len() as u64 {
            return Err(FtError::conflict("plan_changed"));
        }
    }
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
        proof,
        fixed,
        alternatives,
        ..
    } = proposal;
    let anchor = match fixed {
        Fixed::Primary => &primary,
        Fixed::Secondary => &secondary,
    };
    let amount = if kind == "refund_offset" {
        secondary.amount.clone()
    } else {
        Amount::from_fact(&primary.amount)?.magnitude().to_string()
    };
    let evidence = json!({
        "rule": kind,
        "proof":proof,
        "amount": &amount,
        "gap_days": (secondary.occurred-primary.occurred) / DAY,
    })
    .to_string();
    let now = LedgerTime::now();
    let relation_id = match tx {
        WorkspaceTx::Sqlite(conn) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_component_id, secondary_component_id, anchor_component_id, primary_role, secondary_role, applied_amount, created_by, created_at, state, active, evidence, row_revision, decision_source) VALUES (?1, ?2, ?3, ?4, ?12, ?5, ?6, ?13, ?7, ?8, ?9, 'matcher', ?10, 'draft', 1, ?11, 1, 'rule') RETURNING id",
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
        .bind(anchor.transaction)
        .bind(anchor.component)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
        WorkspaceTx::Postgres(conn) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_component_id, secondary_component_id, anchor_component_id, primary_role, secondary_role, applied_amount, created_by, created_at, state, active, evidence, row_revision, decision_source) VALUES ($1, $2, $3, $4, $12, $5, $6, $13, $7, $8, $9::numeric, 'matcher', $10::timestamptz, 'draft', true, $11::json, 1, 'rule') RETURNING id::bigint",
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
        .bind(anchor.transaction)
        .bind(anchor.component)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
    };
    for side in [primary, secondary].into_iter().chain(alternatives) {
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
