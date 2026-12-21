use reqwest::{redirect::Policy, Client, Url};
use serde_json::{json, Value};
use std::time::Duration;
use tokio::sync::mpsc;

#[derive(Clone)]
pub(super) struct Reporter(mpsc::Sender<Value>);

fn endpoint(dsn: &str) -> Option<(Url, String)> {
    let mut url = Url::parse(dsn).ok()?;
    if !(url.scheme() == "https" || url.scheme() == "http" && url.host_str() == Some("127.0.0.1"))
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return None;
    }
    let key = url.username().to_owned();
    let (base, project) = url.path().trim_end_matches('/').rsplit_once('/')?;
    if key.is_empty()
        || !key.bytes().all(|b| b.is_ascii_alphanumeric())
        || project.is_empty()
        || !project.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    let path = format!("{base}/api/{project}/envelope/");
    url.set_username("").ok()?;
    url.set_path(&path);
    Some((url, format!("Sentry sentry_version=7, sentry_key={key}")))
}

impl Reporter {
    pub(super) fn start(dsn: &str) -> Option<Self> {
        let (url, auth) = endpoint(dsn)?;
        let client = Client::builder()
            .timeout(Duration::from_secs(3))
            .redirect(Policy::none())
            .build()
            .ok()?;
        let (sender, mut receiver) = mpsc::channel::<Value>(16);
        tokio::spawn(async move {
            while let Some(event) = receiver.recv().await {
                let header = json!({"event_id":event["event_id"]});
                let item = json!({"type":"event"});
                let body = format!("{header}\n{item}\n{event}\n");
                let _ = client
                    .post(url.clone())
                    .header("Content-Type", "application/x-sentry-envelope")
                    .header("X-Sentry-Auth", &auth)
                    .body(body)
                    .send()
                    .await;
            }
        });
        Some(Self(sender))
    }

    pub(super) fn send(&self, event: Value) {
        let _ = self.0.try_send(event);
    }
}

#[cfg(test)]
#[test]
fn accepts_only_project_dsn() {
    let (url, _) = endpoint("https://key@metrics.invalid/prefix/42").unwrap();
    assert_eq!(
        url.as_str(),
        "https://metrics.invalid/prefix/api/42/envelope/"
    );
    assert!(endpoint("http://key@metrics.invalid/1").is_none());
    assert!(endpoint("https://key:secret@metrics.invalid/1").is_none());
    assert!(endpoint("https://metrics.invalid/1").is_none());
    assert!(endpoint("").is_none());
}
