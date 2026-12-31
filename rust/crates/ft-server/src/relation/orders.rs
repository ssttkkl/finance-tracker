//! 按账户、币种和退回类型查找唯一订单，再检查金额。
use super::{graph, Amount, Index, Kind, Proposal, Side, REFUND_WINDOW, RETURN_WINDOW};
use ft_import::identity::valid_provider_id;
use serde_json::Value;
use std::collections::BTreeMap;

pub(super) struct Order {
    pub(super) scope: Option<String>,
    pub(super) transaction: Option<String>,
    pub(super) merchant: Option<String>,
    pub(super) merchant_alias: Option<String>,
    pub(super) timed: bool,
    pub(super) method: Option<String>,
    pub(super) owner: Option<String>,
    pub(super) conflicting: bool,
    pub(super) returned_transfer: bool,
}

impl Order {
    pub(super) fn check_merchant_alias(&mut self, source: &str, raw: &str) {
        use ft_import::effects::{self, Fields};
        let Ok(fields) = serde_json::from_str::<Fields>(raw) else {
            // 原文缺失时只停用同卡证明，不影响已保存的原订单退款依据。
            self.method = None;
            return;
        };
        let evidence = effects::payment_references(source, &fields);
        if evidence.get("payment_id_conflict") == Some(&Value::Bool(true)) {
            self.method = None;
        }
        self.merchant_alias = evidence
            .get("payment_merchant_alias")
            .and_then(Value::as_str)
            .map(str::to_owned);
    }

    pub(super) fn read(meta: &Value) -> Self {
        let number = |name: &str| {
            meta[name]
                .as_str()
                .and_then(valid_provider_id)
                .map(str::to_owned)
        };
        Self {
            scope: number("platform_scope"),
            transaction: number("txn_id"),
            merchant: number("merchant_order_id"),
            merchant_alias: number("payment_merchant_alias"),
            timed: meta["payment_time_to_second"] == true,
            method: number("payment_card").or_else(|| number("payment_method")),
            owner: number("_source_account_identifier"),
            returned_transfer: ft_import::record_type::wechat_returned_transfer(
                meta["txn_type"].as_str().unwrap_or_default(),
                meta["_wechat_direction"].as_str().unwrap_or_default(),
                meta["platform_status"].as_str().unwrap_or_default(),
            ),
            conflicting: meta["payment_id_conflict"].as_bool().unwrap_or(false),
        }
    }
}

type Position = (i64, i64);
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub(super) enum Number {
    Order,
    IncomingTransaction,
    OutgoingTransaction,
}
pub(super) type Reference<'a> = (&'a str, Option<&'a str>, Number, &'a str);

pub(super) fn supports_original_order(side: &Side) -> bool {
    matches!(side.source.as_str(), "wechat" | "alipay")
}

pub(super) fn references(side: &Side) -> Vec<Reference<'_>> {
    let order = &side.order;
    // 银行的商户单号能帮助找到消费，但未明确引用原交易，只能建议。
    if !supports_original_order(side) {
        return match (order.owner.as_deref(), order.merchant.as_deref()) {
            (Some(owner), Some(id)) => vec![(&side.source, Some(owner), Number::Order, id)],
            _ => Vec::new(),
        };
    }
    let Some(transaction) = order.transaction.as_deref() else {
        return Vec::new();
    };
    let source = side.source.as_str();
    // 微信昵称不能把同号订单分成多个唯一订单。来源不一致只能否决匹配。
    let scope = if source == "wechat" {
        None
    } else {
        order.scope.as_deref()
    };
    if source == "alipay" && scope.is_none() {
        return Vec::new();
    }
    if side.transfer_return() {
        // 商户单号必须引用对侧交易单号。两边只写了相同商户单号不足以证明退回。
        let (own, peer) = if side.part.amount.negative() {
            (Number::OutgoingTransaction, Number::IncomingTransaction)
        } else {
            (Number::IncomingTransaction, Number::OutgoingTransaction)
        };
        let mut numbers = vec![(source, scope, own, transaction)];
        if let Some(id) = order.merchant.as_deref() {
            numbers.push((source, scope, peer, id));
        }
        return numbers;
    }
    let reference = |number| (source, scope, Number::Order, number);
    match (source, side.part.amount.negative()) {
        ("wechat", expense) => order
            .merchant
            .as_deref()
            .into_iter()
            .chain((!expense).then_some(transaction))
            .map(reference)
            .collect(),
        ("alipay", true) => vec![reference(transaction)],
        ("alipay", false) => transaction
            .match_indices(['_', '*'])
            .filter(|(i, _)| *i > 0 && i + 1 < transaction.len())
            .map(|(i, _)| reference(&transaction[..i]))
            .collect(),
        _ => Vec::new(),
    }
}

