//! 从退款端分配消费。无论哪一端先入账，都只处理至少一端属于本批的组合。
use super::{
    events::{Peers, Position},
    graph, joint, orders, Anchors, Index, MatchPosition, Proof, Proposal, Side, REFUND_WINDOW,
};
use ft_core::FtResult;
use std::collections::{BTreeMap, BTreeSet};

#[derive(Default)]
struct Expenses {
    all: BTreeSet<MatchPosition>,
    current: BTreeSet<MatchPosition>,
}

impl Expenses {
    fn add(&mut self, expense: &Side, current: bool) {
        let position = expense.position();
        if current {
            self.current.insert(position.clone());
        }
        self.all.insert(position);
    }

    fn remove(&mut self, expense: &Side) {
        let position = expense.position();
        self.current.remove(&position);
        self.all.remove(&position);
    }

    fn nearest(&self, time: i64, new_refund: bool) -> Option<Position> {
        let candidates = if new_refund { &self.all } else { &self.current };
        let latest = candidates
            .range(MatchPosition::window(time - REFUND_WINDOW, time))
            .next_back()?;
        // 只取最近时间，避免反向遍历也翻转同一时刻的来源优先顺序。
        let first = candidates
            .range(MatchPosition::window(latest.time, latest.time))
            .next()?;
        Some((first.time, first.parent))
    }
}

pub(super) fn suggest(
    index: &mut Index,
    anchors: &Anchors,
    preferred: &Peers,
    peers: &Peers,
    refunds: &mut joint::Refunds,
    created: &mut Vec<Proposal>,
) -> FtResult<()> {
    // 先登记原订单。已被订单证据占用的消费和同笔支付另一侧，都不能被普通建议抢占。
    let mut merchants = BTreeMap::<_, Expenses>::new();
    // 尚未合并的渠道不能借用另一端的商户。已确认的同笔支付仍共用事件证据。
    let scope = |side: &Side| {
        refunds
            .requires_own_source(side)
            .then(|| side.source.clone())
    };
    let mut returns = Vec::new();
    for (key, bucket) in index.iter() {
        for side in bucket.values() {
            let id = side.part.parent;
            if !key.negative {
                returns.push((key, side));
            } else if !key.reversal
                && !preferred.contains_key(&id)
                && !peers
                    .get(&id)
                    .is_some_and(|peer| preferred.contains_key(&peer.1))
            {
                let name = side.counterparty.trim().to_lowercase();
                if !name.is_empty() {
                    merchants
                        .entry((key, name, scope(side)))
                        .or_default()
                        .add(side, anchors.contains_key(&id));
                }
            }
        }
    }
    returns.sort_unstable_by_key(|(_, side)| {
        (
            !preferred.contains_key(&side.part.parent),
            side.refund_priority(),
        )
    });
    let mut matched = Vec::new();
    for (key, refund) in returns {
        let id = refund.part.parent;
        let current = anchors.contains_key(&id);
        let time = refund.occurred.micros();
        let mut opposite = key.clone();
        opposite.negative = true;
        let Some((opposite, bucket)) = index.get_key_value(&opposite) else {
            continue;
        };
        let ordered = preferred.get(&id);
        let position = if let Some(&position) = ordered {
            if !current && !anchors.contains_key(&position.1) {
                continue;
            }
            position
        } else {
            if key.reversal {
                continue;
            }
            let name = refund.counterparty.trim().to_lowercase();
            let Some(position) =
                [Some(refund.source.clone()), None]
                    .into_iter()
                    .find_map(|source| {
                        merchants
                            .get(&(opposite, name.clone(), source))
                            .and_then(|expenses| expenses.nearest(time, current))
                    })
            else {
                continue;
            };
            position
        };
        let Some(expense) = bucket.get(&position) else {
            continue;
        };
        let Ok(edge) = graph::propose(key.kind, &expense.part, &refund.part) else {
            continue;
        };
        let mut proposal = Proposal::new("refund_offset", expense, refund, edge.roles);
        if ordered.is_some() && orders::supports_original_order(expense) {
            proposal.proof = Some(Proof::OriginalOrder);
            proposal.projection()?;
        }
        let mirror = peers
            .get(&expense.part.parent)
            .and_then(|peer| bucket.get(peer));
        for used in std::iter::once(expense).chain(mirror) {
            let name = used.counterparty.trim().to_lowercase();
            if let Some(rows) = merchants.get_mut(&(opposite, name, scope(used))) {
                rows.remove(used);
            }
        }
        if mirror.is_none() && !peers.contains_key(&id) {
            matched.push((
                created.len(),
                opposite.clone(),
                position,
                key.clone(),
                (time, id),
            ));
        }
        created.push(proposal);
    }
    for (i, paid_key, paid, refund_key, returned) in matched {
        let expense = index.get_mut(&paid_key).and_then(|b| b.remove(&paid));
        let refund = index.get_mut(&refund_key).and_then(|b| b.remove(&returned));
        let (Some(expense), Some(refund)) = (expense, refund) else {
            return Err(ft_core::FtError::conflict("plan_changed"));
        };
        refunds.add(joint::Origin::Planned(i), expense, refund);
    }
    Ok(())
}
