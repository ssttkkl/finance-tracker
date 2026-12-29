//! 银行与支付平台记录同一笔消费。先检查同日候选是否唯一，再比较商户和交易编号。
use super::{graph, Fixed, Index, Key, Kind, Proof, Proposal, Side};
use ft_core::FtResult;
use ft_import::identity::valid_provider_id;
use std::collections::BTreeMap;

pub(super) fn proof(platform: &Side, bank: &Side) -> Option<Proof> {
    if platform.order.conflicting
        || bank.order.conflicting
        || !ft_import::funding::matches_payment_card(
            platform.order.method.as_deref()?,
            &bank.source,
            bank.order.owner.as_deref()?,
        )
    {
        return None;
    }
    let mut matched = false;
    for (left, right) in [
        (&platform.order.transaction, &bank.order.transaction),
        (&platform.order.merchant, &bank.order.merchant),
    ] {
        if let (Some(a), Some(b)) = (left, right) {
            if a != b {
                return None;
            }
            matched = true;
        }
    }
    if matched {
        return Some(Proof::PaymentReference);
    }
    let merchant = valid_provider_id(&platform.counterparty)?;
    merchant
        .eq_ignore_ascii_case(bank.counterparty.trim())
        .then_some(Proof::Merchant)
}

#[derive(Default)]
struct Day<'a> {
    platforms: Vec<&'a Side>,
    banks: Vec<&'a Side>,
}

type Position = (i64, i64);

pub(super) fn suggest(
    index: &mut Index,
    anchors: &BTreeMap<i64, (Key, i64)>,
    orders: &BTreeMap<i64, Position>,
    peers: &super::events::Peers,
    refunds: &super::joint::Refunds,
) -> FtResult<Vec<Proposal>> {
    let mut result = Vec::new();
    for (key, bucket) in index {
        if !key.negative || key.reversal {
            continue;
        }
        let mut days = BTreeMap::<_, Day>::new();
        for side in bucket
            .values()
            .filter(|s| s.part.record_type == "consumption" && !peers.contains_key(&s.part.parent))
        {
            let day = days.entry(side.occurred.local_date()).or_default();
            match side.source.as_str() {
                "alipay" | "wechat" => day.platforms.push(side),
                "ccb_debit" | "icbc_credit" | "icbc_debit" | "icbc_asia" => day.banks.push(side),
                _ => {}
            }
        }
        let touched = |side: &Side| anchors.contains_key(&side.part.parent);
        let mut occupied = Vec::new();
        for Day {
            mut platforms,
            mut banks,
        } in days.into_values()
        {
            if platforms.is_empty() || banks.is_empty() {
                continue;
            }
            for rows in [&mut platforms, &mut banks] {
                rows.retain(|row| !orders.contains_key(&row.part.parent));
                // 只用稳定来源标识排列建议，不能用它确定自动合并。
                rows.sort_unstable_by_key(|row| (!touched(row), row.order_key()));
            }
            align_suggestions(&mut platforms, &mut banks, touched);
            for (&platform, &bank) in platforms.iter().zip(&banks) {
                if !touched(platform) && !touched(bank) {
                    continue;
                }
                let Ok(edge) = graph::propose(Kind::PaymentMirror, &platform.part, &bank.part)
                else {
                    continue;
                };
                let mut pair = Proposal::new("payment_mirror", platform, bank, edge.roles);
                match (platforms.as_slice(), banks.as_slice()) {
                    ([_], [_]) if refunds.unique(platform) && refunds.unique(bank) => {
                        pair.proof = proof(platform, bank);
                    }
                    ([_], [_, rest @ ..]) => pair.alternatives = alternatives(platform, rest),
                    ([_, rest @ ..], [_]) => {
                        pair.fixed = Fixed::Secondary;
                        pair.alternatives = alternatives(bank, rest);
                    }
                    _ => {}
                }
                if pair.verified() {
                    pair.projection()?;
                }
                for row in [platform, bank] {
                    occupied.push((row.occurred.micros(), row.part.parent));
                }
                result.push(pair);
            }
        }
        for position in occupied {
            bucket.remove(&position);
        }
    }
    Ok(result)
}

// 只调整建议的排列，保留全部候选参与唯一性检查。按证据建索引，避免同日等额消费两两比较。
fn align_suggestions<'a>(
    platforms: &mut [&'a Side],
    banks: &mut [&'a Side],
    touched: impl Fn(&Side) -> bool,
) {
    if platforms.is_empty() || banks.is_empty() || (platforms.len() == 1 && banks.len() == 1) {
        return;
    }
    let mut rank = BTreeMap::new();
    for key in [
        |s: &Side| s.order.transaction.clone(),
        |s: &Side| s.order.merchant.clone(),
        |s: &Side| valid_provider_id(&s.counterparty).map(str::to_ascii_lowercase),
    ] {
        let left = unique_by(platforms, key);
        let right = unique_by(banks, key);
        for (value, platform) in left {
            let (Some(platform), Some(&Some(bank))) = (platform, right.get(&value)) else {
                continue;
            };
            if rank.contains_key(&platform.part.parent)
                || rank.contains_key(&bank.part.parent)
                || (!touched(platform) && !touched(bank))
                || proof(platform, bank).is_none()
            {
                continue;
            }
            let position = rank.len();
            rank.insert(platform.part.parent, position);
            rank.insert(bank.part.parent, position);
        }
    }
    for rows in [platforms, banks] {
        rows.sort_by_cached_key(|s| rank.get(&s.part.parent).copied().unwrap_or(usize::MAX));
    }
}

fn unique_by<'a>(
    rows: &[&'a Side],
    key: fn(&Side) -> Option<String>,
) -> BTreeMap<String, Option<&'a Side>> {
    let mut index = BTreeMap::new();
    for &row in rows {
        if let Some(value) = key(row) {
            index
                .entry(value)
                .and_modify(|slot| *slot = None)
                .or_insert(Some(row));
        }
    }
    index
}

fn alternatives(fixed: &Side, others: &[&Side]) -> Vec<super::Endpoint> {
    others
        .iter()
        .copied()
        .filter(|other| graph::propose(Kind::PaymentMirror, &fixed.part, &other.part).is_ok())
        .map(Into::into)
        .collect()
}
