use crate::workspace_access::WorkspaceTx;
use ft_contracts::cash_ledger::{AccountReference, CashCategory, CashCategoryPathItem};
use ft_core::{
    cash::{
        graph::Edge,
        projection::{Fact, Kind},
        Amount,
    },
    FtError, FtResult, LedgerTime,
};
use std::collections::{BTreeMap as Map, BTreeSet as Set};

pub(super) fn incomplete() -> FtError {
    FtError::internal("projection.incomplete")
}

pub(super) struct Record {
    pub fact: Fact,
    pub revision: i64,
    pub record_id: String,
    pub source: Option<String>,
    pub codes: Set<String>,
    pub components: Vec<i64>,
}

pub(super) struct Entry {
    pub id: String,
    pub category: Option<String>,
    pub counterparty: String,
    pub note: String,
}

pub(super) struct Component {
    pub parent: i64,
    pub account: Option<i64>,
    pub currency: Option<String>,
    pub amount: Option<Amount>,
}

pub(super) struct Funding {
    pub component: i64,
    pub account: i64,
    pub currency: String,
    pub incoming: bool,
    pub amount: Option<Amount>,
}

#[derive(Default)]
pub(super) struct Snapshot {
    pub records: Map<i64, Record>,
    pub members: Map<i64, String>,
    pub entries: Map<String, Entry>,
    pub accounts: Map<i64, AccountReference>,
    pub categories: Map<String, CashCategory>,
    pub catalog: Vec<String>,
    pub components: Map<i64, Component>,
    pub edges: Map<i128, Edge>,
    pub pending: Map<i64, (i64, Option<i64>)>,
    pub grouped: Set<(Kind, i64, i64, i64)>,
    pub funding: Map<i64, Funding>,
}

fn time(raw: &str) -> FtResult<LedgerTime> {
    if !raw.is_ascii() {
        return Err(incomplete());
    }
    LedgerTime::parse_stored_text(raw).map_err(|_| incomplete())
}

fn amount(raw: Option<String>) -> FtResult<Option<Amount>> {
    raw.as_deref()
        .map(Amount::from_fact)
        .transpose()
        .map_err(|_| incomplete())
}

fn preferred(key: &[String]) -> (bool, bool, &[String]) {
    (key[3] != "provider_id", key[1] != "account", key)
}

// 两种数据库使用相同列和行类型，每次读取都绑定事务内已授权的工作区。
macro_rules! rows {
    ($tx:expr,$workspace:expr,$ty:ty,$sql:expr $(,$param:expr)*) => {{
        let rows: Vec<$ty> = match &mut *$tx {
            WorkspaceTx::Sqlite(db) => {
                sqlx::query_as($sql)
                    .bind($workspace)
                    $(.bind($param))*
                    .fetch_all(&mut **db)
                    .await
            }
            WorkspaceTx::Postgres(db) => {
                sqlx::query_as($sql)
                    .bind($workspace)
                    $(.bind($param))*
                    .fetch_all(&mut **db)
                    .await
            }
        }
        .map_err(|_| FtError::new(503, "storage_unavailable"))?;
        rows
    }};
}

pub(super) use rows;

impl Snapshot {
    pub async fn load(tx: &mut WorkspaceTx, w: &str) -> FtResult<Self> {
        let mut data = Self::default();
        data.catalog(tx, w).await?;
        data.transactions(tx, w, None).await?;
        data.relations(tx, w, None).await?;
        Ok(data)
    }

    pub(super) async fn load_entry(tx: &mut WorkspaceTx, w: &str, entry: &str) -> FtResult<Self> {
        let mut data = Self::default();
        data.account_refs(tx, w).await?;
        data.transactions(tx, w, Some(entry)).await?;
        data.relations(tx, w, Some(entry)).await?;
        Ok(data)
    }

    pub(super) async fn catalog(&mut self, tx: &mut WorkspaceTx, w: &str) -> FtResult<()> {
        self.account_refs(tx, w).await?;
        self.load_categories(tx, w).await
    }

    async fn account_refs(&mut self, tx: &mut WorkspaceTx, w: &str) -> FtResult<()> {
        for (id, name, kind, active) in rows!(
            tx,
            w,
            (i64, String, String, bool),
            "SELECT CAST(id AS BIGINT),name,type,active FROM accounts WHERE workspace_id=$1"
        ) {
            self.accounts.insert(
                id,
                AccountReference {
                    id,
                    name,
                    r#type: kind,
                    active,
                    currencies: None,
                },
            );
        }
        Ok(())
    }

