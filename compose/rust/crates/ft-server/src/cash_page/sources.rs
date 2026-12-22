use super::{
    snapshot::{incomplete, rows},
    *,
};
use crate::workspace_access::WorkspaceTx;
use serde_json::{
    json,
    value::{to_raw_value, RawValue},
    Value,
};
use std::collections::BTreeMap;

pub(crate) async fn cash_sources(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Result<Json<CashMembersRequest>, JsonRejection>,
) -> ApiResult<OnlineCashSources> {
    let Json(body) = request.map_err(|_| FtError::bad_request("invalid_request"))?;
    let w = &access.workspace;
    let (mut tx, version) = access.begin_read(&state).await?;
    let data = Snapshot::load(&mut tx, w).await?;
    let (data, projection, ids) = crate::diagnostics::blocking(move || {
        let view = data.view(&body.projection_id)?;
        let projection = view.render(version);
        let ids = view.projection.members;
        Ok::<_, FtError>((data, projection, ids))
    })
    .await
    .map_err(|_| incomplete())??;
    let entry = projection.entry_id.as_deref().ok_or_else(incomplete)?;
    let mut by_id = data.source_rows(&mut tx, w, entry).await?;
    tx.commit().await?;
    let members = ids
        .into_iter()
        .map(|id| by_id.remove(&id).ok_or_else(incomplete))
        .collect::<FtResult<_>>()?;
    access.recheck_read(&state).await?;
    Ok(Json(OnlineCashSources {
        projection_version: version,
        projection,
        members,
    }))
}

type Text = Option<String>;
// 账单原文中的数字订单号和高精度小数不得经过浮点转换。
fn value(raw: Text) -> FtResult<Box<RawValue>> {
    RawValue::from_string(raw.unwrap_or_else(|| "null".into())).map_err(|_| incomplete())
}

impl Snapshot {
    fn account_name(&self, id: Option<i64>) -> String {
        id.and_then(|i| self.accounts.get(&i))
            .map(|a| a.name.clone())
            .unwrap_or_default()
    }

    pub(super) async fn source_rows(
        &self,
        tx: &mut WorkspaceTx,
        w: &str,
        entry: &str,
    ) -> FtResult<BTreeMap<i64, OnlineSourceMember>> {
        let ids = self
            .members
            .iter()
            .filter_map(|(&id, e)| (e == entry).then_some(id))
            .collect::<Vec<_>>();
        let mut result = self.source_fields(tx, w, &ids).await?;
        for (parent,id,kind,state,active,row_revision,decision_group_id) in rows!(tx,w,(i64,i64,String,String,bool,i64,Text),
            "SELECT CAST(m.transaction_id AS BIGINT),CAST(r.id AS BIGINT),r.kind,r.state,r.active,CAST(r.row_revision AS BIGINT),r.decision_group_id
             FROM cash_entry_members m JOIN transaction_relations r ON r.workspace_id=m.workspace_id
             AND (m.transaction_id IN (r.primary_transaction_id,r.secondary_transaction_id,r.anchor_transaction_id)
             OR (r.active AND r.state='draft' AND EXISTS (
                    SELECT 1 FROM cash_relation_candidates c JOIN cash_transactions t
                      ON t.workspace_id=c.workspace_id AND t.id=c.candidate_transaction_id
                    WHERE c.workspace_id=r.workspace_id AND c.relation_id=r.id AND c.candidate_transaction_id=m.transaction_id
                      AND c.validity='valid' AND c.expected_row_revision=t.row_revision AND t.deleted_at IS NULL)))
             WHERE m.workspace_id=$1 AND m.entry_id=$2 ORDER BY r.id",entry) {
            if let Some(member)=result.get_mut(&parent){
                member.relations.push(CashRecordRelationView{relation_id:id.to_string(),kind,state,active,row_revision,decision_group_id});
            }
        }
        Ok(result)
    }

