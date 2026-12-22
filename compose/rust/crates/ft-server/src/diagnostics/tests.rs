use super::*;
use axum::{
    middleware,
    routing::{get, post},
    Router,
};
use serde_json::Value;
use tokio::{net::TcpListener, sync::mpsc};

// 独立进程验证全局钩子及标准错误，不影响同一测试程序中的其他用例。
#[test]
fn http_failure_is_redacted() {
    if std::env::var_os("FT_TEST_PANIC_CHILD").is_some() {
        tokio::runtime::Runtime::new()
            .unwrap()
            .block_on(check_failure());
        return;
    }
    let output = std::process::Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "diagnostics::tests::http_failure_is_redacted",
            "--nocapture",
        ])
        .env("FT_TEST_PANIC_CHILD", "1")
        .output()
        .unwrap();
    let logs = format!(
        "{}{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    assert!(output.status.success());
    assert!(!logs.contains("secret"));
    assert!(
        logs.contains("http_failure")
            && logs.contains("http_request")
            && logs.contains("/ledger/{id}")
    );
    let id = logs
        .split("checked_id=")
        .nth(1)
        .unwrap()
        .lines()
        .next()
        .unwrap();
    assert_eq!(logs.matches(&format!("request_id={id}")).count(), 2);
}

async fn check_failure() {
    tracing_subscriber::fmt().with_ansi(false).init();
    install_panic_hook();
    let receiver = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = receiver.local_addr().unwrap().port();
    let (sender, mut received) = mpsc::channel(1);
    let sink = Router::new().route(
        "/api/1/envelope/",
        post(move |body: String| async move {
            sender.send(body).await.unwrap();
        }),
    );
    tokio::spawn(async move { axum::serve(receiver, sink).await.unwrap() });
    let config = Diagnostics {
        release: Some("a".repeat(40)),
        reporter: sentry::Reporter::start(&format!("http://key@127.0.0.1:{port}/1")),
    };
    let app = Router::new()
        .route(
            "/ledger/{id}",
            get(|| async {
                panic!("secret panic text");
            }),
        )
        .route(
            "/blocking",
            get(|| async {
                let _ = crate::diagnostics::blocking(|| panic!("secret password task")).await;
                axum::http::StatusCode::SERVICE_UNAVAILABLE
            }),
        )
        .route(
            "/preview",
            get(|| async {
                let _ = run_task(async {
                    let _ = blocking(|| panic!("secret import task")).await;
                })
                .await;
                axum::http::StatusCode::SERVICE_UNAVAILABLE
            }),
        )
        .layer(middleware::from_fn(recover))
        .layer(crate::cors(&[axum::http::HeaderValue::from_static(
            "http://localhost:8081",
        )]))
        .layer(middleware::from_fn_with_state(config, observe));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    for path in ["ledger/secret?secret=1", "blocking", "preview"] {
        let res = reqwest::Client::new()
            .get(format!("http://{addr}/{path}"))
            .header("Origin", "http://localhost:8081")
            .bearer_auth("secret")
            .send()
            .await
            .unwrap();
        assert_eq!(res.status(), 500);
        let id = res.headers()[REQUEST_ID].to_str().unwrap().to_owned();
        assert!(res.headers()["access-control-expose-headers"]
            .to_str()
            .unwrap()
            .contains("x-request-id"));
        let body = res.json::<Value>().await.unwrap();
        assert_eq!(body["error"]["code"], "internal_error");
        assert!(!body.to_string().contains("secret"));
        let envelope = tokio::time::timeout(std::time::Duration::from_secs(5), received.recv())
            .await
            .unwrap()
            .unwrap();
        assert!(!envelope.contains("secret"));
        let event: Value = serde_json::from_str(envelope.lines().nth(2).unwrap()).unwrap();
        assert_eq!(event["tags"]["request_id"], id);
        assert_eq!(event["release"], "a".repeat(40));
        let frames = event["extra"]["frames"].as_str().unwrap();
        assert!(frames.contains("ft_server") && frames.len() <= 16 * 163);
        println!("checked_id={id}");
    }
}
