//! 表格列对位：CSV 与 XLSX 共用同一套表头定位与列匹配逻辑。

use crate::{parse_amount, OriginalRow, ParsedRow, RowIssue, SourceType};
use ft_core::{FtError, FtResult};

pub(crate) struct SourceTable<'a> {
    header: &'a [String],
    source: SourceType,
    columns: Columns,
    order: Option<usize>,
    currency: Option<usize>,
    remaining: u64,
}

impl<'a> SourceTable<'a> {
    pub fn new(header: &'a [String], source: SourceType, columns: Columns) -> FtResult<Self> {
        let mut keys = std::collections::HashSet::new();
        if header.iter().any(|name| !keys.insert(name)) {
            return Err(FtError::bad_request("import_parse_failed"));
        }
        let order = match source {
            SourceType::Alipay => Some("交易订单号"),
            SourceType::Wechat => Some("交易单号"),
            _ => None,
        };
        let order = match order {
            Some(name) => Some(
                header
                    .iter()
                    .position(|cell| cell == name)
                    .ok_or_else(|| FtError::bad_request("import_parse_failed"))?,
            ),
            // 银行沿用原列匹配，建行的文件内序号不能作为跨文件身份。
            None => column(
                header,
                &[
                    "交易单号",
                    "交易订单号",
                    "商家订单号",
                    "商户单号",
                    "交易流水号",
                    "流水号",
                ],
            ),
        };
        Ok(Self {
            header,
            source,
            columns,
            order,
            currency: match source {
                SourceType::IcbcCredit => Some(
                    exact_column(header, "入账币种")
                        .ok_or_else(|| FtError::bad_request("import_parse_failed"))?,
                ),
                SourceType::CcbDebit => header.iter().position(|s| s == "币别"),
                SourceType::IcbcDebit => header.iter().position(|s| s == "币种"),
                _ => None,
            },
            remaining: crate::xlsx_source::MAX_UNCOMPRESSED_BYTES,
        })
    }

    pub fn push(
        &mut self,
        document: &mut crate::ParsedDocument,
        line: usize,
        row: &[String],
        first_column: usize,
    ) -> FtResult<()> {
        if row.iter().all(|cell| ft_core::cash::trim(cell).is_empty()) {
            return Ok(());
        }
        let (leading, cells) = row.split_at(first_column.min(row.len()));
        let row = if leading.iter().any(|cell| !cell.is_empty()) {
            ParsedRow::rejected(line, RowIssue::Structure)
        } else {
            self.parse_row(line, cells)
                .unwrap_or_else(|issue| ParsedRow::rejected(line, issue))
        };
        document.rows.push(self.capture(row, cells)?);
        Ok(())
    }

    fn parse_row(&self, line: usize, cells: &[String]) -> Result<ParsedRow, RowIssue> {
        if cells.iter().skip(self.header.len()).any(|v| !v.is_empty()) {
            return Err(RowIssue::Structure);
        }
        let field = |idx: Option<usize>| {
            idx.and_then(|i| cells.get(i))
                .map(String::as_str)
                .unwrap_or_default()
        };
        let id = ft_core::cash::trim(field(self.order));
        if matches!(self.source, SourceType::Alipay | SourceType::Wechat)
            && crate::identity::valid_provider_id(id).is_none()
        {
            return Err(RowIssue::ProviderId);
        }
        let mut row = self.columns.row(line, cells, id)?;
        if !matches!(self.source, SourceType::Alipay | SourceType::Wechat) {
            if let Some(col) = exact_column(self.header, "对方账号") {
                row.read_counterparty_account(field(Some(col)));
            } else if let Some(col) = exact_column(self.header, "对方账号与户名") {
                if let Some((number, _)) = field(Some(col)).split_once('/') {
                    row.read_counterparty_account(number);
                }
            }
            row.currency = crate::bank_currency(field(self.currency))
                .unwrap_or_default()
                .to_owned();
        }
        Ok(row)
    }

