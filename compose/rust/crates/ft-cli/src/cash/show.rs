use super::{exact_ids, terminal, Output};
use crate::print_value;
use clap::Args;
use ft_contracts::{cash_evidence::Evidence, cash_ledger::CashMembersRequest};
use serde_json::{json, Value};

#[derive(Args, Debug)]
pub struct Show {
    #[arg(value_name = "PROJECTION_ID")]
    id: String,
    #[arg(long)]
    workspace: Option<String>,
}

impl Output<'_> {
    pub async fn show_cash(&self, args: Show) -> Result<(), String> {
        let body = CashMembersRequest {
            projection_id: args.id,
        };
        let evidence: Evidence = self
            .request(
                args.workspace,
                self.client
                    .post(format!("{}/api/v1/cash-ledger/evidence", self.base))
                    .json(&body),
                false,
            )
            .await?;
        let p = &evidence.projection;
        if p.projection_id != body.projection_id
            || p.projection_version != Some(evidence.projection_version)
            || p.transaction_id != evidence.root_record.record.id
        {
            return self.fail(json!({"code":"protocol_error"}));
        }
        if !self.machine {
            println!(
                "{}  {}  {}  {}  {}",
                terminal(&p.projection_id),
                terminal(p.occurred_at.as_deref().unwrap_or("")),
                terminal(p.amount.as_deref().unwrap_or("")),
                terminal(p.currency.as_deref().unwrap_or("")),
                terminal(&p.counterparty)
            );
            println!(
                "来源  {}  {}",
                terminal(
                    evidence
                        .root_record
                        .record
                        .source_type
                        .as_deref()
                        .unwrap_or("")
                ),
                terminal(&p.record_id)
            );
            return Ok(());
        }
        let mut value = json!(evidence);
        let view = &mut value["projection"];
        if let Some(map) = view.as_object_mut() {
            map.remove("component_accounts");
        }
        for path in ["/account", "/transfer/from_account", "/transfer/to_account"] {
            if let Some(account) = view.pointer_mut(path).and_then(Value::as_object_mut) {
                account.remove("currencies");
            }
        }
        if let Some(category) = view["category"].as_object_mut() {
            category.retain(|k, _| matches!(k.as_str(), "id" | "name" | "path"));
        }
        exact_ids(&mut value);
        print_value(
            &json!({"workspace_id":self.state.active_workspace_id,"ledger_seq":evidence.projection_version.to_string(),"evidence":value}),
        )
    }
}