// 时间有序。只需最近两项就能区分没有匹配、唯一和多项匹配。
#[derive(Default)]
struct Recent {
    latest: Option<Position>,
    previous: Option<Position>,
}

impl Recent {
    fn add(&mut self, current: Position) {
        if self.latest != Some(current) {
            self.previous = self.latest.replace(current);
        }
    }

    fn within(&self, time: i64, window: i64) -> impl Iterator<Item = Position> {
        [self.latest, self.previous]
            .into_iter()
            .flatten()
            .filter(move |(at, _)| time.abs_diff(*at) <= window as u64)
    }
}

// 金额不属于订单身份。同号的其他消费或退款即使金额不同，也会影响唯一性。
#[derive(PartialEq, Eq, PartialOrd, Ord)]
pub(super) struct Scope {
    account: Option<i64>,
    currency: String,
    reversal: bool,
}

impl From<&super::Key> for Scope {
    fn from(key: &super::Key) -> Self {
        Self {
            account: key.account,
            currency: key.currency.clone(),
            reversal: key.reversal,
        }
    }
}

type Bucket<'a> = BTreeMap<Position, &'a Side>;

#[derive(Default)]
struct Orders<'a> {
    expenses: Bucket<'a>,
    refunds: Bucket<'a>,
    evidence_only: std::collections::BTreeSet<i64>,
}

type Lookup<'a> = BTreeMap<Reference<'a>, Recent>;

fn unique(side: &Side, peers: &Lookup<'_>) -> Option<Position> {
    let mut matched = None;
    let window = if side.transfer_return() {
        RETURN_WINDOW
    } else {
        REFUND_WINDOW
    };
    for number in references(side) {
        if let Some(recent) = peers.get(&number) {
            for position in recent.within(side.occurred.micros(), window) {
                if matched.is_some_and(|prior| prior != position) {
                    return None;
                }
                matched = Some(position);
            }
        }
    }
    matched
}

#[derive(Default)]
pub(super) struct Matches {
    reserved: std::collections::BTreeSet<i64>,
    pub full: BTreeMap<i64, Position>,
    partial: BTreeMap<i64, (Amount, Vec<Proposal>)>,
    shared: std::collections::BTreeSet<i64>,
}

