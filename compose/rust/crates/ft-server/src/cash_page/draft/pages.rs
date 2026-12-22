use super::*;

pub(super) fn first_page(stored: &Value) -> FtResult<Value> {
    let mut view = stored.clone();
    if view["items"].as_array().ok_or_else(incomplete)?.len() > 50 {
        let mut first = page(stored, "all", 50, None)?;
        view["items"] = first["items"].take();
        view["pages"]["items"] = first["next_cursor"].take();
    }
    Ok(view)
}

pub async fn items(
    state: &AppState,
    access: &WorkspaceAccess,
    plan_id: &str,
    query: &std::collections::HashMap<String, String>,
) -> FtResult<Value> {
    use crate::plan_page::invalid;

    let (mut tx, _) = access.begin_read(state).await?;
    let plan = store::current(&mut tx, state, access, plan_id).await?;
    tx.commit().await?;
    let limit = query
        .get("limit")
        .map(|raw| raw.parse::<i32>().map_err(|_| invalid()))
        .transpose()?
        .unwrap_or(50);
    let status = query
        .get("confirmation_status")
        .map(String::as_str)
        .unwrap_or("all");
    let result = page(
        &plan.view,
        status,
        limit,
        query.get("cursor").map(String::as_str),
    )?;
    access.recheck_read(state).await?;
    Ok(result)
}

fn page(view: &Value, status: &str, limit: i32, cursor: Option<&str>) -> FtResult<Value> {
    use crate::plan_page::{invalid, window};

    let plan_id = view["plan_id"].as_str().ok_or_else(incomplete)?;
    if !matches!(status, "all" | "confirmed" | "pending") {
        return Err(invalid());
    }
    let rows: Vec<_> = view["items"]
        .as_array()
        .ok_or_else(incomplete)?
        .iter()
        .filter(|row| status == "all" || row["confirmation_status"] == status)
        .collect();
    let page = window(plan_id, status, limit, None, cursor, rows.len())?;
    Ok(json!({"items": &rows[page.start..page.end], "next_cursor": page.next}))
}

#[cfg(test)]
mod page_tests {
    use super::*;

    #[test]
    fn initial_page_keeps_all_effects_and_resumes_at_the_next_item() {
        let rows: Vec<_> = (0..51)
            .map(|id| json!({"preview_item_id":id.to_string()}))
            .collect();
        let stored = json!({"plan_id":"plan", "items":rows, "pages":{"items":null},
            "additional_effects":[{"code":"other"}]});
        let first = first_page(&stored).unwrap();
        assert_eq!(first["items"], json!(&rows[..50]));
        assert_eq!(first["additional_effects"], stored["additional_effects"]);
        let cursor = first["pages"]["items"].as_str().unwrap();
        let last = page(&stored, "all", 50, Some(cursor)).unwrap();
        assert_eq!(last, json!({"items":[rows[50]],"next_cursor":null}));
        assert_eq!(stored["items"], json!(rows));
    }
}
