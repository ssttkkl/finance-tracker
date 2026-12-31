//! 确认关联后，按现金组成项验证资金归属，再交给收支投影计算。
use super::projection::{self, Fact, Kind, Projection, Relation};
use super::Amount;
use crate::{FtError, FtResult};
use std::collections::{BTreeMap, BTreeSet};
use Kind::*;

pub struct Part {
    pub id: i64,
    pub parent: i64,
    pub account: i64,
    pub currency: String,
    pub amount: Amount,
    pub record_type: String,
    pub subtype: String,
}

#[derive(Clone)]
pub struct Edge {
    pub id: i128,
    pub kind: Kind,
    pub primary: i64,
    pub secondary: i64,
    pub from: i64,
    pub to: i64,
    pub roles: (String, String),
    pub applied: Option<Amount>,
    pub active: bool,
    pub state: String,
}

fn error(code: &'static str) -> FtError {
    FtError::internal(code)
}
fn incomplete() -> FtError {
    error("relation_endpoint_incomplete")
}
fn incompatible() -> FtError {
    error("relation_endpoint_incompatible")
}
fn amount_error() -> FtError {
    error("relation_amount_invalid")
}
fn occupied() -> FtError {
    error("relation_endpoint_occupied")
}
fn data_error() -> FtError {
    error("relation_data_invalid")
}

pub fn valid_record_type(kind: Option<&str>, subtype: Option<&str>) -> bool {
    let Some(kind) = kind else {
        return subtype.is_none_or(|s| {
            matches!(
                s,
                "ordinary_transfer"
                    | "cross_border_remittance"
                    | "internal_account_transfer"
                    | "currency_exchange"
                    | "credit_repayment"
                    | "withdraw_to_bank"
                    | "not_applicable"
            )
        });
    };
    let expected: &[&str] = match kind {
        "transfer_in" | "transfer_out" => &[
            "ordinary_transfer",
            "cross_border_remittance",
            "internal_account_transfer",
        ],
        "fx_in" | "fx_out" => &["currency_exchange"],
        "repayment" => &["credit_repayment"],
        "withdrawal_in" | "withdrawal_out" => &["withdraw_to_bank"],
        "consumption" | "refund" | "reversal" | "transfer_reversal" | "income"
        | "investment_in" | "investment_out" | "interest" | "fee" | "other" => &["not_applicable"],
        _ => return false,
    };
    subtype.is_none_or(|s| expected.contains(&s))
}
impl Part {
    fn valid_type(&self) -> bool {
        valid_record_type(Some(&self.record_type), Some(&self.subtype))
    }
    fn positive(&self) -> bool {
        !self.amount.is_zero() && !self.amount.negative()
    }
    fn expense(&self) -> bool {
        self.amount.negative() && matches!(self.record_type.as_str(), "consumption" | "refund")
    }
    fn refund(&self) -> bool {
        self.positive() && self.record_type == "refund"
    }
}

/// 人工选择现金部分时推导方向和角色。调用方仍须将新边放入完整关联组执行 derive。
pub fn propose(kind: Kind, anchor: &Part, target: &Part) -> FtResult<Edge> {
    if anchor.parent == target.parent || anchor.amount.is_zero() || target.amount.is_zero() {
        return Err(incompatible());
    }
    let (a, b) = if kind != PaymentMirror && anchor.positive() {
        (target, anchor)
    } else {
        (anchor, target)
    };
    let (left, right) = match kind {
        PaymentMirror if a.refund() => ("refund", "refund"),
        PaymentMirror => ("expense", "expense"),
        RefundOffset if b.record_type == "transfer_reversal" => ("p2p_out", "p2p_in"),
        RefundOffset => ("expense", "refund"),
        TransferPair => ("outgoing", "incoming"),
    };
    let edge = Edge {
        // 已保存的关联使用数据库 i64 主键，预览边只参与本次计算。
        id: i128::MAX,
        kind,
        primary: a.parent,
        secondary: b.parent,
        from: a.id,
        to: b.id,
        roles: (left.into(), right.into()),
        applied: None,
        active: true,
        state: "confirmed".into(),
    };
    check_roles(&edge, a, b)?;
    Ok(edge)
}

