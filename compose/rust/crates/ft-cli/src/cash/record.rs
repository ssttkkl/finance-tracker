use super::{terminal, Output};
use crate::print_value;
use clap::Args;
use ft_contracts::cash_ledger::{CashCurrentRecord, CashRecordRequest, CASH_RECORD};
use serde_json::{
    json,
    value::{to_raw_value, RawValue},
};
use std::collections::BTreeMap;

#[derive(Args, Debug)]
pub struct Record {
    #[arg(value_name = "TRANSACTION_ID")]
    id: String,
    #[arg(long)]
    workspace: Option<String>,
}

pub(crate) type Fields = BTreeMap<String, Box<RawValue>>;

// 只改协议中的整数标识。原文和待处理字段原样输出，不经浮点数解码。
pub(crate) fn exact_record(
    record: &CashCurrentRecord,
    candidate: bool,
) -> serde_json::Result<Fields> {
    let mut fields: Fields = serde_json::from_str(to_raw_value(record)?.get())?;
    fields.remove("ledger_seq");
    if !candidate {
        fields.remove("component_choices");
        fields.remove("unavailable_reason");
    }
    fields.insert(
        "row_revision".into(),
        to_raw_value(&record.row_revision.to_string())?,
    );
    for (key, identifier) in [
        ("entry", "revision"),
        ("projection_ref", "projection_version"),
    ] {
        if let Some(value) = fields.get_mut(key).filter(|v| v.get() != "null") {
            let mut object: Fields = serde_json::from_str(value.get())?;
            stringify(&mut object, identifier)?;
            *value = to_raw_value(&object)?;
        }
    }
    for (key, identifier) in [("issues", "revision"), ("relations", "row_revision")] {
        if let Some(value) = fields.get_mut(key) {
            let mut rows: Vec<Fields> = serde_json::from_str(value.get())?;
            for row in &mut rows {
                stringify(row, identifier)?;
                if row
                    .get("after_import_action")
                    .is_some_and(|v| v.get() == "null")
                {
                    row.remove("after_import_action");
                }
                if !row
                    .get("code")
                    .is_some_and(|v| v.get() == r#""source_identity_ambiguous""#)
                {
                    row.remove("candidates");
                }
                if let Some(candidates) = row.get_mut("candidates") {
                    let mut items: Vec<Fields> = serde_json::from_str(candidates.get())?;
                    for item in &mut items {
                        stringify(item, "row_revision")?;
                        if let Some(display) = item.get_mut("display") {
                            let mut visible: Fields = serde_json::from_str(display.get())?;
                            visible.retain(|k, _| {
                                matches!(
                                    k.as_str(),
                                    "occurred_at"
                                        | "amount"
                                        | "currency"
                                        | "counterparty"
                                        | "note"
                                        | "accounts"
                                )
                            });
                            *display = to_raw_value(&visible)?;
                        }
                    }
                    *candidates = to_raw_value(&items)?;
                }
            }
            *value = to_raw_value(&rows)?;
        }
    }
    Ok(fields)
}

fn stringify(fields: &mut Fields, key: &str) -> serde_json::Result<()> {
    if let Some(value) = fields.get_mut(key) {
        *value = to_raw_value(value.get())?;
    }
    Ok(())
}

#[derive(serde::Serialize)]
struct Response<'a> {
    workspace_id: &'a Option<String>,
    ledger_seq: String,
    record: Fields,
}

impl Output<'_> {
    pub async fn record(&self, args: Record) -> Result<(), String> {
        let input = CashRecordRequest {
            transaction_id: args.id,
        };
        let record: CashCurrentRecord = self
            .request(
                args.workspace,
                self.client
                    .post(format!("{}{}", self.base, CASH_RECORD.path))
                    .json(&input),
                false,
            )
            .await?;
        let Some(seq) = record.ledger_seq.filter(|s| *s >= 0) else {
            return self.fail(json!({"code":"protocol_error"}));
        };
        if record.transaction_id != input.transaction_id
            || record
                .projection_ref
                .as_ref()
                .is_some_and(|r| r.projection_version != seq)
        {
            return self.fail(json!({"code":"protocol_error"}));
        }
        if self.machine {
            print_value(&Response {
                workspace_id: &self.state.active_workspace_id,
                ledger_seq: seq.to_string(),
                record: exact_record(&record, false).map_err(|_| "protocol_error")?,
            })
        } else {
            let mut parts = vec![terminal(&record.transaction_id)];
            for field in ["amount", "currency", "source_type"] {
                if let Some(text) = record
                    .fields
                    .get(field)
                    .and_then(|v| serde_json::from_str::<String>(v.get()).ok())
                {
                    parts.push(terminal(&text));
                }
            }
            println!("{}", parts.join("  "));
            Ok(())
        }
    }
}