    fn capture(&mut self, mut row: ParsedRow, cells: &[String]) -> FtResult<ParsedRow> {
        let cell = |index| cells.get(index).cloned().unwrap_or_default();
        if self.source == SourceType::Wechat {
            let field = |key| {
                self.header
                    .iter()
                    .position(|name| name == key)
                    .map(cell)
                    .unwrap_or_default()
            };
            row.note = field("商品");
            row.counterparty = field("交易对方");
        }
        row.original = OriginalRow::from_fields(
            self.header
                .iter()
                .enumerate()
                .map(|(i, name)| (name.clone(), cell(i))),
        );
        self.remaining = self
            .remaining
            .checked_sub(row.original.json()?.len() as u64)
            .ok_or_else(|| FtError::new(413, "import_file_too_large"))?;
        Ok(row)
    }
}

pub(crate) const HEADER_ROWS: usize = 128;
pub(crate) const HEADER_BYTES: usize = 256 * 1024;

pub(crate) fn unrecognized() -> FtError {
    FtError::bad_request("import_channel_unrecognized")
}

/// 每种渠道独立匹配同一表头。交易号缺失交给 SourceTable 拒绝，不能改用另一渠道。
pub(crate) fn detect(header: &[String]) -> FtResult<Option<SourceType>> {
    let has = |name: &str| header.iter().any(|cell| cell.trim() == name);
    let all = |names: &[&str]| names.iter().all(|name| has(name));
    let platform = has("交易时间") || has("付款时间") || has("创建时间");
    let alipay = has("交易订单号")
        || ["交易分类", "商品说明", "收/付款方式", "商家订单号"]
            .iter()
            .filter(|name| has(name))
            .count()
            >= 2;
    let wechat = has("交易单号")
        || has("交易时间")
            && (has("金额(元)")
                || has("商品") && (has("交易类型") || has("支付方式") || has("商户单号")));
    let mut matches = [
        (SourceType::Alipay, platform && alipay),
        (SourceType::Wechat, platform && wechat),
        (
            SourceType::CcbDebit,
            all(&["序号", "交易日期", "交易金额", "账户余额", "对方账号与户名"]),
        ),
        (SourceType::IcbcCredit, all(&["入账日期", "交易卡号"])),
        (
            SourceType::IcbcDebit,
            has("收入/支出金额") || all(&["交易日期", "储种"]),
        ),
    ]
    .into_iter()
    .filter_map(|(source, matched)| matched.then_some(source));
    let source = matches.next();
    if matches.next().is_some() {
        return Err(unrecognized());
    }
    Ok(source)
}

/// 按关键词优先级找列：先找第一个关键词，命中即用。
///
/// 表头单元格里可能有换行（工行信用证明细的「收\n支」），匹配前统一去掉空白。
pub fn column(header: &[String], keywords: &[&str]) -> Option<usize> {
    let normalized: Vec<String> = header
        .iter()
        .map(|cell| cell.chars().filter(|ch| !ch.is_whitespace()).collect())
        .collect();
    keywords
        .iter()
        .find_map(|keyword| normalized.iter().position(|cell| cell.contains(keyword)))
}

fn party_column(header: &[String]) -> Option<usize> {
    ["对方户名", "交易对方", "对方账号与户名", "对方"]
        .iter()
        .find_map(|name| exact_column(header, name))
}
const NOTE_COLUMNS: &[&str] = &["商品说明", "商品", "摘要", "备注"];

/// 保留展示值与来源列的对应关系。微信只读取固定列。
pub fn display_columns<'a>(
    header: &'a [String],
    source: &str,
) -> (Option<&'a str>, Option<&'a str>) {
    if source == "wechat" {
        return (Some("交易对方"), Some("商品"));
    }
    let name = |keys| column(header, keys).map(|i| header[i].as_str());
    (
        party_column(header).map(|i| header[i].as_str()),
        name(NOTE_COLUMNS),
    )
}

pub struct Columns {
    time: usize,
    status: Option<usize>,
    balance: Option<usize>,
    payment_method: Option<usize>,
    card: Option<usize>,
    amount: usize,
    counterparty: Option<usize>,
    note: Option<usize>,
    record_type: Option<usize>,
    direction: Option<usize>,
    category: Option<usize>,
}

