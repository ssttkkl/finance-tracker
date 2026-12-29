use super::*;
use ft_contracts::cash_ledger::CashCurrentRecord;

#[derive(serde::Serialize)]
pub(crate) struct Saved {
    receipt: Value,
    current_record_status: &'static str,
    current_record: Option<CashCurrentRecord>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Input {
    expected_revision: i64,
    patch: Map<String, Value>,
}

pub(super) fn digest(c: &Change) -> String {
    canonical_digest(&json!([
        "cash-draft-save-v1",
        c.transaction_id,
        c.expected_revision,
        c.patch
    ]))
}

pub(crate) async fn direct(
    state: &AppState,
    access: &WorkspaceAccess,
    transaction_id: String,
    body: Value,
    key: &str,
) -> FtResult<Saved> {
    let transaction = id(&transaction_id).map_err(|_| FtError::not_found("record_not_found"))?;
    let invalid = || FtError::new(422, "record_input_invalid");
    if !body.is_object() {
        return Err(invalid());
    }
    let Input {
        expected_revision,
        patch,
    } = serde_json::from_value(body).map_err(|_| invalid())?;
    if expected_revision < 1 || patch.is_empty() {
        return Err(invalid());
    }
    let command = Change {
        intent: "save_draft".into(),
        entry_id: None,
        restore_note_token: None,
        expected_entry_revision: None,
        transaction_id,
        expected_revision,
        patch,
        edit_context_id: None,
        previous_plan_id: None,
        expected_plan_revision: None,
        issue_resolutions: vec![],
        member_patches: vec![],
        relation_choices: vec![],
        relation_additions: vec![],
    };
    let mut tx = access.begin_write(state).await?;
    let receipt = match receipt(&mut tx, access, key, None, Some(digest(&command))).await? {
        Some(saved) => {
            tx.commit().await?;
            saved
        }
        None => {
            let prepared = facts::prepare(&mut tx, access, &command)
                .await
                .map_err(not_committed)?;
            capacity(&mut tx, access, &command, &prepared)
                .await
                .map_err(not_committed)?;
            let result = write::apply(&mut tx, access, &command, None, prepared, key)
                .await
                .map_err(not_committed)?;
            tx.commit().await?;
            result
        }
    };
    // 重放保留原收据。详情来自写入完成后的授权读取，可能已被再次编辑或删除。
    let (current_record_status, current_record) =
        match super::super::record::read(state, access, transaction).await {
            Ok(record) => ("available", Some(record)),
            Err(e) if e.code == "record_not_found" => ("deleted", None),
            Err(_) => ("unavailable", None),
        };
    Ok(Saved {
        receipt,
        current_record_status,
        current_record,
    })
}
fn not_committed(e: FtError) -> FtError {
    e.with_details(json!({"commit_state":"not_committed"}))
}
