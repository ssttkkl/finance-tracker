//! 在同一版本的活动流水和已确认关系上派生收支。待处理问题由调用方标在对应事实上。
use super::{mapped, tables, Amount};
use crate::{FtError, FtResult, LedgerTime};
use chrono::Datelike;
use serde::Serialize;
use std::collections::{BTreeMap, BTreeSet};

#[derive(Debug, Clone)]
pub struct Fact {
    pub id: i64,
    pub account: Option<i64>,
    pub occurred: Option<LedgerTime>,
    pub created: Option<LedgerTime>,
    pub amount: Option<Amount>,
    pub currency: Option<String>,
    pub source: String,
    pub source_key: Vec<String>,
    pub imported: bool,
    pub funding: Option<i64>,
    pub aggregate: bool,
    pub draft: bool,
    pub attention: bool,
    pub record_type: String,
    pub subtype: String,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    PaymentMirror,
    TransferPair,
    RefundOffset,
}
use Kind::*;

impl std::str::FromStr for Kind {
    type Err = FtError;
    fn from_str(raw: &str) -> FtResult<Self> {
        match raw {
            "payment_mirror" => Ok(PaymentMirror),
            "transfer_pair" => Ok(TransferPair),
            "refund_offset" => Ok(RefundOffset),
            _ => Err(invalid()),
        }
    }
}

#[derive(Debug, Clone)]
pub struct Relation {
    pub id: i128,
    pub kind: Kind,
    pub primary: i64,
    pub secondary: i64,
    pub applied: Option<Amount>,
    pub allocation: Option<(String, String)>,
}

#[derive(Debug)]
pub struct Projection {
    pub root: i64,
    pub amount: Option<Amount>,
    pub economic: Option<&'static str>,
    pub visible: bool,
    pub hidden: Option<&'static str>,
    pub label: Option<&'static str>,
    pub members: Vec<i64>,
    pub roles: BTreeMap<i64, BTreeSet<&'static str>>,
    pub compositions: BTreeSet<Kind>,
    pub relations: Vec<i128>,
    pub funding: Option<i64>,
    pub state: &'static str,
    pub eligible: bool,
    pub attention: usize,
    pub roots: Vec<i64>,
    pub occurred: Option<LedgerTime>,
    pub sort_at: LedgerTime,
}

fn bad_fact() -> FtError {
    FtError::internal("projection.invalid_fact")
}
fn invalid() -> FtError {
    FtError::internal("projection.invalid_relation")
}
type Facts<'a> = BTreeMap<i64, &'a Fact>;

impl Fact {
    pub fn normalized_currency(&self) -> Option<String> {
        self.currency.as_deref().map(|s| mapped(s, tables::UPPER))
    }

    fn validate(&self) -> FtResult<()> {
        if self.id <= 0
            || [self.occurred, self.created]
                .into_iter()
                .flatten()
                .any(|t| !(1..=9999).contains(&t.utc().year()))
            || self.account.is_some_and(|id| id <= 0)
            || self
                .normalized_currency()
                .is_some_and(|c| c.len() != 3 || !c.bytes().all(|b| b.is_ascii_uppercase()))
            || (self.draft && (self.funding.is_some() || self.occurred.or(self.created).is_none()))
            || (!self.draft
                && (self.occurred.is_none() || self.amount.is_none() || self.currency.is_none()))
        {
            return Err(bad_fact());
        }
        Ok(())
    }

    fn representative(&self) -> (u8, Option<LedgerTime>, Vec<u16>) {
        let rank = match self.source.to_ascii_lowercase().as_str() {
            "alipay" | "wechat" | "weixin" | "支付宝" | "微信" => 0,
            "ccb_debit" | "ccb_credit" | "icbc_debit" | "icbc_credit" | "icbc_asia" | "bank"
            | "debit" | "credit" => 1,
            _ => 2,
        };
        let identity = serde_json::json!(self.source_key).to_string();
        (rank, self.occurred, identity.encode_utf16().collect())
    }
}

/// 单笔正式流水与未合并的导入预览共用同一口径。业务零元没有收支方向。
pub fn standalone_economic(kind: &str, subtype: &str, amount: &Amount) -> Option<&'static str> {
    if amount.is_zero() {
        None
    } else if matches!(kind, "transfer_in" | "transfer_out")
        && subtype == "internal_account_transfer"
    {
        Some("internal_transfer")
    } else if amount.negative() {
        Some("expense")
    } else {
        Some("income")
    }
}

