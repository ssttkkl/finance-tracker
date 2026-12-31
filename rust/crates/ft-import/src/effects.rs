//! 从有效账单原文提取备注和来源说明。原始单元格只读，不能据此变更本方身份。
use crate::{ParsedRow, SourceType};
use ft_core::{cash::Amount, FtError, FtResult};
use serde_json::{value::RawValue, Map, Value};
use std::collections::BTreeMap;

mod bank;
mod merchant;
mod platform;
pub(crate) use platform::without_installment;
#[cfg(test)]
mod tests;

pub type Fields = BTreeMap<String, Box<RawValue>>;
type Metadata = Map<String, Value>;
type Cells = BTreeMap<String, String>;

fn space(c: char) -> bool {
    c.is_whitespace() || matches!(c, '\u{1c}'..='\u{1f}')
}
// regex-lite 的 \d 和 \s 只匹配 ASCII。账单里的期数和空格使用和旧数据一致的字符集。
fn pattern(rule: &str) -> regex_lite::Regex {
    let spaces = r"[\s\u001c-\u001f\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]";
    let mut digits = String::from("[");
    for zero in ft_core::cash::DECIMAL_ZEROS {
        digits.push(char::from_u32(*zero).unwrap());
        digits.push('-');
        digits.push(char::from_u32(zero + 9).unwrap());
    }
    digits.push(']');
    regex_lite::Regex::new(&rule.replace(r"\s", spaces).replace(r"\d", &digits)).unwrap()
}
fn cells(source: &str, fields: &Fields, for_explanation: bool) -> Cells {
    let pdf = matches!(source, "icbc_credit" | "icbc_debit");
    let mut result = Cells::new();
    for (k, v) in fields {
        let name = if pdf {
            k.chars().filter(|c| !space(*c)).collect()
        } else if for_explanation && matches!(source, "wechat" | "alipay") {
            let key = crate::tabular::label(k);
            match key.as_str() {
                "交易单号" | "交易订单号" | "商户单号" | "商家订单号" => {
                    k.clone()
                }
                _ => key,
            }
        } else {
            k.clone()
        };
        // 两个列名去除空格后重名，不能任取其中一列。
        result
            .entry(name)
            .and_modify(String::clear)
            .or_insert_with(|| serde_json::from_str::<String>(v.get()).unwrap_or_default());
    }
    result
}

pub fn neutral_credit_repayment(fields: &Fields) -> bool {
    let keys: Vec<_> = fields.keys().cloned().collect();
    let (category, direction) = crate::tabular::category_and_direction(&keys);
    let cell = |index: Option<usize>| {
        index
            .and_then(|i| fields.get(&keys[i]))
            .and_then(|raw| serde_json::from_str::<String>(raw.get()).ok())
            .unwrap_or_default()
    };
    crate::record_type::neutral_credit_repayment(&cell(category), &cell(direction))
}

pub fn source_note(source: &str, fields: &Fields) -> String {
    let fields = cells(source, fields, false);
    if source == "wechat" {
        return fields.get("商品").cloned().unwrap_or_default();
    }
    [
        "备注",
        "備註",
        "注释",
        "描述",
        "商品说明",
        "商品",
        "交易描述",
        "附言",
        "交易地点/附言",
        "摘要",
        "remark",
        "remarks",
        "comment",
        "comments",
        "description",
        "note",
    ]
    .into_iter()
    .filter_map(|k| fields.get(k))
    .find(|s| !s.trim_matches(space).is_empty())
    .cloned()
    .unwrap_or_default()
}

const IDENTITY: [&str; 5] = [
    "platform_scope",
    "_source_account_identifier",
    "file_account_key",
    "card_number",
    "source_display_name",
];

pub fn stored(original: &Fields) -> Metadata {
    let mut metadata = Metadata::new();
    for (k, v) in original {
        let value = match k.as_str() {
            "_is_refund"
            | "_is_reversal"
            | "_icbc_refund_merchant_trusted"
            | "payment_id_conflict"
            | "payment_time_to_second" => {
                serde_json::from_str::<bool>(v.get()).ok().map(Value::Bool)
            }
            "txn_type"
            | "txn_id"
            | "merchant_order_id"
            | "payment_merchant_alias"
            | "payment_card"
            | "platform_status"
            | "status"
            | "_wechat_direction"
            | "_alipay_direction"
            | "direction"
            | "summary"
            | "refund_signal"
            | "_refund_signal"
            | "_ccb_refund_signal"
            | "_raw_cp"
            | "offset_type"
            | "_debit_offset_type"
            | "location"
            | "acct_name_raw"
            | "_ccb_location_cp"
            | "_ccb_acct_cp"
            | "payment_method" => string_value(v),
            k if IDENTITY.contains(&k) => string_value(v),
            _ => None,
        };
        if let Some(value) = value {
            metadata.insert(k.clone(), value);
        }
    }
    metadata
}
fn string_value(raw: &RawValue) -> Option<Value> {
    serde_json::from_str::<String>(raw.get())
        .ok()
        .filter(|s| !s.is_empty())
        .map(Value::String)
}

fn put(m: &mut Metadata, key: &str, value: &str) {
    if !value.is_empty() {
        m.insert(key.to_string(), Value::String(value.to_string()));
    }
}

