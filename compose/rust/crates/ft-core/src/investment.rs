//! 投资流水按发生时刻、事件 ID 倒序翻页。筛选和翻页使用同一个账本版本。
pub mod holdings;
pub mod valuation;
use crate::{
    cash::{positive_integer, trim, Calendar},
    json::canonical_digest,
    FtError, FtResult, LedgerTime,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

pub const RECORD_TYPES: &[&str] = &[
    "funding",
    "trade",
    "income",
    "expense",
    "reversal",
    "subscription",
    "adjustment",
    "snapshot",
];

/// 每组首项为未指定子类型时的默认值。
pub fn subtypes(kind: &str) -> Option<&'static [&'static str]> {
    Some(match kind {
        "funding" => &["external", "subaccount"],
        "trade" => &["security", "fx", "repo"],
        "income" => &["dividend_cash", "dividend_stock", "interest", "reward"],
        "expense" => &["commission", "tax", "interest", "handling_fee", "penalty"],
        "reversal" => &[
            "expense_commission",
            "expense_tax",
            "expense_interest",
            "expense_handling_fee",
            "expense_penalty",
            "funding_withdrawal",
        ],
        "subscription" => &["ipo_debit", "ipo_refund"],
        "adjustment" => &["manual", "fx_net", "unclassified"],
        "snapshot" => &["cash", "position"],
        _ => return None,
    })
}

#[derive(Default, Deserialize)]
pub struct Inputs {
    pub date_from: Option<String>,
    pub date_to: Option<String>,
    pub timezone: Option<String>,
    pub account_id: Option<String>,
    pub record_type: Option<String>,
    pub ticker: Option<String>,
    pub limit: Option<String>,
    pub cursor: Option<String>,
}

#[derive(Serialize)]
pub struct Filters {
    pub date_from: Option<String>,
    pub date_to: Option<String>,
    pub timezone: String,
    pub account_id: Option<String>,
    pub record_type: Option<String>,
    pub ticker: Option<String>,
}

pub struct Event<'a> {
    pub id: i64,
    pub occurred: LedgerTime,
    pub account_id: i64,
    pub account_type: &'a str,
    pub record_type: &'a str,
    pub from_ticker: &'a str,
    pub to_ticker: &'a str,
}

pub struct Selection {
    pub ids: Vec<i64>,
    pub filters: Filters,
    pub page_size: usize,
    pub next_cursor: Option<String>,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Cursor {
    scope: String,
    version: i64,
    micros: i64,
    id: i64,
}

type Position = (i64, i64);

pub struct Page {
    filters: Filters,
    scope: String,
    version: i64,
    start: Option<LedgerTime>,
    end: Option<LedgerTime>,
    account_id: Option<i64>,
    before: Option<Position>,
    limit: usize,
    positions: BTreeSet<Position>,
}

fn invalid() -> FtError {
    FtError::bad_request("invalid_filter")
}

fn nonempty(value: Option<String>) -> Option<String> {
    value.filter(|s| !s.is_empty())
}

impl Cursor {
    fn decode(text: &str, scope: &str, version: i64) -> FtResult<Position> {
        let bad = || FtError::bad_request("invalid_cursor");
        if text.len() > 512 {
            return Err(bad());
        }
        let data = URL_SAFE_NO_PAD.decode(text).map_err(|_| bad())?;
        if data.iter().find(|c| !c.is_ascii_whitespace()) != Some(&b'{') {
            return Err(bad());
        }
        let cursor: Self = serde_json::from_slice(&data).map_err(|_| bad())?;
        if cursor.scope != scope
            || cursor.id <= 0
            || cursor.version < 0
            || !LedgerTime::from_micros(cursor.micros)
                .is_ok_and(|at| (1..=9999).contains(&chrono::Datelike::year(&at.utc())))
        {
            return Err(bad());
        }
        if cursor.version != version {
            return Err(FtError::conflict("investment.updated"));
        }
        Ok((cursor.micros, cursor.id))
    }