impl Projection {
    pub fn confirmation(&self) -> &'static str {
        if self.attention > 0 {
            "pending"
        } else {
            "confirmed"
        }
    }
    fn single(f: &Fact) -> FtResult<Self> {
        let adjustment = !f.draft
            && f.funding.is_none()
            && f.amount.as_ref().is_some_and(Amount::is_zero)
            && (!f.imported || f.source_key.is_empty());
        let economic = if f.draft {
            None
        } else if adjustment || f.funding.is_some() {
            Some("internal_transfer")
        } else {
            f.amount
                .as_ref()
                .and_then(|amount| standalone_economic(&f.record_type, &f.subtype, amount))
        };
        Ok(Self {
            root: f.id,
            amount: if f.funding.is_some() {
                Some(Amount::default())
            } else {
                f.amount.clone()
            },
            economic,
            visible: !adjustment,
            hidden: adjustment.then_some("balance_adjustment"),
            label: if f.funding.is_some() {
                Some("bank_security_transfer")
            } else {
                adjustment.then_some("balance_adjustment")
            },
            members: vec![f.id],
            roles: BTreeMap::from([(f.id, BTreeSet::from(["root"]))]),
            compositions: BTreeSet::new(),
            relations: vec![],
            funding: f.funding,
            state: if f.draft { "draft" } else { "posted" },
            eligible: !f.draft,
            attention: usize::from(f.draft || f.attention),
            roots: if f.draft { vec![] } else { vec![f.id] },
            occurred: f.occurred,
            sort_at: f.occurred.or(f.created).ok_or_else(bad_fact)?,
        })
    }
}

/// 每个节点只遍历一次。使用显式栈，长关联链不占用调用栈。
pub fn components(
    ids: impl Iterator<Item = i64>,
    relations: impl Iterator<Item = (i64, i64)>,
) -> Vec<Vec<i64>> {
    let mut graph: BTreeMap<i64, Vec<i64>> = BTreeMap::new();
    for (a, b) in relations {
        graph.entry(a).or_default().push(b);
        graph.entry(b).or_default().push(a);
    }
    let mut seen = BTreeSet::new();
    let mut groups = vec![];
    for id in ids {
        if !seen.insert(id) {
            continue;
        }
        let mut stack = vec![id];
        let mut group = vec![];
        while let Some(n) = stack.pop() {
            group.push(n);
            for &other in graph.get(&n).into_iter().flatten() {
                if seen.insert(other) {
                    stack.push(other);
                }
            }
        }
        group.sort_unstable();
        groups.push(group);
    }
    groups
}

pub fn build(facts: &[Fact], relations: &[Relation]) -> FtResult<Vec<Projection>> {
    let mut by_id = Facts::new();
    for f in facts {
        f.validate()?;
        if by_id.insert(f.id, f).is_some() {
            return Err(bad_fact());
        }
    }
    let mut seen = BTreeSet::new();
    let mut edges: BTreeMap<i64, Vec<&Relation>> = BTreeMap::new();
    let mut relation_ids = BTreeSet::new();
    for r in relations {
        let (a, b) = (r.primary, r.secondary);
        let key = if r.kind == PaymentMirror && a > b {
            (r.kind, b, a)
        } else {
            (r.kind, a, b)
        };
        if r.id <= 0
            || !relation_ids.insert(r.id)
            || a == b
            || [a, b].iter().any(|k| by_id.get(k).is_none_or(|f| f.draft))
            || (!seen.insert(key) && r.applied.is_none())
            || r.applied.as_ref().is_some_and(Amount::negative)
            || r.allocation
                .as_ref()
                .is_some_and(|(x, y)| r.kind != RefundOffset || x.is_empty() || y.is_empty())
        {
            return Err(invalid());
        }
        edges.entry(a).or_default().push(r);
    }
    let mut result = Vec::new();
    for group in components(
        by_id.keys().copied(),
        relations.iter().map(|r| (r.primary, r.secondary)),
    ) {
        if group.len() == 1 {
            result.push(Projection::single(by_id[&group[0]])?);
            continue;
        }
        let mut selected: Vec<_> = group
            .iter()
            .flat_map(|k| edges.remove(k).unwrap_or_default())
            .collect();
        selected.sort_by_key(|r| r.id);
        result.push(combine(&by_id, group, selected)?);
    }
    result.sort_by_cached_key(|p| format!("cash:{}", p.root));
    Ok(result)
}

