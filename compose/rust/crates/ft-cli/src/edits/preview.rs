use super::*;
use crate::cash::exact_ids;
use ft_contracts::cash_ledger::CashPlanDisplay;
use std::collections::BTreeMap;

#[derive(Deserialize, Serialize)]
struct Preview {
    plan_id: String,
    edit_context_id: String,
    plan_revision: i64,
    expires_at: String,
    summary: BTreeMap<String, i64>,
    item_counts: BTreeMap<String, u64>,
    can_commit: bool,
    items: Vec<Item>,
    pages: Pages,
    invalidated_choices: Vec<Invalidated>,
    additional_effects: Vec<Effect>,
}
#[derive(Deserialize, Serialize)]
struct Pages {
    items: Option<String>,
}
#[derive(Deserialize, Serialize)]
struct Effect {
    kind: String,
    reference: String,
    field: Option<String>,
}
#[derive(Deserialize, Serialize)]
struct Invalidated {
    kind: String,
    reference: String,
    code: String,
}
#[derive(Deserialize, Serialize)]
struct Item {
    preview_item_id: String,
    confirmation_status: String,
    anticipated_state: String,
    display: CashPlanDisplay,
    statistics_eligible: bool,
    member_refs: Vec<Member>,
    attention_reasons: Vec<Issue>,
    detail_available: bool,
}
#[derive(Deserialize, Serialize)]
struct Member {
    row_ref: Option<String>,
    transaction_id: Option<String>,
}
#[derive(Deserialize, Serialize)]
struct Issue {
    code: String,
    message: String,
    field_path: Option<String>,
    blocking_scope: String,
    next_action: String,
    after_import_action: Option<String>,
}

fn objects(value: &Value) -> bool {
    value
        .as_array()
        .is_some_and(|a| a.iter().all(Value::is_object))
}

fn decode(value: Value, expected: Option<&str>) -> Option<Preview> {
    if !objects(&value["invalidated_choices"])
        || !objects(&value["additional_effects"])
        || value["pages"].get("items").is_none()
        || !value["items"].as_array()?.iter().all(|item| {
            item["display"].is_object()
                && objects(&item["member_refs"])
                && objects(&item["attention_reasons"])
        })
    {
        return None;
    }
    let view: Preview = serde_json::from_value(value).ok()?;
    let total = view
        .item_counts
        .get("confirmed")?
        .checked_add(*view.item_counts.get("pending")?)?;
    if !valid_plan(&view.plan_id)
        || expected.is_some_and(|id| id != view.plan_id)
        || view.plan_revision <= 0
        || view.expires_at.trim().is_empty()
        || view.edit_context_id.is_empty()
        || view.items.len() as u64 != total.min(50)
        || (total > 50) != view.pages.items.is_some()
        || view.pages.items.as_ref().is_some_and(|s| s.is_empty())
        || (total == 0 && view.can_commit)
        || view.items.iter().any(|i| {
            i.preview_item_id.is_empty()
                || i.member_refs
                    .iter()
                    .any(|m| m.transaction_id.is_none() && m.row_ref.is_none())
        })
    {
        return None;
    }
    Some(view)
}

impl Output<'_> {
    pub(super) fn show_plan(&self, value: Value, expected: Option<&str>) -> Result<(), String> {
        let Some(view) = decode(value, expected) else {
            return self.fail(json!({"code":"protocol_error"}));
        };
        if self.machine {
            let mut result = json!(view);
            exact_ids(&mut result);
            return print_value(&result);
        }
        println!("修改预览 {}  版本 {}", view.plan_id, view.plan_revision);
        for item in view.items {
            let display = item.display;
            let fields = [
                display.occurred_at,
                display.counterparty,
                display.amount,
                display.currency,
                Some(display.accounts.join("、")),
                display.note,
            ];
            println!(
                "{}",
                terminal(&fields.into_iter().flatten().collect::<Vec<_>>().join("  "))
            );
        }
        if !view.can_commit {
            println!("需要先处理未完成的项目");
        }
        Ok(())
    }
}

#[test]
fn counted_items_must_be_visible() {
    let view = json!({
        "plan_id":format!("mp_{}.{}", "a".repeat(43), "b".repeat(16)),
        "edit_context_id":"a".repeat(43),"plan_revision":1,"expires_at":"2026-12-21T12:00:00Z",
        "can_commit":true,"items":[],"item_counts":{"confirmed":1,"pending":0},"summary":{},
        "pages":{"items":null},"additional_effects":[],"invalidated_choices":[]
    });
    assert!(decode(view, None).is_none());
}
