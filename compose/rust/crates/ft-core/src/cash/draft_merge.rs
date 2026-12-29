//! 身份草稿合并时先比较原有财务事实。只返回由双方完整事实唯一确定的支付项对应。
use super::Amount;
use crate::{FtError, FtResult, LedgerTime};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone, Debug, Default, Eq, PartialEq, Ord, PartialOrd)]
pub struct Funds {
    pub account: Option<i64>,
    pub amount: Option<Amount>,
    pub currency: Option<String>,
}

pub struct Record {
    pub funds: Funds,
    pub occurred: Option<LedgerTime>,
    pub aggregate: bool,
    pub components: BTreeMap<i64, Funds>,
}

fn compatible<T: PartialEq>(a: &Option<T>, b: &Option<T>) -> bool {
    a.is_none() || b.is_none() || a == b
}

const ACCOUNT: u8 = 1;
const AMOUNT: u8 = 2;
const CURRENCY: u8 = 4;

impl Funds {
    fn known(&self) -> u8 {
        (u8::from(self.account.is_some()) * ACCOUNT)
            | (u8::from(self.amount.is_some()) * AMOUNT)
            | (u8::from(self.currency.is_some()) * CURRENCY)
    }

    fn key(&self, fields: u8) -> (Option<i64>, Option<&Amount>, Option<&str>) {
        (
            self.account.filter(|_| fields & ACCOUNT != 0),
            self.amount.as_ref().filter(|_| fields & AMOUNT != 0),
            self.currency.as_deref().filter(|_| fields & CURRENCY != 0),
        )
    }

    fn valid(&self) -> bool {
        self.account.is_none_or(|id| id > 0)
            && self.currency.as_ref().is_none_or(|code| {
                code.len() == 3 && code.bytes().all(|letter| letter.is_ascii_uppercase())
            })
    }

    fn complete(&self) -> bool {
        self.account.is_some() && self.amount.is_some() && self.currency.is_some()
    }

    fn compatible(&self, other: &Self) -> bool {
        compatible(&self.account, &other.account)
            && compatible(&self.amount, &other.amount)
            && compatible(&self.currency, &other.currency)
    }
}

pub fn match_components(source: &Record, target: &Record) -> FtResult<BTreeMap<i64, i64>> {
    let conflict = || FtError::new(422, "fixed_field_conflict");
    for record in [source, target] {
        if !record.funds.valid()
            || record
                .components
                .iter()
                .any(|(&id, part)| id <= 0 || !part.valid())
        {
            return Err(conflict());
        }
    }
    if !source.funds.compatible(&target.funds)
        || !compatible(&source.occurred, &target.occurred)
        || (source.aggregate != target.aggregate && source.components.values().any(Funds::complete))
    {
        return Err(conflict());
    }
    if target.components.is_empty() {
        return Ok(BTreeMap::new());
    }
    // 账户、金额、币种共有八种完整程度。每组只按双方都有的字段查找。
    let mut groups = BTreeMap::<_, Vec<_>>::new();
    for (&id, part) in &source.components {
        if source.components.len() == 1
            && part.account.is_none()
            && part.currency == source.funds.currency
            && part.amount == source.funds.amount
        {
            continue;
        }
        groups.entry(part.known()).or_default().push((id, part));
    }
    let mut proven = BTreeMap::<i64, Option<i64>>::new();
    for (known, parts) in groups {
        let mut keys = BTreeSet::new();
        let mut index = BTreeMap::new();
        for (&id, target_part) in &target.components {
            let common = known & target_part.known();
            keys.insert(common);
            index
                .entry(target_part.key(common))
                .and_modify(|slot| *slot = None)
                .or_insert(target_part.complete().then_some(id));
        }
        for (id, part) in parts {
            let mut candidates = keys
                .iter()
                .filter_map(|&fields| index.get(&part.key(fields)));
            let Some(candidate) = candidates.next() else {
                return Err(conflict());
            };
            if let Some(&target_id) = candidate
                .as_ref()
                .filter(|_| part.complete() && candidates.next().is_none())
            {
                proven
                    .entry(target_id)
                    .and_modify(|slot| *slot = None)
                    .or_insert(Some(id));
            }
        }
    }
    // 两个来源指向同一目标时，两者都不能转移支付项引用。
    Ok(proven
        .into_iter()
        .filter_map(|(to, from)| from.map(|id| (id, to)))
        .collect())
}
