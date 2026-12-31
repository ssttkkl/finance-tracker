use super::{Monthly, Row, Totals};
use crate::{json::canonical_digest, FtError, FtResult, LedgerTime};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use jiff::tz::TimeZone as Tz;
use serde::{Deserialize, Serialize};
use std::{cmp::Reverse, collections::BTreeMap};

const RULES: &str = "cash-rules-v2";
const PROJECTION_RULES: &str = "cash-projection-v4";

pub struct Scope {
    workspace: String,
    version: i64,
    zone: Tz,
    filters: String,
}

pub struct PageRequest {
    pub limit: i32,
    pub start_index: Option<i32>,
    pub expected_snapshot: Option<String>,
    pub cursor: Option<String>,
}

impl Default for PageRequest {
    fn default() -> Self {
        Self {
            limit: 20,
            start_index: None,
            expected_snapshot: None,
            cursor: None,
        }
    }
}

pub struct Entry<'a> {
    pub id: &'a str,
    pub sort_at: LedgerTime,
    /// 缺少发生时间的流水没有可比较日期，固定排在列表最前。
    pub missing_time: bool,
    pub row: Row<'a>,
}

impl Entry<'_> {
    fn key(&self) -> (u8, i64, &str) {
        (u8::from(self.missing_time), self.sort_at.micros(), self.id)
    }
}

pub struct Selection {
    pub snapshot: Option<String>,
    pub indices: Vec<usize>,
    pub totals: Totals,
    pub next: Option<String>,
    pub before: Option<usize>,
    pub after: Option<usize>,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Cursor {
    workspace: String,
    version: i64,
    rules: String,
    projection_rules: String,
    filters: String,
    sort_micros: i64,
    id: String,
    #[serde(default)]
    missing_time: bool,
}

fn invalid_cursor() -> FtError {
    FtError::bad_request("invalid_cursor")
}
fn stale() -> FtError {
    FtError::conflict("read_snapshot_changed")
}

impl Scope {
    pub fn new(
        workspace: &str,
        version: i64,
        zone: Tz,
        filters: &BTreeMap<String, Option<String>>,
    ) -> Self {
        Self {
            workspace: workspace.to_owned(),
            version,
            filters: canonical_digest(&serde_json::json!([
                zone.iana_name(),
                zone.to_fixed_offset().ok().map(|v| v.seconds()),
                filters
            ])),
            zone,
        }
    }

    fn snapshot(&self, rules: &str, projection_rules: &str) -> String {
        canonical_digest(&serde_json::json!([
            self.workspace,
            self.version,
            rules,
            projection_rules,
            self.filters
        ]))
    }

    fn encode(&self, entry: &Entry<'_>) -> FtResult<String> {
        let cursor = Cursor {
            workspace: self.workspace.clone(),
            version: self.version,
            rules: RULES.into(),
            projection_rules: PROJECTION_RULES.into(),
            filters: self.filters.clone(),
            sort_micros: entry.sort_at.micros(),
            id: entry.id.to_owned(),
            missing_time: entry.missing_time,
        };
        Ok(URL_SAFE_NO_PAD.encode(
            serde_json::to_vec(&cursor).map_err(|_| FtError::internal("cursor_encode_failed"))?,
        ))
    }

    fn decode(&self, raw: &str) -> FtResult<Cursor> {
        let bytes = URL_SAFE_NO_PAD.decode(raw).map_err(|_| invalid_cursor())?;
        let c: Cursor = serde_json::from_slice(&bytes).map_err(|_| invalid_cursor())?;
        if c.workspace != self.workspace
            || c.filters != self.filters
            || c.version < 0
            || c.id.is_empty()
            || c.rules.is_empty()
            || c.projection_rules.is_empty()
            || LedgerTime::from_micros(c.sort_micros).is_err()
        {
            return Err(invalid_cursor());
        }
        if c.version != self.version || c.rules != RULES || c.projection_rules != PROJECTION_RULES {
            return Err(stale());
        }
        Ok(c)
    }