impl Matches {
    pub fn take_partial(
        &mut self,
        index: &mut Index,
        anchors: &super::Anchors,
        peers: &super::events::Peers,
        refunds: &mut super::joint::Refunds,
        suggestions: &mut Vec<Proposal>,
    ) {
        let mut reserved = std::mem::take(&mut self.reserved);
        let mut channels = BTreeMap::new();
        for (expense, (mut net, mut group)) in std::mem::take(&mut self.partial) {
            if self.shared.contains(&expense) {
                // 原订单唯一的单笔全额退款仍走原来的自动判断。
                if group.len() == 1 && net.is_zero() && group[0].remaining.is_none() {
                    group.clear();
                }
                group.retain(|p| anchors.contains_key(&p.secondary.transaction));
                let later =
                    refunds.match_later(&mut group, index, anchors, suggestions.len(), &mut net);
                if net.negative() || net.is_zero() {
                    refunds.later.extend(later);
                }
            }
            if group.is_empty() && (net.negative() || net.is_zero()) {
                continue;
            }
            reserved.insert(expense);
            if let Some(&(_, peer)) = peers.get(&expense) {
                reserved.insert(peer);
            }
            for link in &group {
                reserved.insert(link.secondary.transaction);
            }
            if net.negative() || net.is_zero() {
                let count = group.len();
                let mut selected = Vec::new();
                for link in group {
                    let refund = link.secondary.transaction;
                    if !anchors.contains_key(&link.primary.transaction)
                        && !anchors.contains_key(&refund)
                    {
                        continue;
                    }
                    if !self.shared.contains(&expense) {
                        selected.push((refund, suggestions.len()));
                    }
                    suggestions.push(link);
                }
                if selected.len() == count {
                    channels.insert(expense, selected);
                }
            }
        }
        // 有明确原订单时，不再按商户和等额寻找另一笔消费。
        if reserved.is_empty() {
            return;
        }
        refunds.retain_expenses(|id| !reserved.contains(id) || channels.contains_key(id));
        let mut removed = BTreeMap::new();
        for rows in index.values_mut() {
            for ((_, id), side) in rows.extract_if(.., |(_, id), _| reserved.contains(id)) {
                removed.insert(id, side);
            }
        }
        for (expense, selected) in channels {
            let rows = selected
                .into_iter()
                .map(|(id, pos)| Some((super::joint::Origin::Planned(pos), removed.remove(&id)?)))
                .collect::<Option<Vec<_>>>();
            if let Some(rows) = rows {
                if let Some(paid) = removed.remove(&expense) {
                    refunds.add_channel(paid, rows);
                } else {
                    refunds.extend(expense, rows);
                }
            }
        }
    }
}

fn match_orders(group: &Orders, reversal: bool, peers: &super::events::Peers, pairs: &mut Matches) {
    let Orders {
        expenses,
        refunds,
        evidence_only,
    } = group;
    let precedes = |expense: i64, refund: i64| expense < refund || (!reversal && expense == refund);
    // 顺序扫描，只查退款发生前的消费。索引键只由消费产生。
    let mut orders = Lookup::new();
    let mut candidates = BTreeMap::new();
    let mut paid = expenses.iter().peekable();
    for (refund, side) in refunds {
        while let Some((position, expense)) = paid.next_if(|(pos, _)| precedes(pos.0, refund.0)) {
            for number in references(expense) {
                orders.entry(number).or_default().add(*position);
            }
        }
        if let Some(expense) = unique(side, &orders) {
            if evidence_only.contains(&expense.1) || evidence_only.contains(&refund.1) {
                continue;
            }
            let paid = expenses[&expense];
            let total = paid.part.amount.magnitude();
            if total == side.part.amount && paid.remaining.is_none() {
                candidates.insert(*refund, expense);
            }
            if reversal
                || paid.order.conflicting
                || side.order.conflicting
                || paid.order.scope != side.order.scope
            {
                continue;
            }
            let (net, proposals) = pairs.partial.entry(paid.event()).or_insert_with(|| {
                let mut balance = paid.remaining.as_ref().unwrap_or(&paid.part.amount).clone();
                balance += &paid.pending_amount;
                (balance, Vec::new())
            });
            *net += &side.part.amount;
            if total < side.part.amount || paid.remaining.is_some() {
                pairs.reserved.insert(refund.1);
            }
            if paid.mirror.is_some() {
                pairs.shared.insert(paid.event());
            }
            if total > side.part.amount || (total == side.part.amount && paid.mirror.is_some()) {
                if let Ok(edge) = graph::propose(Kind::RefundOffset, &paid.part, &side.part) {
                    proposals.push(Proposal::new("refund_offset", paid, side, edge.roles));
                }
            }
        }
    }
    for (position, side) in refunds {
        if let Some(expense) = candidates.get(position) {
            if pairs
                .partial
                .get(&expenses[expense].event())
                .is_some_and(|(net, _)| !net.negative() && !net.is_zero())
            {
                pairs.reserved.insert(side.part.parent);
            }
        }
    }
    if candidates.is_empty() {
        return;
    }
    // 逆序检查每笔消费之后的退款。同一退款可能通过多个字段命中，按流水去重。
    orders
        .values_mut()
        .for_each(|recent| *recent = Recent::default());
    let mut returned = refunds.iter().rev().peekable();
    for (expense, side) in expenses.iter().rev() {
        while let Some((position, refund)) = returned.next_if(|(pos, _)| precedes(expense.0, pos.0))
        {
            for number in references(refund) {
                if let Some(recent) = orders.get_mut(&number) {
                    recent.add(*position);
                }
            }
        }
        if !supports_original_order(side) && !peers.contains_key(&expense.1) {
            continue;
        }
        let Some(refund) = unique(side, &orders) else {
            continue;
        };
        let compatible = !side.order.conflicting
            && refunds.get(&refund).is_some_and(|peer| {
                !peer.order.conflicting && side.order.scope == peer.order.scope
            });
        if compatible && candidates.get(&refund) == Some(expense) {
            pairs.full.insert(refund.1, *expense);
            pairs.full.insert(expense.1, refund);
        }
    }
}