// 还款只可与这次实际扣款核对，不能因此成为普通退款的消费端。
fn repayment_charge<'a>(a: &'a Part, b: &'a Part) -> Option<&'a Part> {
    let charge = match (a.record_type.as_str(), b.record_type.as_str()) {
        ("repayment", "consumption") => b,
        ("consumption", "repayment") => a,
        _ => return None,
    };
    (a.amount.negative() && b.amount.negative() && a.valid_type() && b.valid_type())
        .then_some(charge)
}

fn check_roles(e: &Edge, a: &Part, b: &Part) -> FtResult<()> {
    let roles = (e.roles.0.as_str(), e.roles.1.as_str());
    let valid = match (e.kind, roles) {
        (PaymentMirror, ("expense", "expense")) => {
            (a.expense() && b.expense()) || repayment_charge(a, b).is_some()
        }
        (PaymentMirror, ("refund", "refund")) => a.refund() && b.refund(),
        (RefundOffset, ("expense", "refund")) => {
            matches!(
                a.record_type.as_str(),
                "consumption" | "refund" | "investment_out"
            ) && ((a.amount.negative() && b.refund())
                || (a.amount.is_zero() && b.amount.is_zero() && b.record_type == "refund"))
        }
        (RefundOffset, ("p2p_out", "p2p_in")) => {
            (a.record_type == "transfer_reversal"
                || (a.record_type == "transfer_out" && a.subtype == "ordinary_transfer"))
                && b.record_type == "transfer_reversal"
                && a.amount.negative()
                && b.positive()
        }
        (TransferPair, ("outgoing", "incoming")) => {
            matches!(
                a.record_type.as_str(),
                "transfer_out" | "withdrawal_out" | "repayment" | "fx_out"
            ) && matches!(
                b.record_type.as_str(),
                "transfer_in" | "withdrawal_in" | "repayment" | "fx_in"
            ) && a.amount.negative()
                && b.positive()
        }
        _ => false,
    };
    if !valid {
        return Err(error("relation_role_incompatible"));
    }
    if e.kind != TransferPair && a.account != b.account {
        return Err(error("relation_account_mismatch"));
    }
    let same = a.currency.eq_ignore_ascii_case(&b.currency);
    if e.kind != TransferPair && !same {
        return Err(error("relation_currency_mismatch"));
    }
    if e.kind != RefundOffset && same && a.amount.magnitude() != b.amount.magnitude() {
        return Err(amount_error());
    }
    Ok(())
}

type Index<'a> = BTreeMap<i64, &'a Part>;
struct Inputs<'a> {
    facts: BTreeMap<i64, &'a Fact>,
    parts: Index<'a>,
    children: BTreeMap<i64, Vec<i64>>,
    funding: BTreeSet<i64>,
}

impl<'a> Inputs<'a> {
    fn validate(facts: &'a [Fact], parts: &'a [Part], funding: &[i64]) -> FtResult<Self> {
        let mut parents = BTreeMap::new();
        for f in facts {
            if f.draft || f.id <= 0 || parents.insert(f.id, f).is_some() {
                return Err(incomplete());
            }
        }
        let mut index = BTreeMap::new();
        let mut children: BTreeMap<i64, Vec<i64>> = BTreeMap::new();
        let mut reserved: BTreeSet<_> = funding.iter().copied().collect();
        for p in parts {
            if p.id <= 0
                || p.account <= 0
                || p.currency.len() != 3
                || !p.currency.bytes().all(|b| b.is_ascii_alphabetic())
                || index.insert(p.id, p).is_some()
                || !parents.contains_key(&p.parent)
            {
                return Err(incomplete());
            }
            if !p.valid_type() {
                return Err(incompatible());
            }
            children.entry(p.parent).or_default().push(p.id);
            if parents[&p.parent].funding.is_some() {
                reserved.insert(p.id);
            }
        }
        for f in facts {
            let ids = children.get(&f.id).ok_or_else(incompatible)?;
            let first = index[&ids[0]];
            let amount = f.amount.as_ref().ok_or_else(incompatible)?;
            let mut total = Amount::default();
            for id in ids {
                let p = index[id];
                if f.normalized_currency().as_deref() != Some(&p.currency.to_ascii_uppercase())
                    || (!p.amount.is_zero()
                        && (amount.is_zero() || p.amount.negative() != amount.negative()))
                    || (!f.record_type.is_empty() && p.record_type != f.record_type)
                    || (!f.subtype.is_empty() && p.subtype != f.subtype)
                    || p.record_type != first.record_type
                    || p.subtype != first.subtype
                {
                    return Err(incompatible());
                }
                total += &p.amount;
            }
            if &total != amount
                || (f.aggregate && f.account.is_some())
                || (!f.aggregate && (ids.len() != 1 || f.account != Some(first.account)))
            {
                return Err(incompatible());
            }
        }
        if reserved.iter().any(|id| !index.contains_key(id)) {
            return Err(incomplete());
        }
        Ok(Self {
            facts: parents,
            parts: index,
            children,
            funding: reserved,
        })
    }