    /// 读取流水前检查查询范围和分页标识。
    pub fn validate(&self, req: &PageRequest) -> FtResult<()> {
        self.position(req).map(|_| ())
    }

    fn position(&self, req: &PageRequest) -> FtResult<(Option<String>, Option<Cursor>)> {
        if !(1..=50).contains(&req.limit) {
            return Err(FtError::bad_request("invalid_filter"));
        }
        if req
            .start_index
            .is_some_and(|i| i < 0 || req.cursor.is_some())
            || req
                .expected_snapshot
                .as_ref()
                .is_some_and(|v| v.is_empty() || req.start_index.is_none())
        {
            return Err(invalid_cursor());
        }
        let snapshot = req
            .start_index
            .map(|_| self.snapshot(RULES, PROJECTION_RULES));
        if req.expected_snapshot.is_some() && req.expected_snapshot != snapshot {
            return Err(stale());
        }
        let cursor = req
            .cursor
            .as_deref()
            .filter(|s| !s.is_empty())
            .map(|s| self.decode(s))
            .transpose()?;
        Ok((snapshot, cursor))
    }

    /// 输入为同一版本下全部匹配项，返回原切片下标，渲染仅需访问当前页。
    pub fn select(&self, entries: &[Entry<'_>], req: &PageRequest) -> FtResult<Selection> {
        let (snapshot, cursor) = self.position(req)?;
        let mut order: Vec<_> = (0..entries.len()).collect();
        order.sort_unstable_by_key(|&i| Reverse(entries[i].key()));
        let totals = if req.expected_snapshot.is_none() {
            let mut monthly = Monthly::new(self.zone.clone());
            for &i in &order {
                monthly.add(&entries[i].row)?;
            }
            let mut totals = monthly.finish();
            if req.start_index.is_none() {
                totals.positions.clear();
            }
            totals
        } else {
            Totals {
                total: entries.len(),
                pending: entries.iter().filter(|e| e.row.attention > 0).count(),
                summaries: Vec::new(),
                positions: Vec::new(),
            }
        };
        let start = if let Some(c) = cursor {
            order.partition_point(|&i| {
                entries[i].key() >= (u8::from(c.missing_time), c.sort_micros, c.id.as_str())
            })
        } else {
            (req.start_index.unwrap_or_default() as usize).min(order.len())
        };
        let end = (start + req.limit as usize).min(order.len());
        let next = if req.start_index.is_none() && end < order.len() {
            Some(self.encode(&entries[order[end - 1]])?)
        } else {
            None
        };
        Ok(Selection {
            snapshot,
            indices: order[start..end].to_vec(),
            totals,
            next,
            before: req.start_index.map(|_| start),
            after: req.start_index.map(|_| order.len() - end),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cursor_rejects_previous_projection_without_writes() {
        let scope = Scope::new("w", 1, Tz::UTC, &BTreeMap::new());
        let previous = Cursor {
            workspace: scope.workspace.clone(),
            version: scope.version,
            rules: RULES.into(),
            projection_rules: "cash-projection-v3".into(),
            filters: scope.filters.clone(),
            sort_micros: 1,
            id: "cash:1".into(),
            missing_time: false,
        };
        let request = PageRequest {
            cursor: Some(URL_SAFE_NO_PAD.encode(serde_json::to_vec(&previous).unwrap())),
            ..Default::default()
        };
        assert_eq!(
            scope.validate(&request).unwrap_err().code,
            "read_snapshot_changed"
        );
    }

    #[test]
    fn offset_rejects_rule_changes_without_writes() {
        let scope = Scope::new("w", 1, jiff::tz::TimeZone::UTC, &BTreeMap::new());
        for previous in [
            scope.snapshot("old", PROJECTION_RULES),
            scope.snapshot(RULES, "cash-projection-v3"),
        ] {
            let request = PageRequest {
                start_index: Some(1),
                expected_snapshot: Some(previous),
                ..Default::default()
            };
            assert_eq!(
                scope.select(&[], &request).err().unwrap().code,
                "read_snapshot_changed"
            );
        }
    }
}
