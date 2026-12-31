use super::*;
use ft_core::cash::{graph, Amount};

pub(in super::super) struct Funds {
    pub amount: Text,
    pub currency: Text,
    pub account: Option<i64>,
    pub occurred: Text,
    pub kind: Text,
    pub subtype: Text,
    pub granularity: String,
}
pub(in super::super) type Problem = (&'static str, &'static str);

impl Funds {
    pub(super) async fn validate_repayment(
        &self,
        tx: &mut WorkspaceTx,
        w: &str,
        tid: i64,
        parts: &[Part],
    ) -> FtResult<()> {
        if self.kind.as_deref() != Some("repayment") || parts.len() < 2 {
            return Ok(());
        }
        let Some(total) = self.amount.as_deref().map(Amount::from_fact).transpose()? else {
            return Ok(());
        };
        if total.is_zero() {
            return Ok(());
        }
        // 只在可能违反信用还款方向的情况下读取账单。其他还款可以是入账一侧。
        let mut invalid = !total.negative();
        for amount in parts.iter().filter_map(|p| p.amount.as_deref()) {
            invalid |= Amount::from_fact(amount)?.is_zero();
        }
        if invalid {
            let original = rows!(
                tx,
                w,
                (Text,),
                "SELECT CAST(source_payload AS TEXT) FROM cash_transactions
                 WHERE workspace_id=$1 AND id=$2 AND source_type='alipay'",
                tid
            );
            if let Some((Some(raw),)) = original.first() {
                if decoded::<Option<Object>>(raw)?
                    .as_ref()
                    .is_some_and(ft_import::effects::neutral_credit_repayment)
                {
                    return Err(parts::invalid_part());
                }
            }
        }
        Ok(())
    }

    pub(super) fn apply(&mut self, patch: &Map<String, Value>) -> FtResult<()> {
        for (field, value) in patch {
            let text = || match value {
                Value::Null => Ok(None),
                Value::String(s) => Ok(Some(s.as_str())),
                _ => Err(invalid_field()),
            };
            match field.as_str() {
                "account_id" => {
                    self.account = text()?.map(id).transpose().map_err(|_| invalid_field())?
                }
                "amount" => {
                    self.amount = text()?
                        .map(parts::parse_amount)
                        .transpose()?
                        .map(|v| v.to_string())
                }
                "currency" => self.currency = text()?.map(str::to_owned),
                "occurred_at" => {
                    self.occurred = text()?
                        .map(manual::time)
                        .transpose()?
                        .map(|t| format!("{}+00:00", t.sqlite_text()))
                }
                "record_type" => self.kind = text()?.map(str::to_owned),
                "record_subtype" => self.subtype = text()?.map(str::to_owned),
                "cash_granularity" => {
                    self.granularity = text()?.ok_or_else(invalid_field)?.to_owned()
                }
                _ => (),
            }
        }
        if !matches!(self.granularity.as_str(), "atomic" | "aggregate")
            || (self.granularity == "aggregate" && self.account.is_some())
            || self
                .currency
                .as_ref()
                .is_some_and(|v| v.len() != 3 || !v.bytes().all(|b| b.is_ascii_uppercase()))
            || !graph::valid_record_type(self.kind.as_deref(), self.subtype.as_deref())
        {
            return Err(invalid_field());
        }
        Ok(())
    }

    pub(super) fn missing(&self, items: &[Part]) -> Vec<Problem> {
        let mut problems = Vec::new();
        if (self.granularity == "atomic" && self.account.is_none())
            || items.is_empty()
            || items.iter().any(|p| p.account_id.is_none())
        {
            problems.push(("account_missing", "account_id"));
        }
        if self.granularity == "aggregate" && items.iter().any(|p| p.amount.is_none()) {
            problems.push(("allocation_amount_missing", "components"));
        }
        let missing = [
            (self.amount.is_none(), "amount"),
            (self.currency.is_none(), "currency"),
            (self.occurred.is_none(), "occurred_at"),
            (self.kind.is_none(), "record_type"),
            (
                self.kind.is_some() && self.subtype.is_none(),
                "record_subtype",
            ),
            (
                items.iter().any(|p| {
                    self.currency.is_some() && p.currency.is_none()
                        || self.granularity == "atomic"
                            && self.amount.is_some()
                            && p.amount.is_none()
                }),
                "components",
            ),
        ];
        for (empty, field) in missing {
            if empty {
                problems.push(("incomplete_record", field));
            }
        }
        problems
    }

