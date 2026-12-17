use std::sync::{Arc, Mutex};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
};

pub(crate) struct Server {
    pub endpoint: String,
    pub requests: Arc<Mutex<Vec<String>>>,
    task: tokio::task::JoinHandle<()>,
}
impl Drop for Server {
    fn drop(&mut self) {
        self.task.abort()
    }
}

pub(crate) async fn mock(responses: Vec<String>) -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}", listener.local_addr().unwrap());
    let requests = Arc::new(Mutex::new(vec![]));
    let log = Arc::clone(&requests);
    let task = tokio::spawn(async move {
        let mut responses = responses.into_iter();
        loop {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut request = Vec::new();
            while !request.ends_with(b"\r\n\r\n") {
                let Ok(byte) = stream.read_u8().await else {
                    break;
                };
                request.push(byte);
            }
            log.lock()
                .unwrap()
                .push(String::from_utf8(request).unwrap());
            let response = responses
                .next()
                .unwrap_or_else(|| "429 Slow Down\r\n\r\n".into());
            if response == "disconnect" {
                continue;
            }
            if response == "slow" {
                let mut buf = [0; 1];
                assert_eq!(stream.read(&mut buf).await.unwrap(), 0);
                continue;
            }
            let _ = stream
                .write_all(format!("HTTP/1.1 {response}").as_bytes())
                .await;
        }
    });
    Server {
        endpoint,
        requests,
        task,
    }
}
pub(crate) fn ok(body: &str) -> String {
    format!("200 OK\r\nConnection: close\r\n\r\n{body}")
}
