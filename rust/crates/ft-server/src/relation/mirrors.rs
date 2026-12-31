//! 银行与支付平台记录同一笔消费。先检查同日候选是否唯一，再比较商户和交易编号。
use super::{graph, Fixed, Index, Key, Kind, Proof, Proposal, Side};
use ft_core::FtResult;
use ft_import::identity::valid_provider_id;
use std::collections::BTreeMap;

pub(super) fn proof(platform: &Side, bank: &Side) -> Option<Proof> {
    if platform.order.conflicting
        || bank.order.conflicting
        || matches!((&platform.order.merchant_alias, &bank.order.merchant),
            (Some(alias), Some(id)) if alias != id)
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
    let name = bank.counterparty.trim();
    if merchant.eq_ignore_ascii_case(name) {
        return Some(Proof::Merchant);
    }
    // 限工行信用卡消费。渠道前缀只剥一次，不清洗商户名或分店信息。
    if bank.source != "icbc_credit"
        || platform.part.record_type != "consumption"
        || bank.part.record_type != "consumption"
        || !platform.order.timed
        || !bank.order.timed
        || platform.occurred.micros().abs_diff(bank.occurred.micros()) > 5_000_000
    {
        return None;
    }
    let prefix = match platform.source.as_str() {
        "wechat" => "财付通-",
        "alipay" => "支付宝-",
        _ => return None,
    };
    (name.strip_prefix(prefix) == Some(merchant)).then_some(Proof::Merchant)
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

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn side(source: &str, party: &str, time: &str, metadata: serde_json::Value) -> Side {
        crate::relation::decode(
            (
                1,
                1,
                "consumption".into(),
                "not_applicable".into(),
                "-28".into(),
                party.into(),
                format!("2026-01-01T{time}"),
                1,
                1,
                "CNY".into(),
                "-28".into(),
                Some(source.into()),
                Some(metadata.to_string()),
                String::new(),
                "[]".into(),
                "t".into(),
            ),
            None,
        )
        .unwrap()
        .unwrap()
    }

    #[test]
    fn credit_merchant_prefix_requires_the_corresponding_platform_and_seconds() {
        let bank = |party: &str, time: &str| {
            side(
                "icbc_credit",
                party,
                time,
                json!({"_source_account_identifier":"6222020012345678", "payment_time_to_second":true}),
            )
        };
        let platform = |source| {
            side(
                source,
                "茶馆",
                "12:00:00",
                json!({"payment_method":"工商银行信用卡(5678)", "payment_time_to_second":true}),
            )
        };
        for (source, prefix, other) in [
            ("alipay", "支付宝-", "财付通-"),
            ("wechat", "财付通-", "支付宝-"),
        ] {
            let name = format!("{prefix}茶馆");
            let p = platform(source);
            assert!(matches!(
                proof(&p, &bank(&name, "12:00:05")),
                Some(Proof::Merchant)
            ));
            assert!(proof(&p, &bank(&name, "11:59:55")).is_some());
            assert!(proof(&p, &bank(&name, "12:00:05.000001")).is_none());
            for wrong in [
                format!("{other}茶馆"),
                format!("{prefix}{name}"),
                format!("{name}分店"),
            ] {
                assert!(proof(&p, &bank(&wrong, "12:00:00")).is_none());
            }
            let mut b = bank(&name, "12:00:00");
            let imprecise = side(
                source,
                "茶馆",
                "12:00:00",
                json!({"payment_method":"工商银行(5678)"}),
            );
            assert!(proof(&imprecise, &b).is_none());
            b.source = "icbc_debit".into();
            let debit = side(
                source,
                "茶馆",
                "12:00:00",
                json!({"payment_method":"工商银行(5678)", "payment_time_to_second":true}),
            );
            assert!(proof(&debit, &b).is_none());
            b.source = "icbc_credit".into();
            b.part.record_type = "refund".into();
            let mut refund = platform(source);
            refund.part.record_type = "refund".into();
            assert!(proof(&refund, &b).is_none());
        }
    }

    #[test]
    fn a_merchant_alias_only_vetoes_a_conflict() {
        let p = side(
            "wechat",
            "茶馆",
            "01:00:00",
            json!({"payment_method":"建设银行(5678)", "payment_merchant_alias":"one"}),
        );
        let bank = |party, number| {
            side(
                "ccb_debit",
                party,
                "00:00:00",
                json!({"_source_account_identifier":"6222020012345678", "merchant_order_id":number}),
            )
        };
        assert!(proof(&p, &bank("茶馆", "two")).is_none());
        assert!(proof(&p, &bank("茶楼", "one")).is_none());
        assert!(matches!(
            proof(&p, &bank("茶馆", "one")),
            Some(Proof::Merchant)
        ));
    }
}