    fn prepare<'b>(&self, edges: &'b [Edge]) -> FtResult<Vec<(&'b Edge, Amount)>> {
        let mut ids = BTreeSet::new();
        let mut keys = BTreeSet::new();
        let mut transfers = BTreeSet::new();
        let mut repayment_parts = BTreeSet::new();
        let mut result = vec![];
        for e in edges {
            if e.id <= 0
                || !ids.insert(e.id)
                || !matches!(e.state.as_str(), "draft" | "confirmed" | "ignored")
            {
                return Err(data_error());
            }
            if e.applied.as_ref().is_some_and(Amount::negative) {
                return Err(amount_error());
            }
            if !e.active || e.state != "confirmed" {
                continue;
            }
            let a = self.parts.get(&e.from).ok_or_else(incomplete)?;
            let b = self.parts.get(&e.to).ok_or_else(incomplete)?;
            if a.parent != e.primary || b.parent != e.secondary || a.parent == b.parent {
                return Err(incomplete());
            }
            check_roles(e, a, b)?;
            let pair = if e.kind == PaymentMirror && e.from > e.to {
                (e.to, e.from)
            } else {
                (e.from, e.to)
            };
            if !keys.insert((e.kind, pair)) {
                return Err(data_error());
            }
            if self.funding.contains(&e.from) || self.funding.contains(&e.to) {
                return Err(occupied());
            }
            let amount = e.applied.clone().unwrap_or_else(|| {
                if e.kind == TransferPair {
                    Amount::default()
                } else {
                    b.amount.magnitude()
                }
            });
            if amount > a.amount.magnitude()
                || amount > b.amount.magnitude()
                || (e.kind != TransferPair
                    && amount.is_zero()
                    && (!a.amount.is_zero() || !b.amount.is_zero()))
            {
                return Err(amount_error());
            }
            match e.kind {
                PaymentMirror => {
                    if amount != a.amount.magnitude() {
                        return Err(amount_error());
                    }
                    if let Some(charge) = repayment_charge(a, b) {
                        if !self.facts[&a.parent].imported || !self.facts[&b.parent].imported {
                            return Err(incompatible());
                        }
                        // 非聚合流水已在 validate 中校验只有一个分项。
                        if self.facts[&charge.parent].aggregate {
                            return Err(error("relation_aggregate_unsupported"));
                        }
                        repayment_parts.extend([a.id, b.id]);
                    }
                }
                RefundOffset => {
                    if amount.is_zero()
                        && [a.parent, b.parent]
                            .iter()
                            .any(|id| !self.facts[id].amount.as_ref().is_some_and(Amount::is_zero))
                    {
                        return Err(incompatible());
                    }
                }
                TransferPair => {
                    if !amount.is_zero() {
                        return Err(amount_error());
                    }
                    if self.children[&a.parent].len() != 1 || self.children[&b.parent].len() != 1 {
                        return Err(error("relation_aggregate_unsupported"));
                    }
                    if !transfers.insert(a.id) || !transfers.insert(b.id) {
                        return Err(occupied());
                    }
                }
            }
            result.push((e, amount));
        }
        // 按分项限制占用，不限制同一次还款的其他付款分项，也不依赖边的处理顺序。
        if !repayment_parts.is_empty() {
            let mut seen = BTreeSet::new();
            for (edge, _) in &result {
                for id in [edge.from, edge.to] {
                    if repayment_parts.contains(&id) && !seen.insert(id) {
                        return Err(occupied());
                    }
                }
            }
        }
        Ok(result)
    }
}

