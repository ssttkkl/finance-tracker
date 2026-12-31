use crate::{import_confirmation::confirm_import, print_value, ImportCommand, ImportInput, State};
use ft_contracts::{ImportPage, ImportPreview};
use reqwest::{Client, RequestBuilder, StatusCode};
use serde_json::{json, Value};
use std::path::PathBuf;
mod failure;
pub(super) use failure::Failure;

pub(super) async fn execute(
    client: &Client,
    base: &str,
    state: &State,
    action: ImportCommand,
    machine: bool,
) -> Result<(), String> {
    let Some(token) = state.token.as_deref() else {
        return crate::print_result(
            Err("authentication_required 请先执行 ft auth login".into()),
            machine,
        );
    };
    match run(client, base, token, action).await {
        Ok(value) => print_value(&value),
        Err(error) => error.report(machine),
    }
}

async fn run(
    client: &Client,
    base: &str,
    token: &str,
    action: ImportCommand,
) -> Result<Value, Failure> {
    let batches = format!("{base}/api/v1/cash-import/batches");
    match action {
        ImportCommand::Prepare { files } => {
            let (id, _) = upload_files(client, base, token, files).await?;
            send(client.get(format!("{batches}/{id}/sources")), token).await
        }
        ImportCommand::Preview {
            input,
            batch_id,
            relation_choices,
        } => {
            let Preview { page, .. } =
                preview_import(client, base, token, input, batch_id, relation_choices).await?;
            serde_json::to_value(page).map_err(|_| "import_preview_invalid".into())
        }
        ImportCommand::Run {
            input,
            idempotency_key,
        } => {
            let Preview {
                input_id,
                mut uploaded,
                page,
            } = preview_import(client, base, token, input, None, Vec::new()).await?;
            let batch_id = &page.batch_id;
            let url = format!("{batches}/{batch_id}");
            let mapping = send(
                client.get(format!("{url}/mapping?summary_only=true")),
                token,
            )
            .await?;
            if mapping["batch_id"] != *batch_id
                || mapping["preview_input_id"] != input_id
                || mapping.get("account_id") != Some(&json!(page.account_id))
                || mapping["mappings"] != json!(page.mappings)
                || !mapping["pending"].is_object()
            {
                return Err("import_preview_invalid".into());
            }
            let status = send(client.get(&url), token).await?;
            if status["batch_id"] != *batch_id
                || status.get("account_id") != mapping.get("account_id")
                || status["status"] != "reviewed"
                || status["preview_ledger_seq"].as_u64().is_none()
                || status["row_count"].as_u64().is_none()
                || status["row_count"] != mapping["row_count"]
            {
                return Err("import_preview_invalid".into());
            }
            let receipt = confirm_import(client, base, token, batch_id, idempotency_key).await?;
            uploaded["batch_id"] = json!(batch_id);
            uploaded["row_count"] = status["row_count"].clone();
            Ok(json!({
                "batch_id": batch_id,
                "upload": uploaded,
                "mapping": { "account_id": page.account_id, "mappings": page.mappings, "pending": mapping["pending"] },
                "review_ledger_seq": status["preview_ledger_seq"],
                "review_total": page.total,
                "confirm": receipt,
            }))
        }
        ImportCommand::Status { batch_id } => {
            send(client.get(format!("{batches}/{batch_id}")), token).await
        }
        ImportCommand::Processing {
            batch_id,
            limit,
            after,
        } => {
            let request = client
                .get(format!("{batches}/{batch_id}/processing"))
                .query(&[("limit", limit), ("after", after)]);
            send(request, token).await
        }
        ImportCommand::Review {
            batch_id,
            limit,
            after,
        } => {
            let request = client
                .get(format!("{batches}/{batch_id}/review"))
                .query(&[("limit", limit), ("after", after)]);
            send(request, token).await
        }
        ImportCommand::Confirm {
            batch_id,
            idempotency_key,
        } => confirm_import(client, base, token, &batch_id, idempotency_key).await,
    }
}

fn batch_id(response: &Value) -> Result<String, Failure> {
    response["batch_id"]
        .as_str()
        .and_then(|id| crate::parse_import_id(id).ok())
        .ok_or_else(|| "protocol_error".into())
}

async fn send(request: RequestBuilder, token: &str) -> Result<Value, Failure> {
    Ok(request_json(request, token).await?.1)
}

async fn request_json(
    request: RequestBuilder,
    token: &str,
) -> Result<(StatusCode, Value), Failure> {
    let (status, body) = crate::send_with_status(request, Some(token)).await?;
    if !status.is_success() {
        return Err(Failure::rejected(
            crate::error_code(&body),
            &body["error"]["details"],
        ));
    }
    if !body.is_object() || body.get("error").is_some() {
        return Err("protocol_error".into());
    }
    Ok((status, body))
}

/// 文件名里写明的密码（工行导出常把密码放进文件名：`…密码013958.pdf`）。
fn password_from_filename(filename: &str) -> Option<String> {
    let index = filename.find("密码")?;
    let rest = &filename[index + "密码".len()..];
    let digits: String = rest.chars().take_while(|ch| ch.is_ascii_digit()).collect();
    if digits.is_empty() {
        None
    } else {
        Some(digits)
    }
}

