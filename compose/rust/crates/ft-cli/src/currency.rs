use crate::{maintenance::safe_code, new_idempotency_key, send};
use ft_contracts::cash_ledger::{CurrencyRequirements, ImportCurrencyRequirement};
use serde_json::Value;

const INVALID: &str = "account_response_invalid";

fn current(account: &Value, id: &str) -> Result<(i64, Vec<String>), String> {
    let revision = account["account_revision"]
        .as_i64()
        .filter(|v| *v > 0)
        .ok_or(INVALID)?;
    let currencies: Vec<String> =
        serde_json::from_value(account["currencies"].clone()).map_err(|_| INVALID)?;
    if account["account_id"] != id || account["deleted"] != false || currencies.len() > 100 {
        return Err(INVALID.into());
    }
    Ok((revision, currencies))
}

fn updated<'a>(
    response: &'a Value,
    id: &str,
    revision: i64,
    expected: &[String],
) -> Result<&'a Value, String> {
    let [item] = response["results"].as_array().ok_or(INVALID)?.as_slice() else {
        return Err(INVALID.into());
    };
    if item["account_id"] != id {
        return Err(INVALID.into());
    }
    if item["status"] == "failed" {
        return Err(item["error"]["code"]
            .as_str()
            .filter(|s| safe_code(s))
            .unwrap_or("account_update_failed")
            .into());
    }
    let account = &item["account"];
    let (next, codes) = current(account, id)?;
    if item["status"] != "updated"
        || account["committed"] != true
        || Some(next) != revision.checked_add(1)
        || codes != expected
        || account["receipt_id"].as_str().is_none_or(str::is_empty)
    {
        return Err(INVALID.into());
    }
    Ok(account)
}

pub async fn append(
    client: &reqwest::Client,
    base: &str,
    state: &crate::State,
    id: i64,
    currency: String,
) -> Result<Value, String> {
    let token = crate::require_token(state)?;
    let id = id.to_string();
    let account = send(
        client.get(format!("{base}/api/v1/accounts/by-id/{id}?view=cash")),
        Some(&token),
    )
    .await?;
    let (revision, mut expected) = current(&account, &id)?;
    if revision == i64::MAX {
        return Err(INVALID.into());
    }
    if !expected.contains(&currency) {
        expected.push(currency.clone());
    }
    let command = ImportCurrencyRequirement {
        account_id: id.clone(),
        expected_revision: revision,
        currencies: vec![currency],
        idempotency_key: new_idempotency_key(),
    };
    let result = send(
        client
            .post(format!(
                "{base}/api/v1/cash-import/accounts/currency-requirements"
            ))
            .json(&CurrencyRequirements {
                items: vec![command],
            }),
        Some(&token),
    )
    .await?;
    updated(&result, &id, revision, &expected).cloned()
}

#[test]
fn check_currency_append_response() {
    use serde_json::json;
    let account = json!({"account_id":"7","account_revision":3,"committed":true,"receipt_id":"ok","deleted":false,"currencies":["USD","CNY"]});
    assert!(current(&account, "8").is_err());
    let mut response = json!({"results":[{"account_id":"7","status":"updated","account":account}]});
    let check = |v: &Value| updated(v, "7", 2, &["USD".into(), "CNY".into()]).map(|_| ());
    check(&response).unwrap();
    let mut last = response.clone();
    last["results"][0]["account"]["account_revision"] = json!(i64::MAX);
    updated(&last, "7", i64::MAX - 1, &["USD".into(), "CNY".into()]).unwrap();
    for (field, value) in [
        ("account_revision", json!(2)),
        ("committed", json!(false)),
        ("currencies", json!(["CNY"])),
        ("account_id", json!("8")),
    ] {
        let mut bad = response.clone();
        bad["results"][0]["account"][field] = value;
        assert!(check(&bad).is_err());
    }
    response["results"][0]["status"] = json!("failed");
    response["results"][0]["error"] = json!({"code":"error\nmessage"});
    assert_eq!(check(&response).unwrap_err(), "account_update_failed");
}
