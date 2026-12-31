//! 已确认同笔支付的两条消费共用一次退款额度。只把完整且未冲销的事件加入退款索引。
use super::{Amount, Index, Side};
use std::collections::BTreeMap;

pub(super) type Position = (i64, i64);
pub(super) type Peers = BTreeMap<i64, Position>;

#[derive(Default)]
pub(super) struct History {
    observed: BTreeMap<i64, Side>,
    payments: BTreeMap<i64, Vec<Side>>,
    refunds: BTreeMap<i64, Vec<Side>>,
}

impl History {
    pub(super) fn observe(&mut self, side: Side) {
        self.observed.insert(side.part.parent, side);
    }

    pub(super) fn occupied(&self) -> impl Iterator<Item = &Side> {
        self.observed
            .values()
            .chain(self.refunds.values().flatten())
    }

    pub(super) fn collect(
        &mut self,
        relation: i64,
        kind: &str,
        applied: Option<String>,
        side: Side,
    ) -> ft_core::FtResult<()> {
        if kind == "payment_mirror"
            && side.part.record_type == "consumption"
            && side.part.amount.negative()
        {
            self.payments.entry(relation).or_default().push(side);
        } else if kind == "refund_offset" {
            let amount = applied
                .as_deref()
                .map(super::Amount::from_fact)
                .transpose()?;
            if side.part.amount.negative()
                || amount.is_none_or(|value| value.is_zero() || value == side.part.amount)
            {
                self.refunds.entry(relation).or_default().push(side);
            } else {
                self.observe(side);
            }
        }
        Ok(())
    }

    pub(super) fn include_payments(&mut self, index: &mut Index) -> Peers {
        let mut peers = Peers::new();
        for members in std::mem::take(&mut self.payments).into_values() {
            let Ok([mut a, mut b]) = <[Side; 2]>::try_from(members) else {
                continue;
            };
            let Some(key) = a.key() else { continue };
            if b.key().as_ref() != Some(&key) {
                continue;
            }
            let bucket = index.entry(key).or_default();
            let pa = (a.occurred.micros(), a.part.parent);
            let pb = (b.occurred.micros(), b.part.parent);
            a.mirror = Some(pb.1);
            b.mirror = Some(pa.1);
            peers.insert(pa.1, pb);
            peers.insert(pb.1, pa);
            bucket.insert(pa, a);
            bucket.insert(pb, b);
        }
        peers
    }

    pub(super) fn refunds(self, prior: Prior) -> super::joint::Refunds {
        use super::joint::{Origin, Refunds};
        let mut refunds = Refunds::default();
        for side in self.occupied() {
            refunds.count(side);
        }
        let mut returned = BTreeMap::new();
        for (id, members) in self.refunds {
            let mut rows = members.into_iter();
            match (rows.next(), rows.next(), rows.next()) {
                (Some(a), Some(b), None) => refunds.add(Origin::Saved(id), a, b),
                (Some(side), None, None) if !side.part.amount.negative() => {
                    returned.insert(side.part.parent, (id, side));
                }
                _ => {}
            }
        }
        // 单条关系扫描只取独立建议的退款端。必须收齐全部抵扣，不能选择其中一部分合并。
        for expense in prior.expenses {
            refunds.count(&expense);
            let Some(usage) = prior.usage.get(&expense.part.parent) else {
                continue;
            };
            if usage.blocked || expense.remaining.is_none() {
                continue;
            }
            let mut rows = Vec::new();
            for (id, amount) in usage.confirmed.iter().chain(&usage.pending) {
                let Some((link, side)) = returned.remove(id) else {
                    continue;
                };
                if side.part.amount != *amount {
                    continue;
                }
                let pending = usage.pending.contains_key(id);
                if expense.mirror.is_some() {
                    refunds.add_saved(&expense, side, pending.then_some(link));
                } else {
                    let origin = if pending {
                        Origin::Pending(link)
                    } else {
                        Origin::Saved(link)
                    };
                    rows.push((origin, side));
                }
            }
            if !rows.is_empty() && rows.len() == usage.confirmed.len() + usage.pending.len() {
                refunds.add_channel(expense, rows);
            }
        }
        refunds
    }
}

// 两个渠道各有一个明确的原订单退回时，不能把任一笔单独当作唯一退款。
pub(super) fn unique_refunds(orders: &mut Peers, peers: &Peers) {
    for (&id, &(_, peer)) in peers {
        if orders.contains_key(&id) && orders.contains_key(&peer) {
            for member in [id, peer] {
                if let Some((_, refund)) = orders.remove(&member) {
                    orders.remove(&refund);
                }
            }
        }
    }
}

#[derive(Default)]
struct Usage {
    confirmed: BTreeMap<i64, Amount>,
    pending: BTreeMap<i64, Amount>,
    mirror: Option<i64>,
    pending_payment: bool,
    blocked: bool,
}

