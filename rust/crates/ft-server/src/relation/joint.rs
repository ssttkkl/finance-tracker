//! 按消费收齐两边的退款。每笔都能唯一对应，才允许整组折叠。
use super::{
    events::Peers, graph, mirrors, orders, Endpoint, Index, Key, Kind, Part, Proposal, Side,
};
use chrono::NaiveDate;
use ft_contracts::ImportRelationAction as Action;
use ft_core::FtResult;
use std::collections::{BTreeMap, BTreeSet};

#[derive(PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub(crate) struct Joint {
    pub pending: Vec<i64>,
    pub payment: Option<Proposal>,
    pub refunds: Vec<RefundMirror>,
    pub previous: Vec<Proposal>,
}

impl Joint {
    // 预览和落库使用同一决定。即使两边已全退，前缀证据也只能整组核对。
    pub fn action(&self, decision: impl Fn(usize) -> Action) -> Action {
        let mut pending = !self.pending.is_empty()
            || self
                .refunds
                .iter()
                .any(|refund| matches!(refund.pair.proof, Some(super::Proof::JointRefundMerchant)));
        for position in self.requires() {
            match decision(position) {
                Action::Ignore => return Action::Ignore,
                Action::Defer => pending = true,
                Action::Accept => {}
            }
        }
        if pending {
            Action::Defer
        } else {
            Action::Accept
        }
    }

    pub fn full_mirrors(&self) -> Option<[&Proposal; 2]> {
        let payment = self.payment.as_ref()?;
        let [returned] = self.refunds.as_slice() else {
            return None;
        };
        (self.previous.is_empty()
            && payment.primary.amount.strip_prefix('-')
                == Some(returned.pair.primary.amount.as_str()))
        .then_some([payment, &returned.pair])
    }

    pub fn requires(&self) -> impl Iterator<Item = usize> + '_ {
        self.refunds.iter().flat_map(|r| r.requires.iter().copied())
    }
}

#[derive(PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub(crate) struct RefundMirror {
    pub requires: Vec<usize>,
    pub saved_relation: Option<i64>,
    pub pair: Proposal,
}

#[derive(Clone, Copy)]
pub(super) enum Origin {
    Planned(usize),
    Saved(i64),
    Pending(i64),
}

type Day = (Key, NaiveDate);
fn day(side: &Side) -> Option<Day> {
    Some((side.key()?, side.occurred.local_date()))
}

pub(super) struct SingleRefund<'a> {
    pub expense: &'a Side,
    pub origin: Origin,
    pub returned: &'a Side,
}

struct Channel {
    expense: Side,
    returns: BTreeMap<Day, (Origin, Side)>,
}

#[derive(Default)]
pub(super) struct Refunds {
    occurrences: BTreeMap<(Day, bool), BTreeSet<i64>>,
    channels: BTreeMap<i64, Channel>,
    saved: BTreeMap<(i64, Day), (i64, Side, Option<i64>)>,
    pub(super) later: Vec<Joint>,
}

impl Refunds {
    pub(super) fn add_saved(&mut self, expense: &Side, row: Side, pending: Option<i64>) {
        if expense.source == row.source
            && expense.part.record_type == "consumption"
            && row.part.record_type == "refund"
            && expense.part.account == row.part.account
            && expense.order.owner == row.order.owner
            && expense.order.scope == row.order.scope
        {
            if let Some(key) = day(&row) {
                self.saved.entry((expense.event(), key)).or_insert((
                    expense.part.parent,
                    row,
                    pending,
                ));
            }
        }
    }

    // 原消费已合并。只验证退款对，每一对都有各自的抵扣决定。
    pub(super) fn match_later(
        &self,
        group: &mut [Proposal],
        index: &Index,
        anchors: &super::Anchors,
        start: usize,
        net: &mut super::Amount,
    ) -> Vec<Joint> {
        use super::RefundEvent;
        let mut candidates = BTreeMap::new();
        let mut result = Vec::new();
        for (i, link) in group.iter().enumerate() {
            let id = link.secondary.transaction;
            let Some((key, time)) = anchors.get(&id) else {
                continue;
            };
            let Some(row) = index.get(key).and_then(|bucket| bucket.get(&(*time, id))) else {
                continue;
            };
            if !self.unique(row) {
                continue;
            }
            let Some(date) = day(row) else { continue };
            let pos = start + i;
            let (expense, other, previous, pending) =
                if let Some((paid, side, pending)) = self.saved.get(&(link.event, date.clone())) {
                    (*paid, side, None, *pending)
                } else if let Some((paid, side, prior)) = candidates.remove(&date) {
                    (paid, side, Some(prior), None)
                } else {
                    candidates.insert(date, (link.primary.transaction, row, pos));
                    continue;
                };
            if !self.unique(other)
                || expense == link.primary.transaction
                || orders::supports_original_order(row) == orders::supports_original_order(other)
            {
                continue;
            }
            let (platform, bank) = if orders::supports_original_order(row) {
                (row, other)
            } else {
                (other, row)
            };
            let Some(pair) = mirror(platform, bank, false) else {
                continue;
            };
            let requires = previous.into_iter().chain([pos]).collect();
            result.push(Joint {
                pending: pending.into_iter().collect(),
                payment: None,
                previous: vec![],
                refunds: vec![RefundMirror {
                    pair,
                    requires,
                    saved_relation: None,
                }],
            });
            *net -= &row.part.amount;
        }
        for joint in &result {
            if !joint.pending.is_empty() {
                continue;
            }
            for refund in &joint.refunds {
                for &pos in &refund.requires {
                    group[pos - start].refund_event = Some(if refund.requires.len() == 1 {
                        RefundEvent::Saved
                    } else {
                        RefundEvent::Incoming(refund.pair.primary.transaction)
                    });
                }
            }
        }
        result
    }

