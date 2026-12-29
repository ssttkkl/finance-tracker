use super::*;

#[test]
fn validate_settings_without_connecting() {
    let valid = |endpoint: &str, prefix: &str| {
        R2::load(|key| {
            Some(
                match key {
                    "FT_R2_ENDPOINT" => endpoint,
                    "FT_R2_PREFIX" => prefix,
                    "FT_R2_REGION" => "auto",
                    _ => "example",
                }
                .to_owned(),
            )
        })
        .is_ok()
    };
    for bad in [
        "http://example.invalid",
        "https://user@example.invalid",
        "https://example.invalid/a",
        "https://example.invalid/..",
        "https://example.invalid?",
        "https://example.invalid/#",
    ] {
        assert!(!valid(bad, "cash-import"));
    }
    for prefix in ["/", "../other", "ledger?", "bad key"] {
        assert!(!valid("https://example.invalid", prefix));
    }
    assert!(valid("https://example.invalid/", "/finance/cash/"));
}
use axum::{
    body::Bytes,
    extract::State,
    http::{HeaderMap, Method, StatusCode, Uri},
    response::{IntoResponse, Response},
    Router,
};
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

#[derive(Clone, Default)]
struct Mock(Arc<Mutex<BTreeMap<String, (Bytes, String)>>>);
async fn handle(
    State(mock): State<Mock>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let path = uri
        .path()
        .trim_start_matches("/bucket")
        .trim_start_matches('/');
    assert!(headers["authorization"]
        .to_str()
        .unwrap()
        .starts_with("AWS4-HMAC-SHA256 Credential=testkey/"));
    let mut objects = mock.0.lock().unwrap();
    if path.is_empty() {
        let query = uri.query().unwrap();
        assert!(query.contains("max-keys=2"));
        let keys = objects
            .keys()
            .skip(if query.contains("continuation-token=second") {
                2
            } else {
                0
            });
        let mut xml = String::from(
            r#"<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><Name>bucket</Name>"#,
        );
        for key in keys.take(2) {
            xml.push_str(&format!("<Contents><Key>{key}</Key><LastModified>2020-01-01T00:00:00Z</LastModified><Size>3</Size></Contents>"));
        }
        if !query.contains("continuation-token=") {
            xml.push_str("<IsTruncated>true</IsTruncated><NextContinuationToken>second</NextContinuationToken>");
        }
        xml.push_str("</ListBucketResult>");
        return xml.into_response();
    }
    match method {
        Method::PUT => {
            assert_eq!(headers["if-none-match"], "*");
            if objects.contains_key(path) {
                return StatusCode::PRECONDITION_FAILED.into_response();
            }
            objects.insert(
                path.into(),
                (
                    body,
                    headers["x-amz-meta-expires-at"]
                        .to_str()
                        .unwrap()
                        .to_string(),
                ),
            );
            ([("etag", "sample")], "").into_response()
        }
        Method::GET | Method::HEAD => {
            let Some((bytes, deadline)) = objects.get(path) else {
                return StatusCode::NOT_FOUND.into_response();
            };
            let mut response = bytes.clone().into_response();
            let h = response.headers_mut();
            h.insert("etag", "sample".parse().unwrap());
            h.insert(
                "last-modified",
                chrono::Utc::now()
                    .format("%a, %d %b %Y %H:%M:%S GMT")
                    .to_string()
                    .parse()
                    .unwrap(),
            );
            h.insert("x-amz-meta-expires-at", deadline.parse().unwrap());
            response
        }
        Method::DELETE => {
            objects.remove(path);
            StatusCode::NO_CONTENT.into_response()
        }
        _ => StatusCode::BAD_REQUEST.into_response(),
    }
}

