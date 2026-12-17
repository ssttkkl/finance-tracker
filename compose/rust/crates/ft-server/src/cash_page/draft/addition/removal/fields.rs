//! 拆开收支时，未受人工保护的字段取代表流水当前值。
use super::*;

const ACCOUNT: &str = "counterparty_account";
const ATTRS: &str = "counterparty_account_attrs";
const KEYS: [&str; 5] = ["category_id", "note", "counterparty", ACCOUNT, ATTRS];

#[derive(Clone, serde::Serialize)]
pub(super) struct Fields {
    pub values: Map<String, Value>,
    pub manual: BTreeSet<String>,
}

fn protected(manual: &BTreeSet<String>) -> BTreeSet<&str> {
    let mut keys: BTreeSet<_> = KEYS.into_iter().filter(|k| manual.contains(*k)).collect();
    if keys.contains(ACCOUNT) || keys.contains(ATTRS) {
        keys.extend([ACCOUNT, ATTRS]);
    }
    keys
}

impl Fields {
    pub fn validate(&self) -> FtResult<()> {
        let text = |key: &str| {
            self.values
                .get(key)
                .and_then(Value::as_str)
                .ok_or_else(changed)
        };
        text("note")?;
        text("counterparty")?;
        if !self
            .values
            .get("category_id")
            .is_some_and(|v| v.is_null() || v.is_string())
        {
            return Err(changed());
        }
        let attrs: Vec<String> =
            serde_json::from_value(self.values.get(ATTRS).ok_or_else(changed)?.clone())
                .map_err(|_| changed())?;
        if !merge::valid_account(text(ACCOUNT)?, &attrs) {
            return Err(changed());
        }
        Ok(())
    }

    pub fn apply(&mut self, shared: &Self) -> FtResult<()> {
        for key in protected(&shared.manual) {
            self.values.insert(
                key.into(),
                shared.values.get(key).ok_or_else(changed)?.clone(),
            );
        }
        self.manual.extend(
            shared
                .manual
                .iter()
                .filter(|k| KEYS.contains(&k.as_str()))
                .cloned(),
        );
        self.validate()
    }

    pub fn diffs(&self, restored: &Self, refs: &Value) -> Vec<Value> {
        protected(&self.manual)
            .into_iter()
            .filter(|k| self.values.get(*k) != restored.values.get(*k))
            .map(|key| {
                json!({"field":key,"current":self.values[key].clone(),
                "restored":restored.values[key].clone(),"member_refs":refs})
            })
            .collect()
    }
}

pub(super) struct Entry {
    pub identity: i64,
    pub root: i64,
    pub revision: i64,
    pub shared: Fields,
    pub standalone: BTreeMap<i64, Fields>,
    pub original: BTreeMap<i64, Map<String, Value>>,
    pub data: Snapshot,
    pub sources: BTreeMap<i64, ft_contracts::cash_ledger::OnlineSourceMember>,
    pub signature: String,
}

impl Entry {
    pub async fn load(tx: &mut WorkspaceTx, w: &str, id: String) -> FtResult<Self> {
        let data = Snapshot::load_entry(tx, w, &id).await?;
        let sources = data.source_rows(tx, w, &id).await?;
        let current = data.entries.get(&id).ok_or_else(changed)?;
        let (identity,root,revision,account,attrs,manual)=rows!(tx,w,(i64,i64,i64,String,String,String),
            "SELECT CAST(identity_transaction_id AS BIGINT),CAST(root_transaction_id AS BIGINT),revision,
             counterparty_account,CAST(counterparty_account_attrs AS TEXT),CAST(manual_fields AS TEXT)
             FROM cash_entries WHERE workspace_id=$1 AND id=$2",&id).pop().ok_or_else(changed)?;
        let attrs: Vec<String> = serde_json::from_str(&attrs).map_err(|_| changed())?;
        let shared = Fields {
            values: Map::from_iter([
                ("category_id".into(), json!(current.category)),
                ("note".into(), json!(current.note)),
                ("counterparty".into(), json!(current.counterparty)),
                (ACCOUNT.into(), json!(account)),
                (ATTRS.into(), json!(attrs)),
            ]),
            manual: serde_json::from_str(&manual).map_err(|_| changed())?,
        };
        shared.validate()?;
        let mut standalone = BTreeMap::new();
        let mut original = BTreeMap::new();
        let mut versions = BTreeMap::new();
        for (member,stored,flags) in rows!(tx,w,(i64,String,String),
            "SELECT CAST(transaction_id AS BIGINT),CAST(standalone_values AS TEXT),CAST(standalone_manual_fields AS TEXT)
             FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2 ORDER BY transaction_id",&id){
            let row=sources.get(&member).ok_or_else(changed)?;
            let read=|key:&str|->FtResult<Value>{serde_json::from_str(row.fields.get(key).ok_or_else(changed)?.get()).map_err(|_|changed())};
            if !matches!(read("record_origin")?.as_str(),Some("legacy"|"import")) {return Err(incompatible());}
            versions.insert(member,row.row_revision);
            let mut source=Map::new();
            for key in KEYS {source.insert(key.into(),read(key)?);}
            let mut restored=Fields{values:serde_json::from_str(&stored).map_err(|_|changed())?,
                manual:serde_json::from_str(&flags).map_err(|_|changed())?};
            let locked=protected(&restored.manual);
            for key in KEYS {
                if !locked.contains(key) {restored.values.insert(key.into(),source[key].clone());}
            }
            restored.validate()?;
            original.insert(member,source);
            standalone.insert(member,restored);
        }
        if standalone.len() != data.members.len()
            || !standalone.contains_key(&identity)
            || !standalone.contains_key(&root)
        {
            return Err(changed());
        }
        let related = Dependencies::for_entries(tx, w, [&id, &id], None).await?;
        let signature = canonical_digest(&json!([
            w, id, identity, root, revision, shared, standalone, original, versions, related
        ]));
        Ok(Self {
            identity,
            root,
            revision,
            shared,
            standalone,
            original,
            data,
            sources,
            signature,
        })
    }
}
