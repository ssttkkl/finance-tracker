use crate::{
    cash::{exact_ids, terminal},
    maintenance::Output,
    print_value,
};
use ft_contracts::cash_ledger::{CashAccountDetails, CashAccountDirectory};
use serde_json::{json, Value};

#[derive(serde::Deserialize, serde::Serialize)]
pub(crate) struct SavedAccount {
    receipt_id: String,
    committed: bool,
    #[serde(flatten)]
    pub account: ft_contracts::cash_ledger::CashAccountView,
}

impl SavedAccount {
    pub fn decode(value: Value) -> Option<Self> {
        if !value["capabilities"].is_object()
            || value.get("error").is_some()
            || value.get("commit_state").is_some()
        {
            return None;
        }
        let saved: Self = serde_json::from_value(value).ok()?;
        let a = &saved.account;
        let id = a.account_id.parse::<i64>().ok()?;
        (saved.committed
            && uuid::Uuid::parse_str(&saved.receipt_id).is_ok()
            && id > 0
            && id.to_string() == a.account_id
            && !a.deleted
            && a.account_revision > 0)
            .then_some(saved)
    }

    pub fn recovered(mut value: Value, kind: &str) -> Option<Self> {
        if value["operation_kind"] != kind || value["committed"] != true {
            return None;
        }
        let saved = Self::decode(value.get_mut("account")?.take())?;
        (value["receipt_id"] == saved.receipt_id
            && value["account_id"] == saved.account.account_id
            && value["account_revision"] == saved.account.account_revision)
            .then_some(saved)
    }
}

impl Output<'_> {
    pub(crate) async fn submit_account<T>(
        &self,
        key: &str,
        request: reqwest::RequestBuilder,
        submitted: impl Fn(Value) -> Option<T>,
        recovered: impl Fn(Value) -> Option<T>,
    ) -> Result<T, String> {
        match self.submit_once(key, request, submitted, recovered).await {
            Ok(Some(saved)) => Ok(saved),
            Ok(None) => self.unknown_write(key),
            Err(error) => self.fail(json!({"code":error["code"]})),
        }
    }

    pub async fn create_account(
        &self,
        name: String,
        account_type: String,
        currencies: Vec<String>,
    ) -> Result<(), String> {
        if currencies.len() > 100 {
            return crate::print_result(
                Err("invalid_parameter --currency 每个账户最多支持 100 个币种".into()),
                self.machine,
            );
        }
        let request = self.client.post(format!("{}/api/v1/accounts", self.base));
        if ft_contracts::investment::ACCOUNT_TYPES.contains(&account_type.as_str()) {
            let body = ft_contracts::investment::CreateInvestmentAccount {
                name,
                account_type,
                currencies,
            };
            let result = match crate::require_token(self.state) {
                Ok(token) => crate::send(request.json(&body), Some(&token)).await,
                Err(reason) => Err(reason),
            };
            return crate::print_result(result, self.machine);
        }
        let body = ft_contracts::cash_ledger::CreateCashAccount {
            name,
            r#type: account_type,
            currencies,
        };
        let key = crate::new_idempotency_key();
        let result = self
            .submit_account(
                &key,
                request.header("Idempotency-Key", &key).json(&body),
                |v| created(&body, SavedAccount::decode(v)?),
                |v| created(&body, SavedAccount::recovered(v, "account_create")?),
            )
            .await?;
        print_value(&result)
    }
}

fn created(
    input: &ft_contracts::cash_ledger::CreateCashAccount,
    receipt: SavedAccount,
) -> Option<Value> {
    let account = receipt.account;
    let id: i64 = account.account_id.parse().ok()?;
    (account.name == input.name.trim()
        && account.r#type == input.r#type
        && account.currencies == input.currencies
        && account.active
        && account.account_revision == 1)
        .then(|| json!({"id":id,"name":account.name,"type":account.r#type,"active":account.active}))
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
        let check = |v| created(&input, SavedAccount::decode(v)?);
        assert_eq!(check(saved.clone()).unwrap()["id"], 42);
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
            assert!(check(response).is_none(), "{field}");
        }
    }
}