    pub(super) async fn load_categories(&mut self, tx: &mut WorkspaceTx, w: &str) -> FtResult<()> {
        let mut order = Vec::new();
        for (id,name,parent_id,sort_order,description,depth,revision) in rows!(tx,w,(String,String,Option<String>,i32,Option<String>,i32,i64),
            "SELECT id,name,parent_id,sort_order,description,depth,CAST(revision AS BIGINT) FROM cash_categories WHERE workspace_id=$1"){

            self.categories.insert(id.clone(),CashCategory{id,name,parent_id,path:vec![],description,depth,sort_order,revision});
        }
        for id in self.categories.keys().cloned().collect::<Vec<_>>() {
            let mut key = Vec::new();
            let mut seen = Set::new();
            let mut path = Vec::new();
            let mut next = Some(&id);
            while let Some(parent) = next {
                let item = self.categories.get(parent).ok_or_else(incomplete)?;
                key.push((item.sort_order, item.id.clone()));
                if !seen.insert(&item.id) {
                    return Err(incomplete());
                }
                path.push(CashCategoryPathItem {
                    id: item.id.clone(),
                    name: item.name.clone(),
                });
                next = item.parent_id.as_ref();
            }
            path.reverse();
            self.categories.get_mut(&id).ok_or_else(incomplete)?.path = path;
            key.reverse();
            order.push((key, id));
        }
        order.sort();
        self.catalog = order.into_iter().map(|(_, id)| id).collect();
        Ok(())
    }

    pub(super) async fn category_revision(tx: &mut WorkspaceTx, w: &str) -> FtResult<i64> {
        Ok(rows!(
            tx,
            w,
            (i64,),
            "SELECT CAST(revision AS BIGINT) FROM cash_category_states WHERE workspace_id=$1"
        )
        .first()
        .map_or(0, |r| r.0))
    }

    pub(super) async fn directory_rows(
        tx: &mut WorkspaceTx,
        w: &str,
    ) -> FtResult<(i64, Vec<AccountReference>)> {
        let revision = Self::category_revision(tx, w).await?;
        Ok((revision, Self::cash_accounts(tx, w).await?))
    }

    pub(super) async fn cash_accounts(
        tx: &mut WorkspaceTx,
        w: &str,
    ) -> FtResult<Vec<AccountReference>> {
        let mut accounts = Vec::new();
        for (id, name, kind, active, raw) in rows!(
            tx,
            w,
            (i64, String, String, bool, Option<String>),
            "SELECT CAST(id AS BIGINT),name,type,active,CAST(currencies AS TEXT) FROM accounts
             WHERE workspace_id=$1 AND type IN ('cash','loan','lend') ORDER BY id"
        ) {
            let values =
                serde_json::from_str::<Option<Vec<String>>>(raw.as_deref().unwrap_or("null"))
                    .map_err(|_| incomplete())?
                    .unwrap_or_default();
            accounts.push(AccountReference {
                id,
                name,
                r#type: kind,
                active,
                currencies: Some(values.iter().map(|v| v.to_uppercase()).collect()),
            });
        }
        Ok(accounts)
    }

    pub(super) async fn investment_accounts(
        tx: &mut WorkspaceTx,
        w: &str,
    ) -> FtResult<Vec<AccountReference>> {
        let rows = rows!(
            tx,
            w,
            (i64, String, String, bool),
            "SELECT CAST(id AS BIGINT),name,type,active FROM accounts
             WHERE workspace_id=$1 AND type IN ('security','crypto') ORDER BY id"
        );
        Ok(rows
            .into_iter()
            .map(|(id, name, kind, active)| AccountReference {
                id,
                name,
                r#type: kind,
                active,
                currencies: None,
            })
            .collect())
    }

