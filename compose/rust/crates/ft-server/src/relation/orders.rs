//! 同一账户、金额和币种内，先找两端都唯一的订单对应。
use super::{Index, Side, REFUND_WINDOW, RETURN_WINDOW};
use ft_import::identity::valid_provider_id;
use serde_json::Value;
use std::collections::BTreeMap;

pub(super) struct Order {
    scope: Option<String>,
    transaction: String,
    merchant: Option<String>,
}

impl Order {
    pub(super) fn read(source: &str, meta: &Value) -> Option<Self> {
        if !matches!(source, "wechat" | "alipay") {
            return None;
        }
        let number = |name: &str| {
            meta[name]
                .as_str()
                .and_then(valid_provider_id)
                .map(str::to_owned)
        };
        let scope = number("platform_scope");
        if source == "alipay" && scope.is_none() {
            return None;
        }
        Some(Self {
            scope,
            transaction: number("txn_id")?,
            merchant: number("merchant_order_id"),
        })
    }
}

type Position = (i64, i64);
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum Number {
    Order,
    IncomingTransaction,
    OutgoingTransaction,
}
type Reference<'a> = (&'a str, Option<&'a str>, Number, &'a str);

fn references(side: &Side) -> Vec<Reference<'_>> {
    let Some(order) = &side.order else {
        return Vec::new();
    };
    let source = side.source.as_str();
    // 微信昵称不能把同号订单分成多个唯一订单。来源不一致只能否决匹配。
    let scope = if source == "wechat" {
        None
    } else {
        order.scope.as_deref()
    };
    let transaction = order.transaction.as_str();
    if side.part.record_type == "transfer_reversal" {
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

type Bucket = BTreeMap<Position, Side>;
type Lookup<'a> = BTreeMap<Reference<'a>, Recent>;

fn unique(side: &Side, peers: &Lookup<'_>) -> Option<Position> {
    let mut matched = None;
    let window = if side.part.record_type == "transfer_reversal" {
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

fn match_orders(
    expenses: &Bucket,
    refunds: &Bucket,
    reversal: bool,
    pairs: &mut BTreeMap<i64, Position>,
) {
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
            candidates.insert(*refund, expense);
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
        let Some(refund) = unique(side, &orders) else {
            continue;
        };
        let same_source = side
            .order
            .as_ref()
            .zip(refunds.get(&refund).and_then(|peer| peer.order.as_ref()))
            .is_some_and(|(a, b)| a.scope == b.scope);
        if same_source && candidates.get(&refund) == Some(expense) {
            pairs.insert(refund.1, *expense);
            pairs.insert(expense.1, refund);
        }
    }
}

pub(super) fn preferred(index: &Index) -> BTreeMap<i64, Position> {
    let mut pairs = BTreeMap::new();
    for (key, expenses) in index {
        if !key.negative || expenses.is_empty() {
            continue;
        }
        let mut opposite = key.clone();
        opposite.negative = false;
        if let Some(refunds) = index.get(&opposite).filter(|rows| !rows.is_empty()) {
            match_orders(expenses, refunds, key.reversal, &mut pairs);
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
        let expenses = Bucket::from([side(1, "purchase", "-26")]);
        let mut refunds = Bucket::from([side(2, "purchase_1", "26")]);
        let suffix = "_".repeat(500);
        for i in 3..1003 {
            let (position, row) = side(i, &format!("{i}{suffix}1"), "26");
            refunds.insert(position, row);
        }
        let mut pairs = BTreeMap::new();
        match_orders(&expenses, &refunds, false, &mut pairs);
        assert_eq!(pairs.len(), 2);
        assert_eq!(pairs[&1].1, 2);
        let (position, other) = side(1003, "purchase*2", "26");
        refunds.insert(position, other);
        pairs.clear();
        match_orders(&expenses, &refunds, false, &mut pairs);
        assert!(pairs.is_empty());
    }
}
