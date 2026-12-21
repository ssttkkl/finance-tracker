use crate::{
    accounts::SavedAccount, cash::receipt::rejection, maintenance::Output, new_idempotency_key,
    print_value,
};
use ft_contracts::cash_ledger::{CashAccountView, CurrencyRequirements, ImportCurrencyRequirement};
use reqwest::StatusCode;
use serde_json::{json, Value};

struct Append {
    account: CashAccountView,
    expected: Vec<String>,
}

impl Append {
    fn prepare(value: Value, id: &str, code: &str) -> Option<Self> {
        if !value["capabilities"].is_object() || value.get("error").is_some() {
            return None;
        }
        let account: CashAccountView = serde_json::from_value(value).ok()?;
        if account.account_id != id
            || account.deleted
            || account.currencies.len() > 100
            || !(1..i64::MAX).contains(&account.account_revision)
        {
            return None;
        }
        let mut expected = account.currencies.clone();
        if !expected.iter().any(|c| c == code) {
            expected.push(code.into());
        }
        Some(Self { account, expected })
    }

    fn check(&self, saved: SavedAccount) -> Option<SavedAccount> {
        let after = &saved.account;
        let before = &self.account;
        (after.account_id == before.account_id
            && after.account_revision == before.account_revision + 1
            && after.name == before.name
            && after.r#type == before.r#type
            && after.active == before.active
            && after.currencies == self.expected)
            .then_some(saved)
    }

    fn result(&self, body: Value) -> Option<Result<SavedAccount, String>> {
        let [item] = body["results"].as_array()?.as_slice() else {
            return None;
        };
        // 批量响应只有账户对象携带提交凭据。包装层的凭据不能替代或否定它。
        if [&body, item].iter().any(|v| {
            v.get("receipt_id").is_some()
                || v.get("committed").is_some()
                || v.get("commit_state").is_some()
        }) || item["account_id"] != self.account.account_id
        {
            return None;
        }
        match item["status"].as_str()? {
            "updated" if item.get("error").is_none() => self
                .check(SavedAccount::decode(item["account"].clone())?)
                .map(Ok),
            "failed" if item.get("account").is_none() => {
                let status = u16::try_from(item["error"]["status"].as_u64()?).ok()?;
                rejection(StatusCode::from_u16(status).ok()?, item).map(|code| Err(code.into()))
            }
            _ => None,
        }
    }
}

impl Output<'_> {
    pub async fn append_currency(&self, id: i64, currency: String) -> Result<(), String> {
        let id = id.to_string();
        let read = self.client.get(format!(
            "{}/api/v1/accounts/by-id/{id}?view=cash",
            self.base
        ));
        let current = self.request(None, read, false).await?;
        let Some(append) = Append::prepare(current, &id, &currency) else {
            return self.fail(json!({"code":"account_response_invalid"}));
        };
        let key = new_idempotency_key();
        let command = ImportCurrencyRequirement {
            account_id: id,
            expected_revision: append.account.account_revision,
            currencies: vec![currency],
            idempotency_key: key.clone(),
        };
        let request = self
            .client
            .post(format!(
                "{}/api/v1/cash-import/accounts/currency-requirements",
                self.base
            ))
            .json(&CurrencyRequirements {
                items: vec![command],
            });
        let result = self
            .submit_account(
                &key,
                request,
                |v| append.result(v),
                |v| {
                    append
                        .check(SavedAccount::recovered(v, "account_update")?)
                        .map(Ok)
                },
            )
            .await?;
        match result {
            Ok(account) => print_value(&account),
            Err(code) => self.fail(json!({"code":code})),
        }
    }
}

#[test]
fn check_currency_append_response() {
    let mut account = json!({"account_id":"7","account_revision":2,"deleted":false,"currencies":["USD"],
        "name":"外币卡","type":"cash","active":true,"capabilities":{"can_update":true,"can_delete":false}});
    assert!(Append::prepare(account.clone(), "8", "CNY").is_none());
    let append = Append::prepare(account.clone(), "7", "CNY").unwrap();
    let mut near_limit = account.clone();
    near_limit["account_revision"] = json!(i64::MAX);
    assert!(Append::prepare(near_limit.clone(), "7", "CNY").is_none());
    near_limit["account_revision"] = json!(i64::MAX - 1);
    let last = Append::prepare(near_limit, "7", "CNY").unwrap();
    account["account_revision"] = json!(3);
    account["receipt_id"] = json!(uuid::Uuid::new_v4().to_string());
    account["committed"] = json!(true);
    account["currencies"] = json!(["USD", "CNY"]);
    let response = json!({"results":[{"account_id":"7","status":"updated","account":account}]});
    assert!(matches!(append.result(response.clone()), Some(Ok(_))));
    let mut final_result = response.clone();
    final_result["results"][0]["account"]["account_revision"] = json!(i64::MAX);
    assert!(matches!(last.result(final_result), Some(Ok(_))));
    for (field, value) in [
        ("account_revision", json!(2)),
        ("committed", json!(false)),
        ("currencies", json!(["CNY"])),
        ("account_id", json!("8")),
        ("name", json!("已变更")),
        ("receipt_id", json!(" ")),
        ("commit_state", json!("unknown")),
    ] {
        let mut bad = response.clone();
        bad["results"][0]["account"][field] = value;
        assert!(append.result(bad).is_none());
    }
    let mut refused = json!({"results":[{"account_id":"7","status":"failed",
        "error":{"status":409,"code":"account_changed","commit_state":"not_committed"}}]});
    assert!(matches!(append.result(refused.clone()),Some(Err(code)) if code=="account_changed"));
    let mut contradictory = refused.clone();
    contradictory["committed"] = json!(true);
    assert!(append.result(contradictory).is_none());
    refused["results"][0]["error"]["code"] = json!("error\nmessage");
    assert!(append.result(refused).is_none());
}