fn text<'a>(cells: &'a Cells, key: &str) -> &'a str {
    cells
        .get(key)
        .map(|v| v.trim_matches(space))
        .unwrap_or_default()
}

pub fn explain(
    source: &str,
    fields: &Fields,
    amount: Option<&Amount>,
    original: &Fields,
) -> Metadata {
    explain_with_identity(source, fields, amount, stored_identity(original))
}

fn stored_identity(original: &Fields) -> Metadata {
    let mut identity = stored(original);
    identity.retain(|key, _| IDENTITY.contains(&key.as_str()));
    identity
}

fn source_identity(source: SourceType, owner: Option<&str>) -> Metadata {
    let mut identity = Metadata::new();
    let bank = match source {
        SourceType::IcbcCredit => "工商银行信用卡",
        SourceType::IcbcDebit => "工商银行借记卡",
        SourceType::CcbDebit => "建设银行",
        SourceType::Wechat | SourceType::Alipay => {
            // 只用账单头区分订单证据的来源，不改变跨文件交易身份。
            if let Some(owner) = owner.filter(|s| !s.is_empty()) {
                let scope = ft_core::json::canonical_digest(&serde_json::json!([source, owner]));
                put(&mut identity, "platform_scope", &scope);
            }
            return identity;
        }
    };
    let mut label = bank.to_owned();
    if let Some(account) = owner.and_then(crate::funding::card_number) {
        put(&mut identity, "_source_account_identifier", &account);
        if source != SourceType::CcbDebit {
            put(&mut identity, "file_account_key", &account);
        }
        if source != SourceType::CcbDebit || !account.contains('*') {
            let tail = &account[account.len() - 4..];
            put(&mut identity, "card_number", tail);
            label.push_str(&format!("({tail})"));
        }
    }
    put(&mut identity, "source_display_name", &label);
    identity
}

/// 首次导入只信任资金扫描确认的本方身份，来源单元格只能产生交易说明。
pub fn initial(
    source: SourceType,
    row: &ParsedRow,
    owner: Option<&str>,
) -> FtResult<Box<RawValue>> {
    imported(source.as_str(), row, source_identity(source, owner))
}

pub fn reimport(source: &str, row: &ParsedRow, original: &Fields) -> FtResult<Box<RawValue>> {
    imported(source, row, stored_identity(original))
}

fn imported(source: &str, row: &ParsedRow, mut identity: Metadata) -> FtResult<Box<RawValue>> {
    let invalid = || FtError::internal("import_source_invalid");
    let fields = serde_json::from_str(row.original.json()?).map_err(|_| invalid())?;
    let amount = Amount::from_fact(&row.amount)?;
    if row.exact_second
        && matches!(row.record_type.as_str(), "consumption" | "refund")
        && matches!(source, "wechat" | "alipay" | "icbc_credit")
    {
        identity.insert("payment_time_to_second".into(), Value::Bool(true));
    }
    let metadata = explain_with_identity(source, &fields, Some(&amount), identity);
    serde_json::value::to_raw_value(&metadata).map_err(|_| invalid())
}

/// 在折叠同名列前比较原始凭证。平台原订单仍只采用各自的标准列。
pub fn payment_references(source: &str, fields: &Fields) -> Metadata {
    let mut metadata = Metadata::new();
    let mut references = BTreeMap::new();
    for (name, raw) in fields {
        let column: String = name.chars().filter(|c| !space(*c)).collect();
        let key = match column.as_str() {
            "交易单号" | "交易订单号" => "txn_id",
            "商户单号" | "商家订单号" => "merchant_order_id",
            _ => continue,
        };
        let Ok(value) = serde_json::from_str::<String>(raw.get()) else {
            continue;
        };
        let Some(id) = crate::identity::valid_provider_id(&value) else {
            continue;
        };
        // 别名列只参与同类凭证的冲突检查，不能替代平台原订单。
        if key == "merchant_order_id"
            && match source {
                "wechat" => name != "商户单号",
                "alipay" => name != "商家订单号",
                _ => false,
            }
        {
            put(&mut metadata, "payment_merchant_alias", id);
        }
        if references
            .insert(key, id.to_owned())
            .is_some_and(|other| other != id)
        {
            metadata.insert("payment_id_conflict".into(), Value::Bool(true));
            return metadata;
        }
    }
    if matches!(
        source,
        "ccb_debit" | "icbc_credit" | "icbc_debit" | "icbc_asia"
    ) {
        for (key, id) in references {
            put(&mut metadata, key, &id);
        }
    }
    metadata
}

fn explain_with_identity(
    source: &str,
    fields: &Fields,
    amount: Option<&Amount>,
    mut metadata: Metadata,
) -> Metadata {
    metadata.extend(payment_references(source, fields));
    let fields = cells(source, fields, true);
    let positive = amount.is_some_and(|a| a > &Amount::default());
    match source {
        "wechat" | "alipay" => {
            platform::explain(&mut metadata, &fields, source == "wechat", amount)
        }
        "icbc_credit" | "icbc_debit" => {
            bank::icbc(&mut metadata, &fields, source == "icbc_credit", positive)
        }
        "ccb_debit" | "icbc_asia" => {
            bank::debit(&mut metadata, &fields, source == "icbc_asia", positive)
        }
        _ => {}
    }
    metadata
}