#[tokio::test]
async fn conditional_write_restart_and_expiry() {
    let mock = Mock::default();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let app = Router::new().fallback(handle).with_state(mock.clone());
    let task = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let open = || R2 {
        reads: Arc::new(tokio::sync::Semaphore::new(4)),
        bucket: AmazonS3Builder::new()
            .with_bucket_name("bucket")
            .with_region("auto")
            .with_access_key_id("testkey")
            .with_secret_access_key("testsecret")
            .with_endpoint(format!("http://{address}"))
            .with_allow_http(true)
            .with_disable_bulk_delete(true)
            .with_conditional_put(S3ConditionalPut::ETagMatch)
            .with_retry(RetryConfig {
                max_retries: 0,
                ..Default::default()
            })
            .build()
            .unwrap(),
        prefix: "cash-import/parsed/".into(),
    };
    let store = open();
    let future = LedgerTime::now().micros() + 60_000_000;
    store.put("live", vec![1, 2, 3], future).await.unwrap();
    let other = open();
    assert_eq!(
        other.put("live", vec![4], future).await.unwrap_err().code,
        "session_changed"
    );
    assert_eq!(other.get("live").await.unwrap(), [1, 2, 3]);
    assert_eq!(other.get("missing").await.unwrap_err().status, 410);
    let unrelated = "cash-import/parsed/metadata";
    mock.0.lock().unwrap().insert(
        unrelated.into(),
        (Bytes::new(), "2000-01-01T00:00:00Z".into()),
    );
    store.put("expired", vec![4, 5, 6], 1).await.unwrap();
    other.sweep(2).await.unwrap();
    assert!(mock.0.lock().unwrap().contains_key(unrelated));
    assert_eq!(store.get("expired").await.unwrap_err().status, 410);
    assert_eq!(store.get("live").await.unwrap(), [1, 2, 3]);
    other.remove("live").await;
    assert_eq!(mock.0.lock().unwrap().len(), 1);
    // 另一个服务进程只用数据库引用恢复预览。读许可覆盖解码及返回结果的持有期。
    use crate::import::{self, files::File, Outcome, Plan, PlannedRow, Staging};
    let backend = || Staging {
        r2: Some(Arc::new(open())),
        max_rows: 4,
        ..Staging::default()
    };
    let first = backend();
    let mut entry = super::super::tests::entry();
    let csv = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号
2023-01-31 18:47:09,转账,朋友,午饭,,7.4,银行卡,转账成功,wx-id,m0
2023-02-01 12:00:00,转账,朋友,餐费,收入,18,零钱,转账成功,wx-id,m1";
    let document = ft_import::csv_source::parse_bytes(csv.as_bytes()).unwrap();
    let data = Arc::get_mut(&mut entry.data).unwrap();
    data.scan =
        ft_import::funding::scan_files(std::iter::once(("file".into(), &document)), 1).unwrap();
    data.files.push(Arc::new(File {
        reference: "file".into(),
        digest: "digest".into(),
        order: import::files::FileOrder {
            modified_at_ms: Some(123),
            selection_order: Some(7),
        },
        issue: None,
        document,
    }));
    entry.expires_micros = future;
    entry.accounts = vec![Some(12)];
    let (line, identity) = entry.identified().nth(1).unwrap();
    entry.plan = Arc::new(Plan {
        preview_input_id: None,
        relations: Default::default(),
        outcomes: vec![
            Outcome::Skipped(ft_import::RowIssue::Direction),
            Outcome::Posted,
        ],
        rows: vec![PlannedRow {
            update: None,
            coverage: None,
            metadata: None,
            manual_parts: false,
            index: 1,
            identity,
            occurred_at_utc: "2023-02-01T04:00:00".into(),
            assigned: import::allocation(&entry, line).unwrap(),
        }],
    });
    let pending = first.prepare("batch".into(), entry).await.unwrap();
    let key = pending.key.clone();
    assert!(key.len() <= 128);
    let db = sqlx::SqlitePool::connect("sqlite::memory:").await.unwrap();
    first
        .publish(
            import::WorkspaceTx::Sqlite(db.begin().await.unwrap()),
            Some(pending),
            None,
        )
        .await
        .unwrap();
    drop(first);
    let next = backend();
    let mut reads = Vec::new();
    for _ in 0..4 {
        reads.push(next.get(&key).await.unwrap());
    }
    assert_eq!(
        next.get(&key).await.err().unwrap().code,
        "import_session_capacity_exceeded"
    );
    let queued = next.get(&key);
    let release = async {
        tokio::time::sleep(Duration::from_millis(10)).await;
        reads.pop();
    };
    let (result, _) = tokio::join!(queued, release);
    let restored = result.unwrap();
    assert_eq!(restored.data.files[0].order.modified_at_ms, Some(123));
    assert_eq!(restored.data.files[0].order.selection_order, Some(7));
    assert!(restored.data.files[0].document.rows[0].issue == Some(ft_import::RowIssue::Direction));
    let page = import::page(&restored, "session", "id", 0, 20).unwrap();
    assert_eq!(page.total, 1);
    assert_eq!(page.items[0]["amount"], "18");
    assert_eq!(page.items[0]["currency"], "CNY");
    drop(restored);
    assert!(next.get(&key).await.is_ok());
    task.abort();
}
