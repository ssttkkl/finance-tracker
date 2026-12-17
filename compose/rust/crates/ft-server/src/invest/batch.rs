use super::{insert_event, InvestmentInput};
use crate::{cash::Batch, state::AppState, workspace_access::WorkspaceTx};
use ft_core::{cash::Amount, FtError, FtResult};
use serde_json::{json, Value};

fn invalid(field: &str) -> FtError {
    FtError::bad_request("payload_invalid").with_details(json!({ "field": field }))
}

fn text<'a>(event: &'a Value, field: &str, default: &'a str, max: usize) -> FtResult<&'a str> {
    let value = match event.get(field) {
        None => default,
        Some(value) => value.as_str().ok_or_else(|| invalid(field))?,
    };
    if value.contains('\0') || value.chars().count() > max {
        return Err(invalid(field));
    }
    Ok(value)
}

fn amount(event: &Value, field: &str, required: bool) -> FtResult<Option<String>> {
    let raw = match event.get(field) {
        None | Some(Value::Null) if !required => return Ok(None),
        None => return Err(invalid(field)),
        Some(value) => value.as_str().ok_or_else(|| invalid(field))?,
    };
    if raw.contains('_') {
        return Err(invalid(field));
    }
    let value = Amount::parse(raw).map_err(|_| invalid(field))?;
    if (required || field == "commission") && value.negative() {
        return Err(invalid(field));
    }
    Ok(Some(value.to_string()))
}

// 每组首项是未提供子类型时使用的默认值。
fn subtype<'a>(event: &'a Value, kind: &str) -> FtResult<&'a str> {
    let allowed: &[&'static str] = match kind {
        "funding" => &["external", "subaccount"],
        "trade" => &["security", "fx", "repo"],
        "income" => &["dividend_cash", "dividend_stock", "interest", "reward"],
        "expense" => &["commission", "tax", "interest", "handling_fee", "penalty"],
        "reversal" => &[
            "expense_commission",
            "expense_tax",
            "expense_interest",
            "expense_handling_fee",
            "expense_penalty",
            "funding_withdrawal",
        ],
        "subscription" => &["ipo_debit", "ipo_refund"],
        "adjustment" => &["manual", "fx_net", "unclassified"],
        "snapshot" => &["cash", "position"],
        _ => return Err(invalid("record_type")),
    };
    let value = text(event, "record_subtype", allowed[0], 32)?;
    if !allowed.contains(&value) {
        return Err(invalid("record_subtype"));
    }
    Ok(value)
}

async fn insert(tx: &mut WorkspaceTx, workspace: &str, event: &Value) -> FtResult<i64> {
    let account_id = event
        .get("account_id")
        .and_then(Value::as_i64)
        .ok_or_else(|| invalid("account_id"))?;
    let record_type = text(event, "record_type", "funding", 64)?;
    let trade = record_type == "trade";
    let from = amount(event, "from_amount", trade)?;
    let to = amount(event, "to_amount", trade)?;
    let commission = amount(event, "commission", false)?;
    let input = InvestmentInput {
        account_id,
        record_type,
        record_subtype: subtype(event, record_type)?,
        occurred_at: text(event, "occurred_at", "1970-01-01T00:00:00Z", usize::MAX)?,
        currency: text(event, "currency", "CNY", 3)?,
        note: text(event, "note", "", usize::MAX)?,
        from_ticker: text(event, "from_ticker", "", 64)?,
        from_amount: from.as_deref(),
        to_ticker: text(event, "to_ticker", "", 64)?,
        to_amount: to.as_deref(),
        commission: commission.as_deref(),
        commission_asset: text(event, "commission_asset", "", 64)?,
        payload: event.clone(),
    };
    if trade && input.from_ticker.trim().is_empty() {
        return Err(invalid("from_ticker"));
    }
    if trade && input.to_ticker.trim().is_empty() {
        return Err(invalid("to_ticker"));
    }
    if input.commission.is_some_and(|v| v != "0") && input.commission_asset.trim().is_empty() {
        return Err(invalid("commission_asset"));
    }
    let (id, _) = insert_event(tx, workspace, &input).await?;
    Ok(id)
}

pub(crate) async fn import_batch(
    state: &AppState,
    batch: Batch<'_>,
    body: &Value,
) -> FtResult<Value> {
    let (mut tx, saved) = batch.begin(state).await?;
    if let Some(saved) = saved {
        tx.commit().await?;
        return Ok(saved);
    }
    let events = body
        .get("events")
        .and_then(Value::as_array)
        .filter(|events| !events.is_empty())
        .ok_or_else(|| invalid("events"))?;
    let mut ids = Vec::with_capacity(events.len());
    for event in events {
        ids.push(insert(&mut tx, batch.workspace(), event).await?);
    }
    batch
        .finish(tx, json!({"inserted": ids.len(), "event_ids": ids}))
        .await
}