impl Usage {
    fn record(
        &mut self,
        state: &str,
        applied: Option<String>,
        peer: Option<i64>,
        refund: Option<i64>,
    ) -> ft_core::FtResult<()> {
        if state == "pending_payment" {
            self.pending_payment = true;
        } else if let Some(id) = peer {
            if self.mirror.replace(id).is_some() {
                self.blocked = true;
            }
        } else if let (Some(raw), Some(refund)) = (applied, refund) {
            let amount = Amount::from_fact(&raw)?;
            if amount.negative() || amount.is_zero() {
                self.blocked = true;
            } else if state == "draft" {
                self.pending.insert(refund, amount);
            } else {
                self.confirmed.insert(refund, amount);
            }
        } else {
            self.blocked = true;
        }
        Ok(())
    }

    // 两条消费共用一份额度。仅有同笔支付、尚无退款的情况由 History 处理。
    fn apply(&self, side: &mut Side, usage: &BTreeMap<i64, Usage>) {
        // 等待核对或忽略的合并只限制重新配对，不占用本渠道的退款额度。
        side.pending_payment = self.pending_payment;
        if self.blocked
            || (self.confirmed.is_empty() && self.pending.is_empty()) && self.mirror.is_none()
        {
            return;
        }
        let peer = match self.mirror {
            Some(id) => {
                let Some(peer) = usage.get(&id) else { return };
                if peer.blocked || peer.mirror != Some(side.part.parent) {
                    return;
                }
                side.mirror = Some(id);
                Some(peer)
            }
            None => None,
        };
        // 同笔退款优先使用已抵扣金额，仍待确认的另一份来源不能再占一次额度。
        let mut net = side.part.amount.clone();
        let mut pending = Amount::default();
        let mut seen = BTreeMap::new();
        for (charges, other, total) in [
            (&self.confirmed, peer.map(|p| &p.confirmed), &mut net),
            (&self.pending, peer.map(|p| &p.pending), &mut pending),
        ] {
            for (event, amount) in charges.iter().chain(other.into_iter().flatten()) {
                match seen.insert(event, amount) {
                    Some(old) if old != amount => return,
                    Some(_) => {}
                    None => *total += amount,
                }
            }
        }
        if peer.is_some() && net == side.part.amount && pending.is_zero() {
            return;
        }
        side.remaining = Some(net);
        side.pending_amount = pending;
    }
}

#[derive(Default)]
pub(super) struct Prior {
    pub expenses: Vec<Side>,
    usage: BTreeMap<i64, Usage>,
}

