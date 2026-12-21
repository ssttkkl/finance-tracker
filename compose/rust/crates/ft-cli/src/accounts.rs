use crate::{
    cash::{exact_ids, terminal},
    maintenance::Output,
    print_value,
};
use ft_contracts::cash_ledger::{CashAccountDetails, CashAccountDirectory};
use serde_json::{json, Value};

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
