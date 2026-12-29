use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use ring::{
    aead, hmac,
    rand::{SecureRandom, SystemRandom},
};
use std::time::Duration;
fn config_error() -> FtError {
    FtError::internal("assistant_config_invalid")
}

pub struct Runtime {
    cipher: Option<aead::LessSafeKey>,
    signing: hmac::Key,
    http: reqwest::Client,
}
impl Runtime {
    pub fn from_env() -> FtResult<Self> {
        Self::new(std::env::var("FT_CONFIG_SECRET").ok().as_deref())
    }
    pub(super) fn new(secret: Option<&str>) -> FtResult<Self> {
        let cipher = secret
            .filter(|v| !v.trim().is_empty())
            .map(|v| {
                if v.chars().count() < 32 {
                    return Err(config_error());
                }
                let key = ring::digest::digest(&ring::digest::SHA256, v.as_bytes());
                aead::UnboundKey::new(&aead::AES_256_GCM, key.as_ref())
                    .map(aead::LessSafeKey::new)
                    .map_err(|_| config_error())
            })
            .transpose()?;
        let signing = hmac::Key::generate(hmac::HMAC_SHA256, &SystemRandom::new())
            .map_err(|_| config_error())?;
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .https_only(true)
            .connect_timeout(Duration::from_secs(10))
            .build()
            .map_err(|_| config_error())?;
        Ok(Self {
            cipher,
            signing,
            http,
        })
    }
    pub fn writable(&self) -> bool {
        self.cipher.is_some()
    }
    pub fn seal(&self, key: &str, secret: &str) -> FtResult<String> {
        let cipher = self
            .cipher
            .as_ref()
            .ok_or_else(|| FtError::bad_request("system_setting_secret_unavailable"))?;
        let mut nonce = [0; 12];
        SystemRandom::new()
            .fill(&mut nonce)
            .map_err(|_| config_error())?;
        let mut value = secret.as_bytes().to_vec();
        cipher
            .seal_in_place_append_tag(
                aead::Nonce::assume_unique_for_key(nonce),
                aead::Aad::from(key.as_bytes()),
                &mut value,
            )
            .map_err(|_| config_error())?;
        Ok(STANDARD.encode([nonce.as_slice(), &value].concat()))
    }
    pub fn open(&self, key: &str, value: &str) -> FtResult<String> {
        let cipher = self.cipher.as_ref().ok_or_else(unavailable)?;
        let mut bytes = STANDARD.decode(value).map_err(|_| unavailable())?;
        let (nonce, body) = bytes.split_at_mut_checked(12).ok_or_else(unavailable)?;
        let nonce = aead::Nonce::try_assume_unique_for_key(nonce).map_err(|_| unavailable())?;
        let plain = cipher
            .open_in_place(nonce, aead::Aad::from(key.as_bytes()), body)
            .map_err(|_| unavailable())?;
        String::from_utf8(plain.to_vec()).map_err(|_| unavailable())
    }
}

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Protocol {
    OpenAi,
    Anthropic,
    Gemini,
}
pub struct Assistant {
    pub(super) protocol: Protocol,
    pub(super) full: bool,
    pub(super) endpoint: reqwest::Url,
    pub(super) model: String,
    pub(super) key: String,
    pub(super) signing: hmac::Key,
    pub(super) http: reqwest::Client,
    pub(super) policy: Value,
    pub(super) output: Option<i32>,
}
pub(crate) fn address(url: &str) -> FtResult<reqwest::Url> {
    let endpoint = reqwest::Url::parse(url).map_err(|_| config_error())?;
    if url.len() > 2048
        || !url.starts_with("https://")
        || url.contains('\\')
        || url.chars().any(|c| c.is_whitespace() || c.is_control())
        || url[8..]
            .split('/')
            .next()
            .is_none_or(|s| s.is_empty() || s.contains('@'))
        || endpoint.host().is_none()
        || !endpoint.username().is_empty()
        || endpoint.password().is_some()
        || endpoint.query().is_some()
        || endpoint.fragment().is_some()
    {
        return Err(config_error());
    }
    Ok(endpoint)
}
impl Assistant {
    pub(super) async fn current(state: &AppState) -> FtResult<Arc<Self>> {
        let values = crate::admin::snapshot(state).await?;
        let runtime = &state.config.assistant;
        Self::load(runtime, |key| match key {
            "assistant.api_key" | "assistant.round_signing_key" => values.secret(runtime, key),
            _ => Ok(values.text(key).map(str::to_owned)),
        })
        .map_err(|_| unavailable())
    }
    pub(super) fn load(
        runtime: &Runtime,
        get: impl Fn(&str) -> FtResult<Option<String>>,
    ) -> FtResult<Arc<Self>> {
        let protocol = match get("assistant.protocol")?.as_deref() {
            Some("openai") => Protocol::OpenAi,
            Some("anthropic") => Protocol::Anthropic,
            Some("gemini") => Protocol::Gemini,
            _ => return Err(config_error()),
        };
        let full = get("assistant.address_full")?.as_deref() == Some("true");
        let endpoint = address(&get("assistant.address")?.ok_or_else(config_error)?)?;
        let model = get("assistant.model")?
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(config_error)?;
        let key = get("assistant.api_key")?
            .filter(|k| !k.is_empty() && k.bytes().all(|b| b.is_ascii_graphic()))
            .ok_or_else(config_error)?;
        let signing = match get("assistant.round_signing_key")? {
            Some(s) if (32..=256).contains(&s.len()) && s != key => {
                hmac::Key::new(hmac::HMAC_SHA256, s.as_bytes())
            }
            Some(_) => return Err(config_error()),
            None => runtime.signing.clone(),
        };
        let setting = |name: &str, min: i32| -> FtResult<Option<i32>> {
            get(name)?
                .map(|v| {
                    v.parse()
                        .ok()
                        .filter(|&n| n >= min)
                        .ok_or_else(config_error)
                })
                .transpose()
        };
        let window = setting("assistant.context_window_tokens", 8192)?;
        let output = setting("assistant.max_output_tokens", 1)?;
        let headroom = setting("assistant.context_headroom_tokens", 0)?.unwrap_or(65536);
        let mut policy = json!({"version":1,"skillCapability":tools::V3,"maxHistoryBytes":480*1024,"triggerTokens":null,"retainTokens":null});
        if let (Some(window), Some(output)) = (window, output) {
            let remaining = i64::from(window) - i64::from(output);
            let trigger =
                (i64::from(window) * 80 / 100).min(remaining - i64::from(headroom)) - 4096;
            let retain = remaining * 16 / 100;
            if trigger > retain {
                policy["triggerTokens"] = json!(trigger);
                policy["retainTokens"] = json!(retain);
            }
        }

        Ok(Arc::new(Self {
            protocol,
            full,
            endpoint,
            model,
            key,
            signing,
            http: runtime.http.clone(),
            policy,
            output,
        }))
    }
}