// 只按原订单继续查找已有退款的消费。待确认的退款占用额度，不计入净支出。
pub(super) async fn previous_expenses(
    tx: &mut super::WorkspaceTx,
    workspace: &str,
    start: &str,
    end: &str,
    index: &Index,
    anchors: &super::Anchors,
    batch: &super::Batch<'_>,
) -> ft_core::FtResult<Prior> {
    use super::{orders, WorkspaceTx, FIELDS, MISSING_REFERENCE, POSTED, SOURCE};
    use std::collections::BTreeSet;
    let mut numbers = BTreeSet::new();
    let mut accounts = BTreeSet::new();
    let mut payments = BTreeSet::new();
    for (&id, (key, time)) in anchors {
        if key.reversal {
            continue;
        }
        let side = &index[key][&(*time, id)];
        if key.negative && side.part.record_type == "consumption" {
            payments.insert((key.clone(), side.occurred.local_date()));
            accounts.insert(side.part.account);
        } else if !key.negative && side.part.record_type == "refund" {
            numbers.extend(orders::references(side));
            accounts.insert(side.part.account);
        }
    }
    if numbers.is_empty() && payments.is_empty() {
        return Ok(Prior::default());
    }
    let (range, ids) = match tx {
        WorkspaceTx::Sqlite(_) => (
            "t.occurred_at BETWEEN $2 AND $3",
            "SELECT value FROM json_each($4)",
        ),
        WorkspaceTx::Postgres(_) => (
            "t.occurred_at BETWEEN $2::timestamptz AND $3::timestamptz",
            "SELECT value::bigint FROM json_array_elements_text($4::json)",
        ),
    };
    let changed = super::changed_ids(tx, 5);
    let retained = super::retained("r");
    // SQLite 对两列直接用 OR 时可能为每笔消费重扫工作区。分别查两端的组合索引。
    let touches = |relation: &str, transaction: &str| {
        match tx {
            WorkspaceTx::Sqlite(_) => format!(
                "{relation}.id IN (
                    SELECT id FROM transaction_relations WHERE workspace_id=$1 AND primary_transaction_id={transaction}
                    UNION ALL
                    SELECT id FROM transaction_relations WHERE workspace_id=$1 AND secondary_transaction_id={transaction})"
            ),
            WorkspaceTx::Postgres(_) => format!(
                "({relation}.primary_transaction_id={transaction} OR {relation}.secondary_transaction_id={transaction})"
            ),
        }
    };
    let expense_link = touches("r", "t.id");
    let refund_link = touches("m", "r.secondary_transaction_id");
    // 两端都要计入出现次数。分组抵扣只读取能对应同笔退款的完整成员。
    let sql = format!("WITH changed AS ({changed}) SELECT {FIELDS}, {MISSING_REFERENCE},
        CASE WHEN r.kind='payment_mirror' AND r.state IN ('draft','ignored')
            AND r.created_by='matcher' AND r.decision_group_id IS NULL
            THEN 'pending_payment' ELSE r.state END AS link_state,
        CASE WHEN r.primary_transaction_id=t.id AND r.kind='refund_offset'
            AND (r.decision_group_id IS NULL OR EXISTS (
                SELECT 1 FROM transaction_relations paired WHERE paired.workspace_id=r.workspace_id
                AND paired.decision_group_id=r.decision_group_id AND paired.active AND paired.state=r.state
                AND paired.kind='payment_mirror' AND paired.secondary_role='refund'
                AND r.secondary_transaction_id IN (paired.primary_transaction_id, paired.secondary_transaction_id)))
            THEN CAST(r.applied_amount AS TEXT) END AS applied,
        CASE WHEN r.kind='payment_mirror' AND r.state='confirmed' THEN
            CAST(CASE WHEN r.primary_transaction_id=t.id THEN r.secondary_transaction_id
                      ELSE r.primary_transaction_id END AS BIGINT) END AS mirror_id,
        CAST(CASE WHEN r.kind='refund_offset' THEN
            (SELECT CASE COUNT(*) WHEN 0 THEN r.secondary_transaction_id
                     WHEN 1 THEN MIN(m.primary_transaction_id) END
             FROM transaction_relations m WHERE m.workspace_id=r.workspace_id
             AND m.active AND (m.state='confirmed' OR (m.state='draft' AND m.decision_group_id IS NOT NULL)) AND m.kind='payment_mirror'
             AND m.secondary_role='refund' AND {refund_link})
            ELSE r.secondary_transaction_id END AS BIGINT) AS refund_event
        {SOURCE} JOIN transaction_relations r ON r.workspace_id=t.workspace_id AND {expense_link}
        {POSTED} AND {range} AND t.account_id IN ({ids}) AND t.record_type='consumption'
        AND r.active AND (r.state IN ('draft','confirmed') OR (r.state='ignored' AND r.kind='payment_mirror'))
        AND {retained}");
    macro_rules! query {
        ($db:expr,$backend:ty) => {
            sqlx::query::<$backend>(sqlx::AssertSqlSafe(sql.as_str()))
                .bind(workspace)
                .bind(start)
                .bind(end)
                .bind(serde_json::json!(accounts).to_string())
                .bind(batch.changed_ids())
                .try_map(|row| {
                    use sqlx::{FromRow, Row as _};
                    Ok((
                        super::Row::from_row(&row)?,
                        row.try_get::<Option<String>, _>("original_payment")?,
                        row.try_get::<String, _>("link_state")?,
                        row.try_get::<Option<String>, _>("applied")?,
                        row.try_get::<Option<i64>, _>("mirror_id")?,
                        row.try_get::<Option<i64>, _>("refund_event")?,
                    ))
                })
                .fetch_all(&mut **$db)
                .await
                .map_err(super::storage)?
        };
    }
    let rows = match tx {
        WorkspaceTx::Sqlite(db) => query!(db, sqlx::Sqlite),
        WorkspaceTx::Postgres(db) => query!(db, sqlx::Postgres),
    };
    let mut usage = BTreeMap::<i64, Usage>::new();
    let mut sides = Vec::new();
    for (row, original, state, amount, mirror, refund) in rows {
        let id = row.0;
        if batch.selected.contains(&id) {
            continue;
        }
        let first = !usage.contains_key(&id);
        usage
            .entry(id)
            .or_default()
            .record(&state, amount, mirror, refund)?;
        if !first {
            continue;
        }
        let Some(side) = batch.historical(row, original)? else {
            continue;
        };
        sides.push(side);
    }
    // 本批只有退款时，另一渠道的历史消费不会带有相同的来源订单号。
    // 先由本渠道订单找到消费，再按消费的日期和金额收齐另一渠道的候选。
    let referenced = |side: &Side| orders::references(side).iter().any(|n| numbers.contains(n));
    if !numbers.is_empty() {
        for side in index.values().flat_map(|b| b.values()).chain(&sides) {
            if side.part.record_type == "consumption" && referenced(side) {
                if let Some(key) = side.key() {
                    payments.insert((key, side.occurred.local_date()));
                }
            }
        }
    }
    sides.retain(|side| {
        side.key()
            .is_some_and(|key| payments.contains(&(key, side.occurred.local_date())))
    });
    for side in &mut sides {
        usage[&side.part.parent].apply(side, &usage);
    }
    Ok(Prior {
        expenses: sides,
        usage,
    })
}
