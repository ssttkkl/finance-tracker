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

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Detail {
    preview_item_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    entry: Option<serde_json::Map<String, Value>>,
    members: Vec<serde_json::Map<String, Value>>,
    issues: Vec<serde_json::Map<String, Value>>,
    field_diffs: Vec<serde_json::Map<String, Value>>,
    relation_choices: Vec<serde_json::Map<String, Value>>,
    relation_effects: Vec<serde_json::Map<String, Value>>,
}

fn decode_item(value: Value, item: i64) -> Option<Detail> {
    value.as_object()?;
    let detail: Detail = serde_json::from_value(value).ok()?;
    (detail.preview_item_id == item.to_string() && !detail.members.is_empty()).then_some(detail)
}

impl Output<'_> {
    pub(super) fn show_item(&self, value: Value, item: i64) -> Result<(), String> {
        let Some(detail) = decode_item(value, item) else {
            return self.fail(json!({"code":"protocol_error"}));
        };
        let mut result = json!(detail);
        exact_ids(&mut result);
        print_value(&result)
    }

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

#[test]
fn item_detail_binds_the_requested_id_and_requires_named_fields() {
    let detail = json!({
        "preview_item_id":"9007199254740993","members":[{"transaction_id":"9007199254740993"}],
        "issues":[],"field_diffs":[],"relation_choices":[],"relation_effects":[]
    });
    let id = 9007199254740993;
    assert!(decode_item(detail.clone(), id).is_some());
    let mut updated = detail.clone();
    updated["entry"] = json!({"fields":{"note":"手工备注"},"editable_fields":[]});
    assert_eq!(json!(decode_item(updated.clone(), id).unwrap()), updated);
    assert!(decode_item(detail.clone(), id - 1).is_none());
    assert!(decode_item(json!([id.to_string(), [{}], [], [], [], []]), id).is_none());
    for bad in [json!([]), json!([null])] {
        let mut invalid = detail.clone();
        invalid["members"] = bad;
        assert!(decode_item(invalid, id).is_none());
    }
}
