use super::*;
use ring::{
    hmac,
    rand::{SecureRandom, SystemRandom},
};
use std::time::Duration;

pub struct Assistant {
    pub(super) endpoint: reqwest::Url,
    pub(super) model: String,
    pub(super) key: String,
    pub(super) signing: hmac::Key,
    pub(super) http: reqwest::Client,
    pub(super) policy: Value,
    pub(super) output: Option<i32>,
}

fn config_error() -> FtError {
    FtError::internal("assistant_config_invalid")
}

impl Assistant {
    pub fn from_env() -> FtResult<Option<Arc<Self>>> {
        Self::load(|key| match std::env::var(key) {
            Ok(v) => Ok(Some(v)),
            Err(std::env::VarError::NotPresent) => Ok(None),
            Err(_) => Err(config_error()),
        })
    }

    pub(super) fn load(
        get: impl Fn(&str) -> FtResult<Option<String>>,
    ) -> FtResult<Option<Arc<Self>>> {
        let url = get("FT_ASSISTANT_COMPLETIONS_URL")?;
        let model = get("FT_ASSISTANT_MODEL")?;
        let key = get("FT_ASSISTANT_API_KEY")?;
        if url.is_none() && model.is_none() && key.is_none() {
            return Ok(None);
        }
        let url = url.ok_or_else(config_error)?;
        let endpoint = reqwest::Url::parse(&url).map_err(|_| config_error())?;
        let model = model
            .filter(|m| !m.trim().is_empty())
            .ok_or_else(config_error)?;
        let key = key
            .filter(|k| !k.is_empty() && k.bytes().all(|b| b.is_ascii_graphic()))
            .ok_or_else(config_error)?;
        if !url.starts_with("https://")
            || url.contains(['\\', ' '])
            || url.chars().any(char::is_control)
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
        let signing = match get("FT_ASSISTANT_ROUND_SIGNING_KEY")? {
            Some(s) if (32..=256).contains(&s.chars().count()) && s != key => {
                hmac::Key::new(hmac::HMAC_SHA256, s.as_bytes())
            }
            Some(_) => return Err(config_error()),
            None => {
                let mut bytes = [0; 32];
                SystemRandom::new()
                    .fill(&mut bytes)
                    .map_err(|_| config_error())?;
                hmac::Key::new(hmac::HMAC_SHA256, &bytes)
            }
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
        let window = setting("FT_ASSISTANT_CONTEXT_WINDOW_TOKENS", 8192)?;
        let output = setting("FT_ASSISTANT_MAX_OUTPUT_TOKENS", 1)?;
        let headroom = setting("FT_ASSISTANT_CONTEXT_HEADROOM_TOKENS", 0)?.unwrap_or(65536);
        let mut policy = json!({"version":1,"skillCapability":tools::V3,"maxHistoryBytes":480*1024,"triggerTokens":null,"retainTokens":null});
        if let Some(window) = window {
            let remaining = i64::from(window) - i64::from(output.ok_or_else(config_error)?);
            let trigger =
                (i64::from(window) * 80 / 100).min(remaining - i64::from(headroom)) - 4096;
            let retain = remaining * 16 / 100;
            if trigger <= retain {
                return Err(config_error());
            }
            policy["triggerTokens"] = json!(trigger);
            policy["retainTokens"] = json!(retain);
        }
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .https_only(true)
            .connect_timeout(Duration::from_secs(10))
            .build()
            .map_err(|_| config_error())?;
        Ok(Some(Arc::new(Self {
            endpoint,
            model,
            key,
            signing,
            http,
            policy,
            output,
        })))
    }
}
