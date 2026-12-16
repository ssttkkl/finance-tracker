//! 表格列对位：CSV 与 XLSX 共用同一套表头定位与列匹配逻辑。

use crate::{parse_amount, OriginalRow, ParsedRow, SourceType};
use ft_core::{FtError, FtResult};

pub(crate) struct SourceTable<'a> {
    header: &'a [String],
    source: SourceType,
    remaining: u64,
}

impl<'a> SourceTable<'a> {
    pub fn new(header: &'a [String], source: SourceType) -> FtResult<Self> {
        let mut keys = std::collections::HashSet::new();
        if header.iter().any(|name| !keys.insert(name)) {
            return Err(FtError::bad_request("import_parse_failed"));
        }
        Ok(Self { header, source, remaining: crate::xlsx_source::MAX_UNCOMPRESSED_BYTES })
    }

    pub fn capture(&mut self, mut row: ParsedRow, cells: &[String]) -> FtResult<ParsedRow> {
        if cells.iter().skip(self.header.len()).any(|v| !v.is_empty()) {
            return Err(FtError::bad_request("import_parse_failed"));
        }
        let cell = |index| cells.get(index).cloned().unwrap_or_default();
        if self.source == SourceType::Wechat {
            let field = |key| self.header.iter().position(|name| name == key).map(cell).unwrap_or_default();
            row.note = field("商品");
            row.counterparty = field("交易对方");
        }
        row.original = OriginalRow::from_fields(self.header.iter().enumerate().map(|(i,name)| (name.clone(),cell(i))));
        self.remaining = self.remaining.checked_sub(row.original.json()?.len() as u64)
            .ok_or_else(|| FtError::new(413, "import_file_too_large"))?;
        Ok(row)
    }
}

/// 表头行：含「交易时间」「商品说明」「入账日期」，或「交易日期」配金额列的第一行。
pub fn header_offset(rows: &[Vec<String>]) -> Option<usize> {
    rows.iter().position(|row| {
        row.iter().any(|cell| {
            cell.contains("交易时间") || cell.contains("商品说明") || cell.contains("入账日期")
        }) || (row.iter().any(|cell| cell.contains("交易日期"))
            && row.iter().any(|cell| cell.contains("交易金额") || cell.contains("收入/支出金额")))
    })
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

pub struct Columns {
    time: usize,
    provider_id: Option<usize>,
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

impl Columns {
    pub fn locate(header: &[String]) -> Option<Self> {
        Some(Self {
            time: column(header, &["交易时间", "付款时间", "创建时间", "入账日期", "交易日期"])?,
            // 来源方订单号：微信「交易单号」优先于「商户单号」，支付宝「交易订单号」优先于「商家订单号」。
            // 建行借记导出的「序号」只在单份文件内唯一，不能当跨文件身份。
            provider_id: column(header, &["交易单号", "交易订单号", "商家订单号", "商户单号", "交易流水号", "流水号"]),
            // 工行借记导出只有「收入/支出金额」（自带正负号），工行信用卡用「交易金额」，
            // 支付宝/微信是「金额」，建行是「交易金额」。
            amount: column(header, &["收入/支出金额", "交易金额", "入账金额", "金额"])?,
            counterparty: column(header, &["对方户名", "交易对方", "对方账号与户名", "对方"]),
            // 备注按契约取来源的说明列，不回退「备注」：微信取「商品」、支付宝取「商品说明」、
            // 建行取「摘要」（docs/import/cash-import-redesign-contracts.md:361、
            // docs/import/cash-import-flow.md:115）。
            note: column(header, &["商品说明", "商品", "摘要", "备注"]),
            record_type: column(header, &["交易类型", "类型", "摘要"]),
            direction: column(header, &["收/支", "收/付", "收支"]),
            status: column(header, &["交易状态", "当前状态"]),
            balance: column(header, &["账户余额", "余额"]),
            card: header.iter().position(|cell| cell.trim() == "交易卡号"),
            payment_method: column(header, &["收/付款方式", "支付方式"]),
            category: column(header, &["交易分类", "分类"]),
        })
    }

    /// 一行单元格 → 账单事实；金额/时间不可用时返回 `None` 并给出原因。
    pub fn row(&self, line: usize, cells: &[String]) -> Result<ParsedRow, String> {
        let get = |index: Option<usize>| {
            index
                .and_then(|index| cells.get(index))
                .map(|cell| cell.trim().to_string())
                .unwrap_or_default()
        };
        let raw_amount = get(Some(self.amount));
        let amount = parse_amount(&raw_amount).ok_or_else(|| format!("第 {line} 行金额无法解析: {raw_amount}"))?;
        let raw_time = get(Some(self.time));
        if raw_time.is_empty() {
            return Err(format!("第 {line} 行缺少交易时间"));
        }
        let occurred_at = crate::normalize_wall_clock(&raw_time)
            .ok_or_else(|| format!("第 {line} 行交易时间无法规范化: {raw_time}"))?;
        // 收支列决定符号：账单里的金额都是正的，方向和符号是分开的两列。
        let amount = apply_direction(amount, &get(self.direction));
        // 支付宝「账户存取」（提现/充值）在导出里是 `不计收支`，方向只能从说明文字判。
        let amount = apply_account_transfer(amount, &get(self.category), &get(self.note));
        Ok(ParsedRow {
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
            provider_id: get(self.provider_id),
            direction: get(self.direction),
            status: get(self.status),
            balance: get(self.balance),
            card: self.card.map(|_| get(self.card)).filter(|v| !v.is_empty()),
            payment_method: get(self.payment_method),
        })
    }
}

/// 账户存取类（提现/充值）按语义定方向：提现＝钱流出支付宝，充值＝钱流入。
fn apply_account_transfer(amount: String, category: &str, note: &str) -> String {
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

/// 收支方向 → 金额符号。`不计收支` 保持原样，交给上层判定。
fn apply_direction(amount: String, direction: &str) -> String {
    let direction = direction.trim();
    if amount.starts_with('-') {
        return amount;
    }
    let expense = direction.contains("支出")
        || direction.contains("转出")
        || direction.contains("付款")
        || direction.contains("借");
    let income = direction.contains("收入")
        || direction.contains("转入")
        || direction.contains("收款")
        || direction.contains("贷");
    if expense && !income && amount != "0" {
        return format!("-{amount}");
    }
    amount
}
