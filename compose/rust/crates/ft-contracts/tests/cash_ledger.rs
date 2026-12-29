use ft_contracts::cash_ledger::{CashPage, CashPageRequest, CASH_PAGE};
use serde_json::{from_value, json};

#[test]
fn cash_page_contract() {
    assert_eq!(CASH_PAGE.path, "/api/v1/cash-ledger/page");
    let request: CashPageRequest = from_value(
        json!({"filters":{"import_transaction_ids":["1","2"]},"timezone":"UTC","limit":20}),
    )
    .unwrap();
    assert_eq!(request.filters.import_transaction_ids.unwrap().len(), 2);
    assert!(from_value::<CashPageRequest>(
        json!({"filters":{"unknown":true},"timezone":"UTC","limit":10})
    )
    .is_err());
    assert!(from_value::<CashPage>(json!({"projection_version":1})).is_err());
}

#[test]
fn monthly_summary_requires_currencies() {
    let mut page = json!({"projection_version":1,"items":[],"page_size":20,"filters":{},
        "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
        "monthly_summaries":[{"month":"2026-10"}],"pending_item_count":0,"month_positions":[]});
    assert!(from_value::<CashPage>(page.clone()).is_err());
    page["monthly_summaries"][0]["currencies"] = json!([]);
    from_value::<CashPage>(page).unwrap();
}