    pub(super) fn corrected(&self, code: &str, patch: &Map<String, Value>, items: &[Part]) -> bool {
        match code {
            "amount_unreadable" => self.amount.is_some(),
            "time_unreadable" => self.occurred.is_some(),
            "currency_unrecognized" => self.currency.is_some(),
            "direction_unrecognized" => patch
                .keys()
                .any(|k| matches!(k.as_str(), "amount" | "record_type" | "record_subtype")),
            "funding_unrecognized" => {
                !items.is_empty() && items.iter().all(|p| p.account_id.is_some())
            }
            "allocation_amount_invalid" => patch.contains_key("components"),
            "allocation_missing"
            | "allocation_amount_missing"
            | "allocation_amount_mismatch"
            | "posting_incomplete"
            | "incomplete_record"
            | "component_total_mismatch"
            | "component_account_mismatch"
            | "component_currency_mismatch"
            | "component_direction_mismatch"
            | "account_currency_missing"
            | "account_missing"
            | "account_unavailable"
            | "account_changed"
            | "duplicate_component_ordinal" => true,
            _ => false,
        }
    }
}

pub(super) fn components(
    saved: &[parts::Stored],
    patch: &Map<String, Value>,
    account: Option<i64>,
    granularity: &str,
    amount: Option<&str>,
    currency: Option<&str>,
) -> FtResult<Vec<Part>> {
    let invalid = parts::invalid_part;
    let mut items = if let Some(raw) = patch.get("components") {
        let input = raw.as_array().ok_or_else(invalid)?;
        if input
            .iter()
            .any(|item| !item.is_object() || item.get("component_id").is_some_and(|v| v == ""))
        {
            return Err(invalid());
        }
        let mut values: Vec<Part> = serde_json::from_value(raw.clone()).map_err(|_| invalid())?;
        let mut ids: BTreeSet<_> = saved.iter().map(|s| s.0.to_string()).collect();
        for v in &mut values {
            if (!v.component_id.is_empty() && !ids.remove(&v.component_id))
                || !(0..=i32::MAX as i64).contains(&v.ordinal)
            {
                return Err(invalid());
            }
            if let Some(raw) = &v.amount {
                v.amount = Some(parts::parse_amount(raw)?.to_string());
            }
        }
        values.sort_by_key(|p| p.ordinal);
        if values.windows(2).any(|w| w[0].ordinal == w[1].ordinal) {
            return Err(invalid());
        }
        values
    } else {
        saved
            .iter()
            .map(|(component, ordinal, owner, value, code)| Part {
                component_id: component.to_string(),
                ordinal: *ordinal,
                account_id: owner.map(|a| a.to_string()),
                amount: value.clone(),
                currency: code.clone(),
            })
            .collect()
    };
    if granularity == "atomic" {
        if items.len() > 1 {
            return Err(invalid());
        }
        if !patch.contains_key("components")
            && ["amount", "currency", "account_id"]
                .iter()
                .any(|f| patch.contains_key(*f))
        {
            if let Some(part) = items.first_mut() {
                if patch.contains_key("amount") {
                    part.amount = amount.map(str::to_owned);
                }
                if patch.contains_key("currency") {
                    part.currency = currency.map(str::to_owned);
                }
                if patch.contains_key("account_id") {
                    part.account_id = account.map(|a| a.to_string());
                }
            } else {
                items.push(Part {
                    component_id: String::new(),
                    ordinal: 0,
                    account_id: account.map(|a| a.to_string()),
                    amount: amount.map(str::to_owned),
                    currency: currency.map(str::to_owned),
                });
            }
        }
        if let Some((owner, Some(part))) = account.zip(items.first().map(|v| v.account_id.as_ref()))
        {
            if owner.to_string() != *part {
                return Err(invalid());
            }
        }
    }
    let parent = amount.map(Amount::from_fact).transpose()?;
    let mut total = Amount::default();
    let mut complete = !items.is_empty();
    for part in &items {
        if part.currency.as_deref().is_some_and(|code| {
            code.len() != 3
                || !code.bytes().all(|b| b.is_ascii_uppercase())
                || currency.is_some_and(|c| c != code)
        }) {
            return Err(invalid());
        }
        if let Some(value) = part.amount.as_deref() {
            let v = Amount::from_fact(value)?;
            if !v.is_zero()
                && parent
                    .as_ref()
                    .is_some_and(|p| p.is_zero() || p.negative() != v.negative())
            {
                return Err(invalid());
            }
            total += &v;
        } else {
            complete = false;
        }
    }
    if parent.is_some_and(|p| total.magnitude() > p.magnitude() || (complete && p != total)) {
        return Err(invalid());
    }
    Ok(items)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn draft_lists_each_missing_field_once_and_waits_for_the_main_type() {
        let funds = Funds {
            amount: None,
            currency: None,
            account: None,
            occurred: None,
            kind: None,
            subtype: None,
            granularity: "atomic".into(),
        };
        assert_eq!(
            funds.missing(&[]),
            vec![
                ("account_missing", "account_id"),
                ("incomplete_record", "amount"),
                ("incomplete_record", "currency"),
                ("incomplete_record", "occurred_at"),
                ("incomplete_record", "record_type"),
            ]
        );
    }
}