    async fn transactions(
        &mut self,
        tx: &mut WorkspaceTx,
        w: &str,
        entry: Option<&str>,
    ) -> FtResult<()> {
        self.facts(tx, w, entry).await?;
        type Text = Option<String>;
        for (id, category, note, counterparty) in rows!(
            tx,
            w,
            (String, Text, String, String),
            "SELECT id,category_id,note,counterparty FROM cash_entries WHERE workspace_id=$1
             AND (CAST($2 AS TEXT) IS NULL OR id=$2)",
            entry
        ) {
            self.entries.insert(
                id.clone(),
                Entry {
                    id,
                    category,
                    note,
                    counterparty,
                },
            );
        }
        self.members=rows!(tx,w,(i64,String),"SELECT CAST(transaction_id AS BIGINT),entry_id FROM cash_entry_members WHERE workspace_id=$1
             AND (CAST($2 AS TEXT) IS NULL OR entry_id=$2)",entry).into_iter().collect();
        Ok(())
    }

    pub(super) async fn facts(
        &mut self,
        tx: &mut WorkspaceTx,
        w: &str,
        entry: Option<&str>,
    ) -> FtResult<()> {
        let mut bindings: Map<i64, Vec<String>> = Map::new();
        for (id,source,scope,key,kind,identity) in rows!(tx,w,(i64,String,String,String,String,String),
            "SELECT CAST(transaction_id AS BIGINT),source_type,source_scope_kind,source_scope_key,identity_kind,identity_key
             FROM cash_source_bindings WHERE workspace_id=$1
             AND (CAST($2 AS TEXT) IS NULL OR transaction_id IN (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2))",entry){
            let candidate=vec![source,scope,key,kind,identity];
            if bindings.get(&id).is_none_or(|old|preferred(&candidate)<preferred(old)){
                bindings.insert(id,candidate);
            }
        }
        type Text = Option<String>;
        type Transaction = (
            i64,
            Option<i64>,
            Text,
            String,
            Text,
            String,
            Text,
            Text,
            Text,
            Text,
            String,
            String,
            String,
            Text,
            i64,
        );
        for (id,account,source,record_id,occurred,created,raw,currency,record_type,subtype,granularity,state,origin,transfer,revision) in rows!(tx,w,Transaction,
            "SELECT CAST(id AS BIGINT),CAST(account_id AS BIGINT),source_type,record_id,CAST(occurred_at AS TEXT),
             CAST(created_at AS TEXT),CAST(amount AS TEXT),currency,record_type,record_subtype,cash_granularity,state,record_origin,manual_transfer_id,CAST(row_revision AS BIGINT)
             FROM cash_transactions WHERE workspace_id=$1 AND deleted_at IS NULL
             AND (CAST($2 AS TEXT) IS NULL OR id IN (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2))",entry){
            let amount=amount(raw)?;
            let imported = origin == "import";
            let source_key=if let Some(key)=bindings.remove(&id){key}
            else if let ("manual_transfer",Some(t),Some(a))=(origin.as_str(),transfer.filter(|v|!v.is_empty()),amount.as_ref()){
                vec![origin,t,if a.negative(){"outgoing"}else{"incoming"}.into()]
            }else if imported && record_id.strip_prefix(ft_import::identity::PROVIDER_PREFIX)
                .is_some_and(|digest|digest.len()==64 && digest.bytes().all(|b| b.is_ascii_hexdigit())){
                vec![source.clone().filter(|s|!s.is_empty()).ok_or_else(incomplete)?,"provider-v1".into(),record_id.clone()]
            }else{vec![]};
            let fact=Fact{id,account,source:source.clone().unwrap_or_default(),source_key,imported,occurred:occurred.as_deref().map(time).transpose()?,
                created:Some(time(&created)?),amount,currency,record_type:record_type.unwrap_or_default(),subtype:subtype.unwrap_or_default(),
                aggregate:granularity=="aggregate",draft:state=="draft",attention:false,funding:None};
            self.records.insert(id,Record{fact,revision,source,record_id,codes:Set::new(),components:vec![]});
        }
        for (id,parent,account,currency,raw) in rows!(tx,w,(i64,i64,Option<i64>,Text,Text),
            "SELECT CAST(id AS BIGINT),CAST(cash_transaction_id AS BIGINT),CAST(account_id AS BIGINT),currency,CAST(amount AS TEXT)
             FROM cash_transaction_components WHERE workspace_id=$1
             AND (CAST($2 AS TEXT) IS NULL OR cash_transaction_id IN (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2)) ORDER BY cash_transaction_id,ordinal,id",entry){
            if let Some(r)=self.records.get_mut(&parent){
                r.components.push(id);
                self.components.insert(id,Component{parent,account,currency,amount:amount(raw)?});
            }
        }
        Ok(())
    }

    async fn relations(
        &mut self,
        tx: &mut WorkspaceTx,
        w: &str,
        entry: Option<&str>,
    ) -> FtResult<()> {
        for (id,code) in rows!(tx,w,(i64,String),"SELECT CAST(transaction_id AS BIGINT),code FROM cash_transaction_issues WHERE workspace_id=$1
             AND (CAST($2 AS TEXT) IS NULL OR transaction_id IN (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2))",entry){
            self.mark(id,code);
        }
        self.links(tx, w, entry).await
    }

    pub(super) async fn links(
        &mut self,
        tx: &mut WorkspaceTx,
        w: &str,
        entry: Option<&str>,
    ) -> FtResult<()> {
        type Id = Option<i64>;
        type Relation = (
            bool,
            i64,
            String,
            String,
            i64,
            Id,
            Id,
            Id,
            Option<String>,
            Option<String>,
            String,
            Id,
            Id,
        );
        // 同配对查询，工作区编号在执行时读取，避免新工作区的每条关联重扫全部备选。
        for (grouped,id,kind,state,primary,secondary,from,to,a,b,value,anchor,extra) in rows!(tx,w,Relation,
            "SELECT (r.decision_group_id IS NOT NULL OR c.id IS NOT NULL),CAST(r.id AS BIGINT),r.kind,r.state,
             CAST(r.primary_transaction_id AS BIGINT),CAST(r.secondary_transaction_id AS BIGINT),
             CAST(r.primary_component_id AS BIGINT),CAST(r.secondary_component_id AS BIGINT),r.primary_role,r.secondary_role,
             CAST(r.applied_amount AS TEXT),CAST(r.anchor_component_id AS BIGINT),
             CASE WHEN c.validity='valid' THEN CAST(c.candidate_component_id AS BIGINT) END
             FROM transaction_relations r LEFT JOIN cash_relation_candidates c
               ON r.state='draft' AND r.secondary_transaction_id IS NOT NULL
               AND c.workspace_id=r.workspace_id AND c.relation_id=r.id
               AND NOT COALESCE((c.candidate_transaction_id=r.primary_transaction_id AND c.candidate_component_id=r.primary_component_id)
                   OR (c.candidate_transaction_id=r.secondary_transaction_id AND c.candidate_component_id=r.secondary_component_id),false)
             WHERE r.workspace_id=(SELECT $1) AND r.active AND r.state IN ('confirmed','draft')
             AND (CAST($2 AS TEXT) IS NULL OR r.primary_transaction_id IN (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2)
              OR r.secondary_transaction_id IN (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2))",entry){
            if state=="draft"{
                self.pending.insert(id,(primary,secondary));
                if grouped {
                    // 原推荐和额外备选都受所在建议保护。确认时只解除本次选中的建议。
                    for (x,y) in [from.zip(to), anchor.zip(extra)].into_iter().flatten() {
                        self.grouped.insert((kind.parse()?, x.min(y), x.max(y), id));
                    }
                }
                self.mark(primary,"relation_pending".into());
                if let Some(other)=secondary{self.mark(other,"relation_pending".into());}
                continue;
            }
            if !self.records.contains_key(&primary) && !secondary.is_some_and(|id|self.records.contains_key(&id)){continue;}
            let kind=kind.parse()?;
            let amount=Amount::from_fact(&value)?;
            let applied=if kind!=Kind::TransferPair && amount.is_zero(){None}else{Some(amount)};
            self.edges.insert(id.into(),Edge{id:id.into(),kind,state,active:true,primary,secondary:secondary.ok_or_else(incomplete)?,
                from:from.ok_or_else(incomplete)?,to:to.ok_or_else(incomplete)?,roles:(a.ok_or_else(incomplete)?,b.ok_or_else(incomplete)?),applied});
        }
        for (id,component,direction,account,currency,raw) in rows!(tx,w,(i64,i64,String,i64,String,Option<String>),
            "SELECT CAST(f.id AS BIGINT),CAST(f.cash_transaction_component_id AS BIGINT),f.direction,CAST(e.account_id AS BIGINT),
             e.currency,CAST(CASE WHEN f.direction='cash_to_investment' THEN e.to_amount ELSE e.from_amount END AS TEXT)
             FROM cash_investment_funding_relations f JOIN investment_events e ON e.workspace_id=f.workspace_id AND e.id=f.investment_event_id
             WHERE f.workspace_id=$1 AND f.status='accepted' AND f.active_slot='active'
             AND (CAST($2 AS TEXT) IS NULL OR f.cash_transaction_component_id IN (SELECT id FROM cash_transaction_components WHERE workspace_id=$1 AND cash_transaction_id IN (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2))) ORDER BY f.id",entry){
            if let Some(part)=self.components.get(&component){
                self.records.get_mut(&part.parent).ok_or_else(incomplete)?.fact.funding.get_or_insert(id);
                self.funding.insert(id,Funding{component,account,currency,incoming:direction=="cash_to_investment",amount:amount(raw)?});
            }
        }
        Ok(())
    }
    pub(super) fn requires_group(&self, kind: Kind, from: i64, to: i64) -> bool {
        let key = |relation| (kind, from.min(to), from.max(to), relation);
        self.grouped
            .range(key(i64::MIN)..=key(i64::MAX))
            .next()
            .is_some()
    }

    fn mark(&mut self, id: i64, code: String) {
        if let Some(row) = self.records.get_mut(&id) {
            row.fact.attention = true;
            row.codes.insert(code);
        }
    }
}