async fn upload_files(
    client: &reqwest::Client,
    base: &str,
    token: &str,
    paths: Vec<PathBuf>,
) -> Result<(String, Value), Failure> {
    let batch = send(
        client.post(format!("{base}/api/v1/cash-import/batches")),
        token,
    )
    .await?;
    let mut id = batch_id(&batch)?;
    let mut uploaded = Value::Null;
    for (index, path) in paths.iter().enumerate() {
        let filename = path
            .file_name()
            .and_then(|name| name.to_str())
            .ok_or("import_file_read_failed")?;
        let mut source = std::fs::File::open(path).map_err(|_| "import_file_read_failed")?;
        let modified = source
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok());
        let mut bytes = Vec::new();
        std::io::Read::read_to_end(&mut source, &mut bytes)
            .map_err(|_| "import_file_read_failed")?;
        let extension = path
            .extension()
            .and_then(|v| v.to_str())
            .unwrap_or_default()
            .to_ascii_lowercase();
        let upload_name = match extension.as_str() {
            "csv" | "pdf" | "xls" | "xlsx" => format!("upload.{extension}"),
            _ => "upload.unknown".to_owned(),
        };
        let mut request = client
            .post(format!("{base}/api/v1/cash-import/batches/{id}/files"))
            .query(&[
                ("filename", upload_name.as_str()),
                ("append", if index > 0 { "true" } else { "false" }),
            ])
            .header("content-type", "application/octet-stream");
        if let Some(time) = modified {
            request = request.header("x-ft-modified-at-ms", time.as_millis().to_string());
        }
        if extension == "pdf" {
            if let Some(password) = password_from_filename(filename) {
                let mut value = reqwest::header::HeaderValue::from_str(&password)
                    .map_err(|_| "import_password_invalid")?;
                value.set_sensitive(true);
                request = request.header("x-ft-pdf-password", value);
            }
        }
        uploaded = send(request.body(bytes), token).await?;
        let next_id = batch_id(&uploaded)?;
        if uploaded["status"] != "uploaded" || (index == 0 && next_id != id) {
            return Err("protocol_error".into());
        }
        id = next_id;
    }
    Ok((id, uploaded))
}

struct Preview {
    input_id: String,
    uploaded: Value,
    page: ImportPage,
}

fn matches_selection(input: &ImportPreview, page: &ImportPage) -> bool {
    // 单来源只有 s1，服务端将它的选择放在顶层 account_id。
    match page.account_id {
        Some(id) => {
            page.mappings.is_empty()
                && input.account_id.is_none_or(|selected| selected == id)
                && input
                    .mappings
                    .iter()
                    .all(|(source, selected)| source == "s1" && *selected == id)
        }
        None => {
            input.account_id.is_none()
                && input
                    .mappings
                    .iter()
                    .all(|(source, selected)| page.mappings.get(source) == Some(selected))
        }
    }
}

async fn preview_import(
    client: &reqwest::Client,
    base: &str,
    token: &str,
    input: ImportInput,
    edit: Option<String>,
    relation_choices: Vec<ft_contracts::ImportRelationChoice>,
) -> Result<Preview, Failure> {
    let reselect = edit.is_some();
    let (batch_id, uploaded) = match (input.path, input.preparation_id, edit) {
        (Some(path), None, None) => upload_files(client, base, token, vec![path]).await?,
        (None, Some(id), None) => (id, serde_json::json!({})),
        (None, None, Some(id)) => {
            if input.account_id.is_none()
                && input.mappings.is_empty()
                && relation_choices.is_empty()
            {
                return Err(Failure::Missing("--map / --account-id / --decide"));
            }
            (id, serde_json::json!({}))
        }
        _ => return Err(Failure::Missing("FILE / --preparation-id")),
    };
    let selection = ImportPreview {
        reselect,
        account_id: input.account_id,
        mappings: input.mappings,
        relation_choices,
    };
    let mut request = client
        .post(format!(
            "{base}/api/v1/cash-import/batches/{batch_id}/preview"
        ))
        .json(&selection);
    let mut expected = None;
    let value = loop {
        let (status, value) = request_json(request, token).await?;
        if status != reqwest::StatusCode::ACCEPTED {
            break value;
        }
        let job: ft_contracts::PreviewJob =
            serde_json::from_value(value).map_err(|_| "import_preview_invalid")?;
        if uuid::Uuid::try_parse(&job.job_id).is_err()
            || expected.as_ref().is_some_and(|id| id != &job.job_id)
        {
            return Err("import_preview_invalid".into());
        }
        request = client
            .post(format!("{base}/api/v1/cash-import/preview-jobs"))
            .json(&job);
        expected = Some(job.job_id);
        tokio::time::sleep(std::time::Duration::from_millis(250)).await;
    };
    let page: ImportPage = serde_json::from_value(value).map_err(|_| "import_preview_invalid")?;
    if crate::parse_import_id(&page.batch_id).is_err()
        || page.batch_id == batch_id
        || !matches_selection(&selection, &page)
    {
        return Err("import_preview_invalid".into());
    }
    Ok(Preview {
        input_id: batch_id,
        uploaded,
        page,
    })
}

#[cfg(test)]
mod password_tests {
    use super::*;
    #[test]
    fn password_comes_from_filename() {
        assert_eq!(
            password_from_filename("工商银行历史明细（申请单号：1）密码013958.pdf").as_deref(),
            Some("013958")
        );
        assert_eq!(
            password_from_filename("202606130112316491068950-20260613_001密码349448.pdf")
                .as_deref(),
            Some("349448")
        );
        assert_eq!(password_from_filename("微信支付账单流水文件.xlsx"), None);
    }
}