pub(super) fn preferred(
    index: &Index,
    peers: &super::events::Peers,
    prior: &[Side],
    history: &super::events::History,
) -> Matches {
    let mut pairs = Matches::default();
    let mut scopes = BTreeMap::<Scope, Orders>::new();
    for (key, rows) in index {
        let group = scopes.entry(Scope::from(key)).or_default();
        let bucket = if key.negative {
            &mut group.expenses
        } else {
            &mut group.refunds
        };
        bucket.extend(rows.iter().map(|(&position, side)| (position, side)));
    }
    for expense in prior.iter().filter(|expense| expense.remaining.is_some()) {
        if let Some(key) = expense.key() {
            if let Some(group) = scopes.get_mut(&Scope::from(&key)) {
                group
                    .expenses
                    .insert((expense.occurred.micros(), expense.part.parent), expense);
            }
        }
    }
    // 优先保留可用的同笔支付和剩余退款额度。其他已入账流水只参加双向计数。
    for side in history.occupied().chain(prior) {
        let Some(key) = side.key() else { continue };
        let Some(group) = scopes.get_mut(&Scope::from(&key)) else {
            continue;
        };
        let bucket = if key.negative {
            &mut group.expenses
        } else {
            &mut group.refunds
        };
        let id = side.part.parent;
        if let std::collections::btree_map::Entry::Vacant(entry) =
            bucket.entry((side.occurred.micros(), id))
        {
            entry.insert(side);
            group.evidence_only.insert(id);
        }
    }
    for (scope, group) in scopes {
        if !group.expenses.is_empty() && !group.refunds.is_empty() {
            match_orders(&group, scope.reversal, peers, &mut pairs);
        }
    }
    pairs
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::relation::decode;

    fn side(id: i64, order: &str, amount: &str) -> (Position, Side) {
        let kind = if amount.starts_with('-') {
            "consumption"
        } else {
            "refund"
        };
        let metadata = serde_json::json!({"txn_id":order,"platform_scope":"a"});
        let row = (
            id,
            1,
            kind.into(),
            "not_applicable".into(),
            amount.into(),
            "商户".into(),
            "2026-01-01T10:00:00Z".into(),
            id,
            1,
            "CNY".into(),
            amount.into(),
            Some("alipay".into()),
            Some(metadata.to_string()),
            String::new(),
            "[]".into(),
            order.into(),
        );
        let side = decode(row, None).unwrap().unwrap();
        ((side.occurred.micros(), id), side)
    }

    #[test]
    fn many_unmatched_prefixes_do_not_displace_an_order() {
        let mut index = Index::new();
        let insert = |index: &mut Index, (position, side): (Position, Side)| {
            index
                .entry(side.key().unwrap())
                .or_default()
                .insert(position, side);
        };
        insert(&mut index, side(1, "purchase", "-26"));
        insert(&mut index, side(2, "purchase_1", "26"));
        let suffix = "_".repeat(500);
        for i in 3..1003 {
            insert(&mut index, side(i, &format!("{i}{suffix}1"), "26"));
        }
        let pairs = preferred(&index, &BTreeMap::new(), &[], &Default::default()).full;
        assert_eq!(pairs.len(), 2);
        assert_eq!(pairs[&1].1, 2);
        insert(&mut index, side(1003, "purchase*2", "26"));
        let pairs = preferred(&index, &BTreeMap::new(), &[], &Default::default()).full;
        assert!(pairs.is_empty());
    }
}
