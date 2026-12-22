use super::{
    snapshot::{incomplete, rows},
    *,
};
use crate::workspace_access::WorkspaceTx;
use serde_json::value::{to_raw_value, RawValue};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;

mod issues;
pub(super) use issues::pending_source;
type Fields = BTreeMap<String, Box<RawValue>>;

const COMMON: &[&str] = &[
    "category_id",
    "counterparty",
    "counterparty_account",
    "counterparty_account_attrs",
    "note",
];
const FINANCIAL: &[&str] = &[
    "amount",
    "currency",
    "occurred_at",
    "account_id",
    "components",
    "cash_granularity",
    "record_type",
    "record_subtype",
];

fn permissions(editable: bool, financial: bool, draft: bool) -> Vec<String> {
    if !editable {
        return vec![];
    }
    let mut fields = COMMON.to_vec();
    if financial {
        fields.extend(FINANCIAL);
    }
    if draft {
        fields.push("source_payload");
    }
    fields.sort_unstable();
    fields.into_iter().map(String::from).collect()
}

pub(crate) async fn cash_record(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Result<Json<CashRecordRequest>, JsonRejection>,
) -> ApiResult<CashCurrentRecord> {
    let Json(body) = request.map_err(|_| FtError::bad_request("invalid_request"))?;
    let missing = || FtError::not_found("record_not_found");
    let id = body
        .transaction_id
        .parse::<i64>()
        .ok()
        .filter(|v| *v > 0 && v.to_string() == body.transaction_id)
        .ok_or_else(missing)?;
    Ok(Json(read(&state, &access, id).await?))
}

pub(super) async fn read(
    state: &AppState,
    access: &crate::workspace_access::WorkspaceAccess,
    id: i64,
) -> ft_core::FtResult<CashCurrentRecord> {
    let missing = || FtError::not_found("record_not_found");
    let w = &access.workspace;
    let (mut tx, version, editable) = access.begin_read_with_role(state).await?;
    let data = Snapshot::load(&mut tx, w).await?;
    let row = data.records.get(&id).ok_or_else(missing)?;
    let entry_id = data.members.get(&id).ok_or_else(incomplete)?;
    let mut members = data.source_rows(&mut tx, w, entry_id).await?;
    let count = members.len();
    let current = members.get(&id).ok_or_else(incomplete)?;
    let origin: String = serde_json::from_str(
        current
            .fields
            .get("record_origin")
            .ok_or_else(incomplete)?
            .get(),
    )
    .map_err(|_| incomplete())?;
    let transfer = editable
        && origin == "manual_transfer"
        && count == 2
        && super::draft::supports_transfer_edit(&mut tx, w, entry_id).await?;
    let entry = entry_view(
        &mut tx,
        w,
        entry_id,
        &members,
        transfer,
        permissions(
            editable,
            origin == "manual" && count == 1 || transfer,
            false,
        ),
    )
    .await?;
    let issues = issues::read(
        &mut tx,
        w,
        id,
        &data,
        editable,
        count == 1,
        entry.manual_fields.iter().any(|key| key == "note"),
    )
    .await?;
    tx.commit().await?;
    let current = members.remove(&id).ok_or_else(incomplete)?;
    let draft = row.fact.draft;
    let manual = origin == "manual";
    let pending = draft || row.fact.attention;
    let projection_ref = crate::diagnostics::blocking(move || {
        Ok::<_, FtError>(
            data.views()?
                .into_iter()
                .find(|v| v.projection.members.contains(&id))
                .map(|v| CashCurrentProjectionRef {
                    transaction_id: id.to_string(),
                    projection_id: v.id,
                    projection_version: version,
                    attention_count: v.projection.attention as i64,
                }),
        )
    })
    .await
    .map_err(|_| incomplete())??;
    access.recheck_editability(state, editable).await?;
    Ok(CashCurrentRecord {
        record_origin: origin,
        entry: Some(entry),
        transaction_id: current.id,
        state: if draft { "draft" } else { "posted" }.into(),
        row_revision: current.row_revision,
        confirmation_status: if pending { "pending" } else { "confirmed" }.into(),
        fields: current.fields,
        editable_fields: permissions(editable && (draft || manual && count == 1), true, draft),
        issues,
        relations: current.relations,
        projection_ref,
        component_choices: vec![],
        unavailable_reason: None,
        ledger_seq: Some(version),
    })
}

async fn entry_view(
    tx: &mut WorkspaceTx,
    w: &str,
    entry: &str,
    members: &BTreeMap<i64, OnlineSourceMember>,
    supports_transfer_edit: bool,
    editable_fields: Vec<String>,
) -> FtResult<CashEntryView> {
    type Entry = (
        i64,
        i64,
        Option<String>,
        String,
        String,
        String,
        String,
        String,
    );
    let (root,revision,category,party,account,attrs,note,manual)=rows!(tx,w,Entry,
        "SELECT CAST(root_transaction_id AS BIGINT),CAST(revision AS BIGINT),category_id,counterparty,counterparty_account,
         CAST(counterparty_account_attrs AS TEXT),note,CAST(manual_fields AS TEXT)
         FROM cash_entries WHERE workspace_id=$1 AND id=$2",entry).pop().ok_or_else(incomplete)?;
    let source = members.get(&root).ok_or_else(incomplete)?;
    let kind = source.fields.get("source_type").ok_or_else(incomplete)?;
    let kind: Option<String> = serde_json::from_str(kind.get()).map_err(|_| incomplete())?;
    let payload = source.fields.get("source_payload").ok_or_else(incomplete)?;
    let (original_note, original_note_token) =
        original_note(root, source.row_revision, kind.as_deref(), payload.get())?;
    let fields = BTreeMap::from([
        (
            "category_id".into(),
            to_raw_value(&category).map_err(|_| incomplete())?,
        ),
        (
            "counterparty".into(),
            to_raw_value(&party).map_err(|_| incomplete())?,
        ),
        (
            "counterparty_account".into(),
            to_raw_value(&account).map_err(|_| incomplete())?,
        ),
        (
            "counterparty_account_attrs".into(),
            RawValue::from_string(attrs).map_err(|_| incomplete())?,
        ),
        (
            "note".into(),
            to_raw_value(&note).map_err(|_| incomplete())?,
        ),
    ]);
    Ok(CashEntryView {
        entry_id: entry.to_owned(),
        revision,
        fields,
        original_note,
        original_note_token,
        editable_fields,
        supports_transfer_edit,
        manual_fields: serde_json::from_str(&manual).map_err(|_| incomplete())?,
    })
}

pub(super) fn original_note(
    root: i64,
    revision: i64,
    kind: Option<&str>,
    payload: &str,
) -> FtResult<(String, String)> {
    let note = source_note(kind, payload)?;
    let encoded = serde_json::to_string(&note).map_err(|_| incomplete())?;
    let token = format!("[{root}, {revision}, {encoded}]");
    Ok((note, format!("{:x}", Sha256::digest(token.as_bytes()))))
}

fn source_note(source: Option<&str>, raw: &str) -> FtResult<String> {
    let fields = serde_json::from_str::<Option<Fields>>(raw)
        .map_err(|_| incomplete())?
        .unwrap_or_default();
    Ok(ft_import::effects::source_note(
        source.unwrap_or_default(),
        &fields,
    ))
}