fn check_pair(r: &Relation, facts: &Facts) -> FtResult<()> {
    let (a, b) = (facts[&r.primary], facts[&r.secondary]);
    let (left, right) = (
        a.amount.as_ref().ok_or_else(bad_fact)?,
        b.amount.as_ref().ok_or_else(bad_fact)?,
    );
    let same = a.normalized_currency() == b.normalized_currency();
    match r.kind {
        PaymentMirror => {
            let partial = (a.aggregate || b.aggregate)
                && r.applied.as_ref().is_some_and(|v| {
                    !v.is_zero() && v <= &left.magnitude() && v <= &right.magnitude()
                });
            if !same || left.negative() != right.negative() || (left != right && !partial) {
                return Err(invalid());
            }
        }
        TransferPair => {
            if left.is_zero()
                || right.is_zero()
                || left.negative() == right.negative()
                || same && left.magnitude() != right.magnitude()
            {
                return Err(invalid());
            }
        }
        RefundOffset => {}
    }
    Ok(())
}

fn canonical_members(
    group: &[i64],
    edges: &[&Relation],
    facts: &Facts,
) -> FtResult<BTreeMap<i64, i64>> {
    let mut canonical = BTreeMap::new();
    for members in components(
        group.iter().copied(),
        edges
            .iter()
            .filter(|r| r.kind == PaymentMirror)
            .map(|r| (r.primary, r.secondary)),
    ) {
        let mut keys = BTreeSet::new();
        for id in &members {
            let key = &facts[id].source_key;
            if key.is_empty() {
                return Err(bad_fact());
            }
            if !keys.insert(key) {
                return Err(invalid());
            }
        }
        let root = *members
            .iter()
            .min_by_key(|id| facts[id].representative())
            .ok_or_else(invalid)?;
        for id in members {
            canonical.insert(id, root);
        }
    }
    Ok(canonical)
}

type Logical<'a> = BTreeMap<(Kind, i64, i64), Vec<&'a Relation>>;

fn tree_root(canonical: &BTreeMap<i64, i64>, edges: &Logical) -> FtResult<i64> {
    let nodes: BTreeSet<_> = canonical.values().copied().collect();
    let mut roots = nodes.clone();
    let mut outgoing: BTreeMap<i64, Vec<i64>> = BTreeMap::new();
    for &(_, a, b) in edges.keys() {
        if !roots.remove(&b) {
            return Err(invalid());
        }
        outgoing.entry(a).or_default().push(b);
    }
    if roots.len() != 1 {
        return Err(invalid());
    }
    let root = *roots.first().ok_or_else(invalid)?;
    let mut reached = BTreeSet::new();
    let mut stack = vec![root];
    while let Some(id) = stack.pop() {
        if !reached.insert(id) {
            return Err(invalid());
        }
        stack.extend(outgoing.remove(&id).unwrap_or_default());
    }
    if reached != nodes {
        return Err(invalid());
    }
    Ok(root)
}

fn applied_refund(relations: &[&Relation], facts: &Facts) -> FtResult<Option<Amount>> {
    let explicit: Vec<_> = relations
        .iter()
        .filter_map(|r| r.applied.as_ref().filter(|a| !a.is_zero()))
        .collect();
    if explicit.is_empty() {
        return Ok(relations[0].applied.clone());
    }
    let mut total = Amount::default();
    if relations.iter().any(|r| r.allocation.is_some()) {
        let mut allocations = BTreeMap::new();
        for r in relations {
            let key = r.allocation.as_ref().ok_or_else(invalid)?;
            let amount = r.applied.as_ref().ok_or_else(invalid)?;
            if allocations
                .insert(key, amount)
                .is_some_and(|previous| previous != amount)
            {
                return Err(invalid());
            }
        }
        for amount in allocations.values() {
            total += amount;
        }
    } else {
        let values = |r: &Relation| (&facts[&r.primary].amount, &facts[&r.secondary].amount);
        let duplicate = explicit.iter().all(|a| *a == explicit[0])
            && relations.iter().all(|r| values(r) == values(relations[0]));
        if duplicate {
            return Ok(Some(explicit[0].clone()));
        }
        for amount in explicit {
            total += amount;
        }
    }
    Ok(Some(total))
}

