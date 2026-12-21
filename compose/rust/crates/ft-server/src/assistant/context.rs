use super::*;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD as B64, Engine};
use chrono::{DateTime, Utc};
use chrono_tz::Tz;
use ring::hmac;
use sha2::{Digest, Sha256};

fn invalid_token() -> FtError {
    FtError::bad_request("assistant_round_context_invalid")
}

fn language(value: &str) -> Option<String> {
    let mut parts = value.split('-');
    let first = parts.next()?;
    if !(2..=8).contains(&first.len())
        || !first.bytes().all(|b| b.is_ascii_alphabetic())
        || first.eq_ignore_ascii_case("und")
    {
        return None;
    }
    let mut tag = first.to_ascii_lowercase();
    for (i, p) in parts.enumerate() {
        if i >= 7 || !(1..=8).contains(&p.len()) || !p.bytes().all(|b| b.is_ascii_alphanumeric()) {
            return None;
        }
        tag.push('-');
        match p.len() {
            2 => tag.push_str(&p.to_ascii_uppercase()),
            4 => {
                tag.push_str(&p[..1].to_ascii_uppercase());
                tag.push_str(&p[1..].to_ascii_lowercase());
            }
            _ => tag.push_str(&p.to_ascii_lowercase()),
        }
    }
    Some(tag)
}

pub(super) fn resolve(
    key: &hmac::Key,
    device: &Value,
    user: &str,
    workspace: &str,
    question: Option<&str>,
    now: DateTime<Utc>,
) -> FtResult<(String, Option<String>)> {
    request::keys(
        device,
        &["language_tag", "time_zone_id", "round_token", "round_id"],
    )?;
    let text = |field: &str, limit: usize| {
        device
            .get(field)
            .map(|v| v.as_str().filter(|s| s.len() <= limit).ok_or_else(invalid))
            .transpose()
    };
    let lang = text("language_tag", 72)?
        .and_then(language)
        .unwrap_or_default();
    let zone = text("time_zone_id", 128)?.and_then(|s| s.parse::<Tz>().ok());
    let token = text("round_token", 96)?;
    let id = text("round_id", 64)?;
    if id.is_some_and(|s| {
        s.len() < 16
            || !s
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    }) {
        return Err(invalid());
    }
    let mut prompt = String::new();
    if !lang.is_empty() {
        prompt.push_str(&format!(" The app language is {lang}. Use it by default for replies and generated files. Follow explicit language requests."))
    }
    let mut reference = now;
    let signed = if let (Some(tz), Some(id), Some(question)) = (zone, id, question) {
        let seconds = if let Some(value) = token {
            let (stamp, _) = value.split_once('.').ok_or_else(invalid_token)?;
            let seconds = stamp.parse::<i64>().map_err(|_| invalid_token())?;
            if seconds.to_string() != stamp || seconds > now.timestamp() {
                return Err(invalid_token());
            }
            reference = DateTime::from_timestamp(seconds, 0).ok_or_else(invalid_token)?;
            seconds
        } else {
            now.timestamp()
        };
        let digest = format!("{:x}", Sha256::digest(question.as_bytes()));
        let data = [
            "ledger-assistant-round-v1",
            &seconds.to_string(),
            user,
            workspace,
            tz.name(),
            &lang,
            id,
            &digest,
        ]
        .join("\0");
        if let Some(token) = token {
            let raw = B64
                .decode(token.split_once('.').ok_or_else(invalid_token)?.1)
                .map_err(|_| invalid_token())?;
            hmac::verify(key, data.as_bytes(), &raw).map_err(|_| invalid_token())?;
        }
        Some(format!(
            "{seconds}.{}",
            B64.encode(hmac::sign(key, data.as_bytes()).as_ref())
        ))
    } else if token.is_some() {
        return Err(invalid_token());
    } else {
        None
    };
    if let Some(zone) = zone {
        let date = reference.with_timezone(&zone).date_naive();
        prompt.push_str(&format!(" The current device time zone is {zone} and the local date for this round is {date}. Interpret relative dates and query date bounds in this zone by default. If the user specifies a different zone, use it instead."));
    }
    Ok((prompt, signed))
}