    pub(super) fn count(&mut self, side: &Side) {
        if !matches!(side.part.record_type.as_str(), "consumption" | "refund") {
            return;
        }
        if let Some(key) = day(side) {
            self.occurrences
                .entry((key, orders::supports_original_order(side)))
                .or_default()
                .insert(side.part.parent);
        }
    }

    pub(super) fn unique(&self, side: &Side) -> bool {
        day(side)
            .and_then(|key| {
                self.occurrences
                    .get(&(key, orders::supports_original_order(side)))
            })
            .is_some_and(|ids| ids.len() == 1 && ids.contains(&side.part.parent))
    }

    pub(super) fn count_candidates(&mut self, index: &Index, peers: &Peers) {
        for side in index.values().flat_map(|b| b.values()) {
            if !peers.contains_key(&side.part.parent) {
                self.count(side);
            }
        }
    }

    pub(super) fn add(&mut self, origin: Origin, a: Side, b: Side) {
        let (expense, returned) = if a.part.amount.negative() {
            (a, b)
        } else {
            (b, a)
        };
        self.add_channel(expense, vec![(origin, returned)]);
    }

    pub(super) fn add_channel(&mut self, expense: Side, refunds: Vec<(Origin, Side)>) {
        let id = expense.part.parent;
        if expense.part.record_type == "consumption" && expense.part.amount.negative() {
            self.channels.insert(
                id,
                Channel {
                    expense,
                    returns: BTreeMap::new(),
                },
            );
            self.extend(id, refunds);
        }
    }

    pub(super) fn extend(&mut self, id: i64, refunds: Vec<(Origin, Side)>) {
        let Some(channel) = self.channels.get_mut(&id) else {
            return;
        };
        let expense = &channel.expense;
        let returns = &mut channel.returns;
        for (origin, row) in refunds {
            if expense.source != row.source
                || row.part.record_type != "refund"
                || row.part.amount.negative()
                || expense.part.amount.magnitude() < row.part.amount
                || expense.part.account != row.part.account
                || expense.part.currency != row.part.currency
                || expense.order.scope != row.order.scope
                || expense.order.owner != row.order.owner
            {
                self.channels.remove(&id);
                return;
            }
            let Some(date) = day(&row) else {
                self.channels.remove(&id);
                return;
            };
            if returns.insert(date, (origin, row)).is_some() {
                self.channels.remove(&id);
                return;
            }
        }
    }

    // 单笔全额抵扣与同笔支付可以同时成立。部分和多笔退款仍按完整渠道核对。
    pub(super) fn single_refunds(&self) -> impl Iterator<Item = (i64, SingleRefund<'_>)> {
        self.channels.iter().filter_map(|(&id, channel)| {
            let (origin, returned) = channel.returns.values().next()?;
            let expense = &channel.expense;
            (channel.returns.len() == 1 && expense.part.amount.magnitude() == returned.part.amount)
                .then_some((
                    id,
                    SingleRefund {
                        expense,
                        origin: *origin,
                        returned,
                    },
                ))
        })
    }

    pub(super) fn requires_own_source(&self, side: &Side) -> bool {
        side.pending_payment
            || (side.mirror.is_none()
                && day(side).is_some_and(|key| {
                    self.occurrences
                        .contains_key(&(key, !orders::supports_original_order(side)))
                }))
    }

    pub(super) fn retain_expenses(&mut self, keep: impl Fn(&i64) -> bool) {
        self.channels.retain(|id, _| keep(id));
    }