/// 用同一个编号标记通过关联直接或间接相连的成员。编号只用于本次计算。
pub fn representatives(
    ids: impl Iterator<Item = i64>,
    pairs: impl Iterator<Item = (i64, i64)>,
) -> BTreeMap<i64, i64> {
    let mut result = BTreeMap::new();
    for group in projection::components(ids, pairs) {
        let root = group[0];
        for id in group {
            result.insert(id, root);
        }
    }
    result
}

fn complete_amounts(
    input: &Inputs,
    parents: &BTreeMap<i64, i64>,
    components: &BTreeMap<i64, i64>,
) -> FtResult<Vec<Fact>> {
    let mut events: BTreeMap<i64, Vec<i64>> = BTreeMap::new();
    for (&id, &event) in parents {
        events.entry(event).or_default().push(id);
    }
    let mut result = vec![];
    for members in events.values() {
        let mut all = BTreeSet::new();
        for id in members {
            let mut seen = BTreeSet::new();
            for part in &input.children[id] {
                let key = components[part];
                if !seen.insert(key) {
                    return Err(incompatible());
                }
                all.insert(key);
            }
        }
        // 每个父流水的组成项均为全集的子集，去重后数量相等即完整覆盖。
        let mut covered = members
            .iter()
            .filter(|id| input.children[id].len() == all.len());
        let basis = input.facts[covered.next().ok_or_else(incompatible)?];
        for id in covered {
            let other = input.facts[id];
            if basis.amount != other.amount
                || basis.normalized_currency() != other.normalized_currency()
            {
                return Err(incompatible());
            }
        }
        for id in members {
            let mut fact = input.facts[id].clone();
            fact.amount = basis.amount.clone();
            result.push(fact);
        }
    }
    Ok(result)
}

/// 输入限关系涉及的正式流水。返回结果引用原始成员 ID，不改变来源金额。
pub fn derive(
    facts: &[Fact],
    parts: &[Part],
    edges: &[Edge],
    funding: &[i64],
) -> FtResult<Vec<Projection>> {
    let input = Inputs::validate(facts, parts, funding)?;
    let prepared = input.prepare(edges)?;
    let mirrors = prepared.iter().filter(|(e, _)| e.kind == PaymentMirror);
    let components = representatives(
        input.parts.keys().copied(),
        mirrors.clone().map(|(e, _)| (e.from, e.to)),
    );
    let parents = representatives(
        input.facts.keys().copied(),
        mirrors.map(|(e, _)| (e.primary, e.secondary)),
    );
    let mut allocations = BTreeMap::new();
    let mut targets = BTreeMap::new();
    let mut refunds = BTreeSet::new();
    let mut logical = vec![];
    for (e, amount) in prepared {
        let mut allocation = None;
        if e.kind == RefundOffset {
            let key = (components[&e.from], components[&e.to]);
            if allocations
                .insert(key, amount.clone())
                .is_some_and(|old| old != amount)
            {
                return Err(amount_error());
            }
            let target = parents[&e.primary];
            let source = parents[&e.secondary];
            if targets
                .insert(source, target)
                .is_some_and(|old| old != target)
            {
                return Err(occupied());
            }
            refunds.insert(source);
            allocation = Some((key.0.to_string(), key.1.to_string()));
        }
        logical.push(Relation {
            id: e.id,
            kind: e.kind,
            primary: e.primary,
            secondary: e.secondary,
            applied: Some(amount),
            allocation,
        });
    }
    let mut spent: BTreeMap<i64, Amount> = BTreeMap::new();
    for ((a, b), amount) in allocations {
        for key in [a, b] {
            *spent.entry(key).or_default() += &amount;
        }
    }
    for part in parts {
        let used = spent.entry(components[&part.id]).or_default();
        let max = part.amount.magnitude();
        if *used > max {
            return Err(error("relation_refund_exceeds_remaining"));
        }
        if refunds.contains(&parents[&part.parent]) && *used != max {
            return Err(error("relation_refund_incomplete"));
        }
    }
    let economic = complete_amounts(&input, &parents, &components)?;
    logical.sort_by_key(|r| r.id);
    projection::build(&economic, &logical).map_err(|_| error("relation_graph_invalid"))
}
