use crate::{
    cash::{exact_ids, terminal},
    maintenance::Output,
    print_value,
};
use ft_contracts::cash_ledger::{CashAccountDetails, CashAccountDirectory};
use serde_json::{json, Value};

pub(super) async fn create(
    client: &reqwest::Client,
    base: &str,
    state: &crate::State,
    name: String,
    account_type: String,
    currencies: Vec<String>,
) -> Result<Value, String> {
    if currencies.len() > 100 {
        return Err("invalid_parameter --currency 每个账户最多支持 100 个币种".into());
    }
    let token = crate::require_token(state)?;
    let request = client.post(format!("{base}/api/v1/accounts"));
    if ft_contracts::investment::ACCOUNT_TYPES.contains(&account_type.as_str()) {
        let body = ft_contracts::investment::CreateInvestmentAccount { name, account_type, currencies };
        return crate::send(request.json(&body), Some(&token)).await;
    }
    let body = ft_contracts::cash_ledger::CreateCashAccount {
        name,
        r#type: account_type,
        currencies,
    };
    let request = request.header("Idempotency-Key", crate::new_idempotency_key()).json(&body);
    created(&body, crate::send(request, Some(&token)).await?)
}

fn created(
    input: &ft_contracts::cash_ledger::CreateCashAccount,
    value: Value,
) -> Result<Value, String> {
    #[derive(serde::Deserialize)]
    struct Receipt {
        committed: bool,
        receipt_id: String,
        #[serde(flatten)]
        account: ft_contracts::cash_ledger::CashAccountView,
    }

    if !value["capabilities"].is_object() || value.get("error").is_some() {
        return Err("protocol_error".into());
    }
    let receipt: Receipt = serde_json::from_value(value).map_err(|_| "protocol_error")?;
    let account = receipt.account;
    let id: i64 = account.account_id.parse().map_err(|_| "protocol_error")?;
    if !receipt.committed
        || uuid::Uuid::parse_str(&receipt.receipt_id).is_err()
        || id <= 0
        || account.name != input.name.trim()
        || account.r#type != input.r#type
        || account.currencies != input.currencies
        || account.deleted
        || !account.active
        || account.account_revision != 1
    {
        return Err("protocol_error".into());
    }
    Ok(json!({"id":id,"name":account.name,"type":account.r#type,"active":account.active}))
}

impl Output<'_> {
    pub(crate) async fn read_directory<T: serde::de::DeserializeOwned>(
        &self,
        workspace: Option<String>,
        url: String,
        items: &str,
    ) -> Result<T, String> {
        let value: Value = self.request(workspace, self.client.get(url), false).await?;
        if !value[items]
            .as_array()
            .is_some_and(|rows| rows.iter().all(Value::is_object))
            || (items == "balances" && !value["account"]["capabilities"].is_object())
        {
            return self.fail(json!({"code":"protocol_error"}));
        }
        match serde_json::from_value(value) {
            Ok(result) => Ok(result),
            Err(_) => self.fail(json!({"code":"protocol_error"})),
        }
    }

    pub async fn account_list(&self, workspace: Option<String>) -> Result<(), String> {
        let directory: CashAccountDirectory = self
            .read_directory(
                workspace,
                format!("{}/api/v1/accounts?view=cash", self.base),
                "items",
            )
            .await?;
        let mut ids = std::collections::HashSet::new();
        if directory
            .items
            .iter()
            .any(|a| a.id <= 0 || !ids.insert(a.id) || a.name.trim().is_empty())
        {
            return self.fail(json!({"code":"protocol_error"}));
        }
        if self.machine {
            let mut data = json!({"accounts":directory.items});
            exact_ids(&mut data);
            print_value(&data)
        } else {
            for a in directory.items {
                println!(
                    "{}  {}  {}",
                    a.id,
                    terminal(&a.name),
                    terminal(&a.currencies.unwrap_or_default().join(","))
                );
            }
            Ok(())
        }
    }

    pub async fn account_details(&self, workspace: Option<String>, id: i64) -> Result<(), String> {
        let details: CashAccountDetails = self
            .read_directory(
                workspace,
                format!("{}/api/v1/accounts/by-id/{id}?view=cash-details", self.base),
                "balances",
            )
            .await?;
        let a = &details.account;
        if a.account_id != id.to_string()
            || a.account_revision <= 0
            || a.deleted
            || details
                .balances
                .windows(2)
                .any(|rows| rows[0].currency >= rows[1].currency)
            || details.balances.iter().any(|b| {
                b.name != a.name
                    || b.r#type != a.r#type
                    || b.active != a.active
                    || b.currency.is_empty()
                    || b.balance.trim().is_empty()
            })
        {
            return self.fail(json!({"code":"protocol_error"}));
        }
        if self.machine {
            let mut data = json!(details);
            exact_ids(&mut data);
            data["account"]["receipt_id"] = Value::Null;
            data["account"]["committed"] = Value::Null;
            print_value(&data)
        } else {
            println!(
                "{id}  {}  {}",
                terminal(&a.name),
                terminal(&a.currencies.join(","))
            );
            for b in details.balances {
                println!("{}  {}", terminal(&b.currency), terminal(&b.balance));
            }
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn create_matches_the_requested_account() {
        let input = ft_contracts::cash_ledger::CreateCashAccount {
            name: " 零钱 ".into(),
            r#type: "cash".into(),
            currencies: vec!["CNY".into()],
        };
        let saved = json!({
            "account_id":"42", "name":"零钱", "type":"cash", "active":true,
            "currencies":["CNY"], "account_revision":1, "deleted":false,
            "capabilities":{"can_delete":false, "can_update":true},
            "committed":true, "receipt_id":uuid::Uuid::new_v4().to_string()
        });
        assert_eq!(created(&input, saved.clone()).unwrap()["id"], 42);
        for (field, wrong) in [
            ("name", json!("工资卡")),
            ("type", json!("loan")),
            ("currencies", json!(["USD"])),
            ("account_revision", json!(2)),
            ("receipt_id", json!(" ")),
            ("committed", json!(false)),
            ("deleted", json!(true)),
            ("active", json!(false)),
        ] {
            let mut response = saved.clone();
            response[field] = wrong;
            assert!(created(&input, response).is_err(), "{field}");
        }
    }
}