    pub(super) async fn source_fields(
        &self,
        tx: &mut WorkspaceTx,
        w: &str,
        selected: &[i64],
    ) -> FtResult<BTreeMap<i64, OnlineSourceMember>> {
        if selected.is_empty() {
            return Ok(BTreeMap::new());
        }
        let ids = serde_json::to_string(selected).map_err(|_| incomplete())?;
        let sqlite = matches!(tx, WorkspaceTx::Sqlite(_));
        macro_rules! selected_sql {
            ($before:literal, $after:literal) => {
                if sqlite {
                    concat!($before, "SELECT value FROM json_each($2)", $after)
                } else {
                    concat!($before, "SELECT CAST(value AS BIGINT) FROM json_array_elements_text(CAST($2 AS JSON))", $after)
                }
            };
        }
        let mut result = BTreeMap::new();
        let mut parts: BTreeMap<i64, Vec<Value>> = BTreeMap::new();
        type Source = (
            i64,
            String,
            String,
            String,
            Text,
            Text,
            Text,
            Text,
            Text,
            String,
            String,
            Text,
        );
        for (id,party,account,note,attrs,category,payload,kind,subtype,origin,granularity,transfer) in rows!(tx,w,Source,
            selected_sql!("SELECT CAST(t.id AS BIGINT),t.counterparty,t.counterparty_account,t.note,
              CAST(t.counterparty_account_attrs AS TEXT),t.category_id,CAST(t.source_payload AS TEXT),
              t.record_type,t.record_subtype,t.record_origin,t.cash_granularity,t.manual_transfer_id
             FROM cash_transactions t WHERE t.workspace_id=$1 AND t.id IN (", ") AND t.deleted_at IS NULL"),&ids) {
            let row=self.records.get(&id).ok_or_else(incomplete)?;
            let f=&row.fact;
            let Value::Object(fields)=json!({
                "counterparty":party,"counterparty_account":account,
                "note":note,"category_id":category,"record_type":kind,"record_subtype":subtype,
                "amount":f.amount.as_ref().map(ToString::to_string),
                "currency":f.currency,"occurred_at":f.occurred.map(|t|format!("{}+00:00",t.sqlite_text())),
                "account_id":f.account.map(|v|v.to_string()),"cash_granularity":granularity,
                "state":if f.draft {"draft"} else {"posted"},"source_type":row.source,
                "record_id":row.record_id,"record_origin":origin,"manual_transfer_id":transfer
            }) else {return Err(incomplete())};
            let mut fields = fields.into_iter().map(|(key,v)| {
                Ok((key,to_raw_value(&v).map_err(|_|incomplete())?))
            }).collect::<FtResult<BTreeMap<_,_>>>()?;
            fields.insert("source_payload".into(),value(payload)?);
            fields.insert("counterparty_account_attrs".into(),value(attrs)?);
            result.insert(id,OnlineSourceMember{id:id.to_string(),row_revision:row.revision,fields,
                account_name:self.account_name(f.account),components:vec![],relations:vec![]});
        }
        for (id,ordinal,label) in rows!(tx,w,(i64,i64,String),
            selected_sql!("SELECT CAST(c.id AS BIGINT),CAST(c.ordinal AS BIGINT),c.label FROM cash_transaction_components c
             WHERE c.workspace_id=$1 AND c.cash_transaction_id IN (", ") ORDER BY c.ordinal,c.id"),&ids) {
            let Some(part)=self.components.get(&id) else {continue};
            let member=result.get_mut(&part.parent).ok_or_else(incomplete)?;
            let amount=part.amount.as_ref().map(ToString::to_string);
            parts.entry(part.parent).or_default().push(json!({
                "component_id":id.to_string(),"ordinal":ordinal,"account_id":part.account.map(|v|v.to_string()),
                "amount":amount,"currency":part.currency
            }));
            member.components.push(OnlineSourcePart{id:id.to_string(),amount,currency:part.currency.clone(),
                account_name:self.account_name(part.account),label});
        }
        for (id, member) in &mut result {
            let items = parts.remove(id).unwrap_or_default();
            member.fields.insert(
                "components".into(),
                to_raw_value(&items).map_err(|_| incomplete())?,
            );
        }
        Ok(result)
    }
}