    fn encode(&self) -> FtResult<String> {
        let bytes =
            serde_json::to_vec(self).map_err(|_| FtError::internal("cursor_encode_failed"))?;
        Ok(URL_SAFE_NO_PAD.encode(bytes))
    }
}

impl Inputs {
    pub fn start(self, workspace: &str, version: i64) -> FtResult<Page> {
        let limit = match self.limit {
            Some(s) => positive_integer(&s)?
                .parse::<usize>()
                .map_err(|_| invalid())?,
            None => 50,
        };
        if !(1..=50).contains(&limit) {
            return Err(invalid());
        }
        let zone = trim(
            self.timezone
                .as_deref()
                .filter(|s| !s.is_empty())
                .unwrap_or("UTC"),
        );
        if zone.is_empty() {
            return Err(invalid());
        }
        let calendar = Calendar::new(
            nonempty(self.date_from).as_deref(),
            nonempty(self.date_to).as_deref(),
            Some(if zone == "Factory" { "UTC" } else { zone }),
        )?;
        let account_id = nonempty(self.account_id)
            .map(|raw| {
                positive_integer(&raw)?
                    .parse::<i64>()
                    .map_err(|_| invalid())
            })
            .transpose()?;
        let record_type = nonempty(self.record_type);
        if record_type
            .as_deref()
            .is_some_and(|ty| !RECORD_TYPES.contains(&ty))
        {
            return Err(invalid());
        }
        let ticker = nonempty(self.ticker)
            .map(|raw| {
                let text = trim(&raw);
                if text.is_empty() || text.chars().count() > 64 {
                    return Err(invalid());
                }
                Ok(text.to_lowercase())
            })
            .transpose()?;
        let filters = Filters {
            account_id: account_id.map(|v| v.to_string()),
            date_from: calendar.first.map(|v| v.to_string()),
            date_to: calendar.last.map(|v| v.to_string()),
            timezone: zone.to_owned(),
            record_type,
            ticker,
        };
        let scope = canonical_digest(&serde_json::json!([
            "investment-events-v1",
            workspace,
            filters
        ]));
        let before = nonempty(self.cursor)
            .map(|c| Cursor::decode(&c, &scope, version))
            .transpose()?;
        Ok(Page {
            filters,
            scope,
            version,
            start: calendar.start,
            end: calendar.end,
            account_id,
            before,
            limit,
            positions: BTreeSet::new(),
        })
    }
}

impl Page {
    /// 逐条读取轻量索引字段，只为选中的事件加载详情。
    pub fn consider(&mut self, event: Event<'_>) {
        let position = (event.occurred.micros(), event.id);
        if !matches!(event.account_type, "security" | "crypto")
            || self.before.is_some_and(|p| position >= p)
            || self.account_id.is_some_and(|id| id != event.account_id)
            || self.start.is_some_and(|at| event.occurred < at)
            || self.end.is_some_and(|at| event.occurred >= at)
            || self
                .filters
                .record_type
                .as_deref()
                .is_some_and(|ty| ty != event.record_type)
            || self.filters.ticker.as_ref().is_some_and(|s| {
                ![event.from_ticker, event.to_ticker]
                    .iter()
                    .any(|t| t.to_lowercase().contains(s))
            })
        {
            return;
        }
        self.positions.insert(position);
        if self.positions.len() > self.limit + 1 {
            self.positions.pop_first();
        }
    }

    pub fn finish(mut self) -> FtResult<Selection> {
        let next_cursor = if self.positions.len() > self.limit {
            self.positions.pop_first();
            let &(micros, id) = self
                .positions
                .first()
                .ok_or_else(|| FtError::internal("cursor_encode_failed"))?;
            Some(
                Cursor {
                    scope: self.scope,
                    version: self.version,
                    micros,
                    id,
                }
                .encode()?,
            )
        } else {
            None
        };
        Ok(Selection {
            ids: self.positions.into_iter().rev().map(|(_, id)| id).collect(),
            filters: self.filters,
            page_size: self.limit,
            next_cursor,
        })
    }
}
