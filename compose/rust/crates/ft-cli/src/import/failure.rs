use crate::{maintenance::safe_code, parse_import_id, print_value};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

#[derive(Deserialize, Serialize)]
struct UnresolvedRow {
    file: usize,
    line: usize,
    code: String,
}

#[derive(Deserialize, Serialize)]
struct MissingCurrency {
    account_id: i64,
    name: String,
    currencies: Vec<String>,
}

fn reference(value: &Value) -> Option<String> {
    parse_import_id(value.as_str()?).ok()
}

pub(crate) enum Failure {
    Missing(&'static str),
    Unknown {
        batch: String,
        operation: String,
    },
    Rejected {
        code: String,
        next: Option<String>,
        details: serde_json::Map<String, Value>,
    },
}

impl From<&'static str> for Failure {
    fn from(code: &'static str) -> Self {
        Self::rejected(code, &Value::Null)
    }
}

impl Failure {
    pub(crate) fn rejected(code: &str, details: &Value) -> Self {
        let mut fields = serde_json::Map::new();
        let next = match code {
            "import_account_currency_required" => {
                let (id, flag) = if details.get("batch_id").is_some() {
                    ("batch_id", "--batch-id")
                } else {
                    ("preparation_id", "--preparation-id")
                };
                let (Some(reference), Ok(missing)) = (
                    reference(&details[id]),
                    Vec::<MissingCurrency>::deserialize(&details["missing_currencies"]),
                ) else {
                    return "protocol_error".into();
                };
                if missing.is_empty()
                    || missing.iter().any(|group| {
                        group.account_id <= 0
                            || group.currencies.is_empty()
                            || group.currencies.iter().any(|code| {
                                code.len() != 3 || !code.bytes().all(|b| b.is_ascii_uppercase())
                            })
                    })
                {
                    return "protocol_error".into();
                }
                fields.insert(id.into(), json!(reference));
                fields.insert("missing_currencies".into(), json!(missing));
                format!("请先用 ft account add-currency ID --currency CODE 补齐账户币种，再用 {flag} 重试")
            }
            "import_account_required" => {
                let (Some(id), Ok(sources), Ok(rows)) = (
                    reference(&details["preparation_id"]),
                    Vec::<ft_contracts::ImportSource>::deserialize(&details["missing_sources"]),
                    Vec::<UnresolvedRow>::deserialize(&details["unresolved_rows"]),
                ) else {
                    return "protocol_error".into();
                };
                if rows.iter().any(|row| !safe_code(&row.code))
                    || sources.iter().any(|src| {
                        !src.r#ref
                            .strip_prefix('s')
                            .is_some_and(|n| n.parse::<usize>().is_ok())
                    })
                {
                    return "protocol_error".into();
                }
                fields.insert("preparation_id".into(), json!(id));
                fields.insert("missing_sources".into(), json!(sources));
                fields.insert("unresolved_rows".into(), json!(rows));
                if !rows.is_empty() {
                    "有流水无法识别来源账户，请检查列出的行并重新导入文件".into()
                } else {
                    "请用 --map 指定缺失的账户，单来源也可用 --account-id".into()
                }
            }
            "plan_changed" | "ledger_version_mismatch" => {
                let subject = if code == "plan_changed" {
                    "账单内容"
                } else {
                    "账本"
                };
                format!("{subject}已发生变化，请重新预览后再导入\nft import prepare FILE...\nft import preview --preparation-id ID --map s1=12 --map s2=34")
            }
            "import_preview_queue_full" | "import_session_capacity_exceeded" => {
                "服务繁忙，请稍后重试".into()
            }
            "import_rows_too_large"
            | "import_session_draft_too_large"
            | "import_file_too_large" => "请缩短账单日期范围或减少文件数量后重试".into(),
            "import_file_read_failed" => "读取账单文件失败，请检查文件路径和读取权限".into(),
            "network_unavailable" => "网络异常".into(),
            "common_field_conflict" => "请保留原预览，导入后在流水详情选择保留的值".into(),
            _ => {
                return Self::Rejected {
                    code: code.into(),
                    next: None,
                    details: fields,
                }
            }
        };
        Self::Rejected {
            code: code.into(),
            next: Some(next),
            details: fields,
        }
    }

    pub(super) fn report(self, machine: bool) -> Result<(), String> {
        let message = match self {
            Self::Missing(parameter) => {
                if machine {
                    print_value(
                        &json!({"error":{"code":"missing_parameter", "parameter":parameter}}),
                    )?;
                }
                format!("missing_parameter 请指定 {parameter}")
            }
            Self::Unknown { batch, operation } => {
                print_value(&json!({"error":{
                    "code":"result_unknown", "commit_state":"unknown", "batch_id":batch, "operation_id":operation
                }}))?;
                "导入结果未知，请用原批次 ID 和操作键再次执行 ft import confirm".into()
            }
            Self::Rejected {
                code,
                next,
                mut details,
            } => {
                if machine {
                    let mut error = json!({"code":code});
                    if let Some(text) = &next {
                        error["next_action"] = json!(text);
                    }
                    details.insert("error".into(), error);
                }
                if !details.is_empty() {
                    print_value(&details)?;
                }
                match next {
                    Some(text) => format!("{code} {text}"),
                    None => code,
                }
            }
        };
        Err(message)
    }
}
