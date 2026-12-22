use crate::{ParsedDocument, SourceType};
use chrono::NaiveDate;
use ft_core::time::LedgerTime;
use serde::{Deserialize, Serialize};

/// 建行全量导出的本地自然日范围转为 UTC，结束时间不含在内。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Coverage {
    pub start: String,
    pub end: String,
}

fn date(value: &str) -> Option<NaiveDate> {
    let fmt = match value.len() {
        8 => "%Y%m%d",
        10 => "%Y-%m-%d",
        _ => return None,
    };
    NaiveDate::parse_from_str(value, fmt).ok()
}

fn single<'a>(mut values: impl Iterator<Item = &'a str>) -> Option<&'a str> {
    let first = values.next()?;
    values.all(|value| value == first).then_some(first)
}

pub(crate) fn verify(doc: &mut ParsedDocument, header: &[Vec<String>]) {
    if doc.source_type != Some(SourceType::CcbDebit) {
        return;
    }
    let cells = header.iter().flatten().map(|s| s.trim().trim_matches('"'));
    let declaration = regex_lite::Regex::new(
        r"(?:^|\s)(卡号/账号|卡号|账号|账户号码|起始日期|结束日期)\s*[:：]\s*(\S*)",
    )
    .unwrap();
    let fields: Vec<_> = cells
        .clone()
        .flat_map(|s| declaration.captures_iter(s))
        .map(|c| (c.get(1).unwrap().as_str(), c.get(2).unwrap().as_str()))
        .collect();
    let owners = fields
        .iter()
        .filter(|(k, _)| matches!(*k, "卡号/账号" | "卡号" | "账号" | "账户号码"))
        .map(|(_, v)| *v)
        .filter(|s| !s.is_empty());
    if fields.iter().any(|(k, _)| *k == "卡号/账号") {
        doc.owner = single(
            owners.chain(
                doc.owner
                    .as_deref()
                    .filter(|s| crate::funding::card_number(s).is_some()),
            ),
        )
        .map(str::to_owned);
    }
    let Some(owner) = doc.owner.as_deref().and_then(crate::funding::card_number) else {
        return;
    };
    if owner.contains('*') || doc.rows.is_empty() || !doc.warnings.is_empty() {
        return;
    }
    // 不认识的声明可能改变导出范围，不能将其认证为全量导出。
    if cells.clone().any(|cell| {
        if cell.split_whitespace().collect::<String>() == "中国建设银行个人活期账户全部交易明细"
        {
            return false;
        }
        !declaration.replace_all(cell, "").trim().is_empty()
    }) {
        return;
    }
    let titles = cells
        .map(|s| s.split_whitespace().collect::<String>())
        .filter(|s| s.starts_with("中国建设银行") && s.ends_with("交易明细"))
        .collect::<Vec<_>>();
    if single(titles.iter().map(String::as_str)) != Some("中国建设银行个人活期账户全部交易明细")
    {
        return;
    }
    let declared =
        |label: &str| single(fields.iter().filter(|(k, _)| *k == label).map(|(_, v)| *v));
    if declared("卡号/账号") != Some(owner.as_str()) {
        return;
    }
    let (Some(start), Some(end)) = (
        declared("起始日期").and_then(date),
        declared("结束日期")
            .and_then(date)
            .and_then(|d| d.succ_opt()),
    ) else {
        return;
    };
    for (index, row) in doc.rows.iter().enumerate() {
        if row.skip_reason().is_some() {
            return;
        }
        let Some(day) = row.occurred_at.get(..10).and_then(date) else {
            return;
        };
        if !(start..end).contains(&day) {
            return;
        }
        let Some(fields) = row
            .original
            .json()
            .ok()
            .and_then(|s| serde_json::from_str::<serde_json::Value>(s).ok())
        else {
            return;
        };
        if fields["序号"].as_str().map(str::trim) != Some((index + 1).to_string().as_str()) {
            return;
        }
    }
    let utc = |day| {
        LedgerTime::local_wall_clock_to_utc(&format!("{day} 00:00:00"))
            .and_then(|s| LedgerTime::parse_stored_text(&s).ok())
            .map(|d| d.wire_text())
    };
    if let (Some(start), Some(end)) = (utc(start), utc(end)) {
        doc.coverage = Some(Coverage { start, end })
    }
}

#[cfg(test)]
mod tests {
    use crate::csv_source::parse;
    #[test]
    fn requires_full_title_owner_dates_and_all_rows() {
        let raw="中国建设银行个人活期账户全部交易明细\n卡号/账号：6222000198765555 起始日期：20260101 结束日期：20260131\n序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名\n1,消费,人民币,钞,20260101,-28,,茶馆,123/茶馆\n2,消费,人民币,钞,20260131,-28,,茶馆,123/茶馆";
        let doc = parse(raw).unwrap();
        assert!(doc.coverage.is_some());
        assert_eq!(doc.owner.as_deref(), Some("6222000198765555"));
        for (from, to) in [
            ("全部", "支出"),
            ("卡号/账号", "交易类型：支出\n卡号/账号"),
            ("卡号/账号", "筛选条件：仅支出\n卡号/账号"),
            ("20260131\n", "20260130\n"),
            ("2,消费", "3,消费"),
            ("20260101 ", "20260101 起始日期：20251231 "),
            ("622200019876", "622200******"),
            ("20260131,-28", "20260131,无效"),
            ("20260101 ", "20260230 "),
            ("起始日期：", ""),
        ] {
            assert!(
                parse(&raw.replace(from, to)).unwrap().coverage.is_none(),
                "{from}"
            );
        }
    }
}