    pub(super) fn match_channels(self) -> FtResult<Vec<Joint>> {
        let mut groups = BTreeMap::<Day, Vec<&Channel>>::new();
        for channel in self.channels.values() {
            if let Some(key) = day(&channel.expense) {
                groups.entry(key).or_default().push(channel);
            }
        }
        let mut result = Vec::new();
        for rows in groups.values() {
            let [a, b] = rows.as_slice() else { continue };
            let (platform, bank) = if orders::supports_original_order(&a.expense) {
                (a, b)
            } else {
                (b, a)
            };
            if platform.expense.pending_payment
                || bank.expense.pending_payment
                || !orders::supports_original_order(&platform.expense)
                || orders::supports_original_order(&bank.expense)
                || !self.unique(&platform.expense)
                || !self.unique(&bank.expense)
                || platform.returns.len() != bank.returns.len()
            {
                continue;
            }
            let Some(payment) = mirror(&platform.expense, &bank.expense, false) else {
                continue;
            };
            if let Some(joint) = self.match_refunds(platform, bank, payment) {
                if valid_group(platform, bank)? {
                    result.push(joint);
                }
            }
        }
        result.extend(self.later);
        Ok(result)
    }

    fn match_refunds(
        &self,
        platform: &Channel,
        bank: &Channel,
        payment: Proposal,
    ) -> Option<Joint> {
        let mut pending = Vec::new();
        let mut previous = Vec::new();
        let mut refunds = Vec::new();
        for (key, (left, a)) in &platform.returns {
            let (right, b) = bank.returns.get(key)?;
            if !self.unique(a) || !self.unique(b) {
                return None;
            }
            let paired_refund = platform.returns.len() == 1
                && a.part.amount == platform.expense.part.amount.magnitude()
                && platform.expense.counterparty.trim() == a.counterparty.trim()
                && bank.expense.counterparty.trim() == b.counterparty.trim()
                && mirrors::prefixed_merchant(&platform.expense, &bank.expense);
            let pair = mirror(a, b, paired_refund)?;
            let mut requires = Vec::new();
            let mut saved_relation = None;
            for origin in [*left, *right] {
                match origin {
                    Origin::Planned(position) => requires.push(position),
                    Origin::Pending(id) => pending.push(id),
                    Origin::Saved(id) => saved_relation = Some(id),
                }
            }
            if requires.is_empty() {
                previous.push(pair);
                continue;
            }
            refunds.push(RefundMirror {
                requires,
                saved_relation,
                pair,
            });
        }
        (!refunds.is_empty()).then_some(Joint {
            pending,
            payment: Some(payment),
            refunds,
            previous,
        })
    }
}

fn mirror(platform: &Side, bank: &Side, paired_refund: bool) -> Option<Proposal> {
    let proof = mirrors::payment_proof(platform, bank, paired_refund)?;
    let edge = graph::propose(Kind::PaymentMirror, &platform.part, &bank.part).ok()?;
    let mut pair = Proposal::new("payment_mirror", platform, bank, edge.roles);
    pair.proof = Some(proof);
    Some(pair)
}

// 使用局部正编号，避免写入前的临时编号影响投影校验。
fn valid_group(platform: &Channel, bank: &Channel) -> FtResult<bool> {
    let mut facts = Vec::new();
    let mut parts = Vec::new();
    let mut net = platform.expense.part.amount.clone();
    let pairs = std::iter::once((&platform.expense, &bank.expense)).chain(
        platform
            .returns
            .iter()
            .map(|(key, (_, refund))| (refund, &bank.returns[key].1)),
    );
    for (i, (a, b)) in pairs.enumerate() {
        if i > 0 {
            net += &a.part.amount;
        }
        for side in [a, b] {
            let id = parts.len() as i64 + 1;
            facts.push(Endpoint::from(side).fact(id)?);
            parts.push(Part {
                id,
                parent: id,
                account: side.part.account,
                currency: side.part.currency.clone(),
                amount: side.part.amount.clone(),
                record_type: side.part.record_type.clone(),
                subtype: side.part.subtype.clone(),
            });
        }
    }
    let mut edges = Vec::new();
    let mut add = |kind, left: usize, right: usize| -> FtResult<()> {
        let mut edge = graph::propose(kind, &parts[left], &parts[right])?;
        edge.id = edges.len() as i128 + 1;
        edges.push(edge);
        Ok(())
    };
    add(Kind::PaymentMirror, 0, 1)?;
    for i in (2..parts.len()).step_by(2) {
        add(Kind::RefundOffset, 0, i)?;
        add(Kind::RefundOffset, 1, i + 1)?;
        add(Kind::PaymentMirror, i, i + 1)?;
    }
    let groups = graph::derive(&facts, &parts, &edges, &[])?;
    Ok(matches!(&groups[..], [group] if group.amount.as_ref() == Some(&net)))
}