fn offset(facts: &Facts, root: i64, edges: &Logical) -> FtResult<Amount> {
    let mut net = facts[&root].amount.clone().ok_or_else(bad_fact)?;
    let zero = edges.keys().all(|&(_, a, b)| {
        [a, b]
            .iter()
            .all(|k| facts[k].amount.as_ref().is_some_and(Amount::is_zero))
    });
    for (&(_, a, b), relations) in edges {
        let (expense, refund) = (facts[&a], facts[&b]);
        let debit = expense.amount.as_ref().ok_or_else(bad_fact)?;
        let credit = refund.amount.as_ref().ok_or_else(bad_fact)?;
        if expense.normalized_currency() != refund.normalized_currency()
            || (!zero && (!debit.negative() || credit.negative() || credit.is_zero()))
            || applied_refund(relations, facts)?
                .as_ref()
                .is_some_and(|v| v != credit)
        {
            return Err(invalid());
        }
        net += credit;
    }
    if !net.negative() && !net.is_zero() {
        return Err(invalid());
    }
    Ok(net)
}

fn transfer_label(group: &[i64], facts: &Facts) -> &'static str {
    if group.iter().any(|id| facts[id].record_type == "repayment") {
        "credit_repayment"
    } else if group
        .iter()
        .any(|id| matches!(facts[id].record_type.as_str(), "fx_out" | "fx_in"))
    {
        "currency_exchange"
    } else if group
        .iter()
        .any(|id| facts[id].subtype == "cross_border_remittance")
    {
        "cross_currency_remittance"
    } else {
        "ordinary_transfer"
    }
}

fn combine(facts: &Facts, mut group: Vec<i64>, edges: Vec<&Relation>) -> FtResult<Projection> {
    for r in &edges {
        check_pair(r, facts)?;
    }
    let canonical = canonical_members(&group, &edges, facts)?;
    let mut logical = Logical::new();
    let mut roles: BTreeMap<_, _> = group.iter().map(|&id| (id, BTreeSet::new())).collect();
    for &r in &edges {
        if r.kind == PaymentMirror {
            roles.entry(r.secondary).or_default().insert("mirror");
            continue;
        }
        let (a, b) = (canonical[&r.primary], canonical[&r.secondary]);
        if a != b {
            logical.entry((r.kind, a, b)).or_default().push(r);
        }
    }
    let root = tree_root(&canonical, &logical)?;
    if facts[&root].funding.is_some() {
        return Err(invalid());
    }
    roles.entry(root).or_default().insert("root");
    let mut result = Projection::single(facts[&root])?;
    for (&(kind, _, _), same) in &logical {
        let r = same[0];
        if kind == TransferPair {
            roles.entry(r.primary).or_default().insert("transfer");
            roles.entry(r.secondary).or_default().insert("transfer");
        } else {
            roles.entry(r.secondary).or_default().insert("refund");
        }
    }
    let transfers = logical.keys().any(|k| k.0 == TransferPair);
    let refunds = logical.keys().any(|k| k.0 == RefundOffset);
    if transfers && refunds {
        return Err(invalid());
    }
    if transfers || refunds {
        result.visible = true;
        result.hidden = None;
        if transfers {
            result.amount = Some(Amount::default());
            result.economic = Some("internal_transfer");
            result.label = Some(transfer_label(&group, facts));
        } else {
            result.amount = Some(offset(facts, root, &logical)?);
            result.economic = Some("expense");
            result.label = group
                .iter()
                .any(|id| facts[id].record_type == "transfer_reversal")
                .then_some("p2p_return");
        }
    }
    result.roles = roles;
    result.roots = group
        .iter()
        .copied()
        .filter(|id| canonical[id] == root)
        .collect();
    result.relations = edges.iter().map(|r| r.id).collect();
    result.compositions = edges.iter().map(|r| r.kind).collect();
    result.attention = group.iter().filter(|id| facts[id].attention).count();
    group.sort_by_key(|id| (*id != root, facts[id].occurred, *id));
    result.members = group;
    Ok(result)
}