/// 草稿按列名读取原文时，顺序可能和文件不同。优先匹配完整列名，再按同一规则消除顺序差异。
pub(crate) fn category_and_direction(header: &[String]) -> (Option<usize>, Option<usize>) {
    let find = |names: &[&str]| {
        header
            .iter()
            .enumerate()
            .filter_map(|(index, cell)| {
                let label: String = cell.chars().filter(|c| !c.is_whitespace()).collect();
                if label.contains("收/付款方式") {
                    return None;
                }
                let rank = names.iter().position(|key| label.contains(key))?;
                Some((label != names[rank], rank, cell, index))
            })
            .min()
            .map(|(_, _, _, index)| index)
    };
    (
        find(&["交易分类", "分类"]),
        find(&["收/支", "收/付", "收支"]),
    )
}

// 表头换行不影响列名，入账列有多个匹配时拒绝猜测。
fn exact_column(header: &[String], name: &str) -> Option<usize> {
    let mut matches = header.iter().enumerate().filter(|(_, cell)| {
        cell.chars()
            .filter(|ch| !ch.is_whitespace())
            .eq(name.chars())
    });
    let (index, _) = matches.next()?;
    matches.next().is_none().then_some(index)
}

impl Columns {
    pub fn locate(header: &[String], source: SourceType) -> Option<Self> {
        let (category, direction) = category_and_direction(header);
        let amount = if source == SourceType::IcbcCredit {
            exact_column(header, "入账金额")?
        } else {
            column(header, &["收入/支出金额", "交易金额", "入账金额", "金额"])?
        };
        Some(Self {
            time: column(
                header,
                &["交易时间", "付款时间", "创建时间", "入账日期", "交易日期"],
            )?,
            amount,
            counterparty: party_column(header),
            // 备注按契约取来源的说明列，不回退「备注」：微信取「商品」、支付宝取「商品说明」、
            // 建行取「摘要」（docs/import/cash-import-redesign-contracts.md:361、
            // docs/import/cash-import-flow.md:115）。
            note: column(header, NOTE_COLUMNS),
            record_type: column(header, &["交易类型", "类型", "摘要"]),
            direction,
            status: column(header, &["交易状态", "当前状态"]),
            balance: column(header, &["账户余额", "余额"]),
            card: header.iter().position(|cell| cell.trim() == "交易卡号"),
            payment_method: column(header, &["收/付款方式", "支付方式"]),
            category,
        })
    }

    /// 不向处理明细或日志回传原始单元格。
    fn row(&self, line: usize, cells: &[String], provider_id: &str) -> Result<ParsedRow, RowIssue> {
        let get = |index: Option<usize>| {
            index
                .and_then(|index| cells.get(index))
                .map(|cell| cell.trim().to_string())
                .unwrap_or_default()
        };
        let amount = parse_amount(&get(Some(self.amount))).ok_or(RowIssue::Amount)?;
        let occurred_at =
            crate::normalize_wall_clock(&get(Some(self.time))).ok_or(RowIssue::Time)?;
        Ok(ParsedRow {
            issue: None,
            counterparty_account: String::new(),
            counterparty_account_attrs: Vec::new(),
            original: Default::default(),
            line,
            occurred_at,
            amount,
            currency: "CNY".to_string(),
            counterparty: get(self.counterparty),
            note: get(self.note),
            record_type: get(self.record_type),
            record_subtype: String::new(),
            category: get(self.category),
            provider_id: provider_id.to_owned(),
            direction: get(self.direction),
            status: get(self.status),
            balance: get(self.balance),
            card: self.card.map(|_| get(self.card)).filter(|v| !v.is_empty()),
            payment_method: get(self.payment_method),
        })
    }
}

/// 账户存取类（提现/充值）按语义定方向：提现＝钱流出支付宝，充值＝钱流入。
pub(crate) fn apply_account_transfer(amount: String, category: &str, note: &str) -> String {
    if !category.contains("账户存取") {
        return amount;
    }
    let note = note.trim();
    let magnitude = amount.trim_start_matches('-');
    if note.contains("提现") || note.contains("转出") {
        return format!("-{magnitude}");
    }
    if note.contains("充值") || note.contains("转入") {
        return magnitude.to_string();
    }
    amount
}
