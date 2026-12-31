//! 表格列对位：CSV 与 XLSX 共用同一套表头定位与列匹配逻辑。

use crate::{parse_amount, OriginalRow, ParsedRow, RowIssue, SourceType};
use ft_core::{FtError, FtResult};

/// 按工作表的实际列号记录，避免补齐空串时丢失单元格是否存在的信息。
#[derive(Default)]
pub(crate) struct CellInfo {
    pub imprecise: Vec<usize>,
    pub missing: Vec<usize>,
}

pub(crate) struct SourceTable<'a> {
    header: &'a [String],
    source: SourceType,
    columns: Columns,
    order_columns: Vec<usize>,
    account_columns: Vec<usize>,
    currency: Option<usize>,
    remaining: u64,
}

impl<'a> SourceTable<'a> {
    pub fn new(header: &'a [String], source: SourceType, columns: Columns) -> FtResult<Self> {
        let mut keys = std::collections::HashSet::new();
        if header.iter().any(|name| !keys.insert(label(name))) {
            return Err(FtError::bad_request("import_parse_failed"));
        }
        let order = match source {
            SourceType::Alipay => Some("交易订单号"),
            SourceType::Wechat => Some("交易单号"),
            _ => None,
        };
        let order_columns = match order {
            Some(name) => vec![header
                .iter()
                .position(|cell| cell == name)
                .ok_or_else(|| FtError::bad_request("import_parse_failed"))?],
            // 商户订单可同时出现在消费与退款中，文件内序号也不能标识跨文件流水。
            None => ["交易流水号", "流水号", "交易单号", "交易订单号"]
                .iter()
                .filter_map(|name| exact_column(header, name))
                .collect(),
        };
        Ok(Self {
            header,
            source,
            columns,
            order_columns,
            account_columns: account_names(source.as_str(), true)
                .iter()
                .filter_map(|name| exact_column(header, name))
                .collect(),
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
        info: &CellInfo,
    ) -> FtResult<()> {
        if row.iter().all(|cell| ft_core::cash::trim(cell).is_empty()) {
            return Ok(());
        }
        let (leading, cells) = row.split_at(first_column.min(row.len()));
        let mut row = if leading.iter().any(|cell| !cell.is_empty()) {
            ParsedRow::rejected(line, RowIssue::Structure)
        } else {
            self.parse_row(line, cells)
                .unwrap_or_else(|issue| ParsedRow::rejected(line, issue))
        };
        if info.imprecise.contains(&(first_column + self.columns.time)) {
            row.exact_second = false;
        }
        document
            .rows
            .push(self.capture(row, cells, first_column, info)?);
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
        let id = self.order_columns.iter().find_map(|&index| {
            crate::identity::valid_provider_id(ft_core::cash::trim(field(Some(index))))
        });
        if !self.source.is_bank() && id.is_none() {
            return Err(RowIssue::ProviderId);
        }
        let mut row = self
            .columns
            .row(line, cells, id.unwrap_or_default(), self.source)?;
        if self.source.is_bank() {
            row.currency = crate::bank_currency(field(self.currency))
                .unwrap_or_default()
                .to_owned();
        }
        Ok(row)
    }

    fn capture(
        &mut self,
        mut row: ParsedRow,
        cells: &[String],
        first_column: usize,
        info: &CellInfo,
    ) -> FtResult<ParsedRow> {
        // 缺格不能作为明确清空账号的证据。其他列沿用来源快照的空值约定。
        let present = |i: usize| i < cells.len() && !info.missing.contains(&(first_column + i));
        let account_columns = if self.source.is_bank()
            || (self.source == SourceType::Wechat
                && row.record_type.trim() == crate::record_type::WECHAT_WITHDRAWAL)
        {
            self.account_columns.as_slice()
        } else {
            &[]
        };
        // 有编号时可按实际提供的列更新户名。无编号银行流水的原有户名参与去重。
        if !row.provider_id.is_empty()
            && self
                .columns
                .counterparty
                .is_some_and(|i| account_columns.contains(&i) && !present(i))
        {
            if let Some(index) = BANK_PARTIES
                .iter()
                .filter_map(|k| exact_column(self.header, k))
                .find(|&i| present(i))
            {
                cells[index].trim().clone_into(&mut row.counterparty);
            }
        }
        if let Some(&index) = account_columns.iter().find(|&&i| present(i)) {
            let value = &cells[index];
            if self.source == SourceType::Wechat {
                value.trim().clone_into(&mut row.payment_method);
            } else if label(&self.header[index]) == COMBINED {
                if let Some((number, _)) = value.split_once('/') {
                    row.read_counterparty_account(number);
                }
            } else {
                row.read_counterparty_account(value);
            }
        }
        let cell = |index| cells.get(index).cloned().unwrap_or_default();
        row.original = OriginalRow::from_fields(
            self.header
                .iter()
                .enumerate()
                .filter(|(i, _)| !account_columns.contains(i) || present(*i))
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

pub(crate) fn label(cell: &str) -> String {
    cell.chars().filter(|ch| !ch.is_whitespace()).collect()
}

/// 只接受完整列名，按来源别名的优先级选择。原文仍保留表头中的空格和换行。
pub fn column(header: &[String], names: &[&str]) -> Option<usize> {
    names.iter().find_map(|name| exact_column(header, name))
}

fn display_indices(header: &[String], source: &str) -> (Option<usize>, Option<usize>) {
    match source {
        "wechat" => (
            exact_column(header, "交易对方"),
            exact_column(header, "商品"),
        ),
        "alipay" => (
            exact_column(header, "交易对方"),
            exact_column(header, "商品说明"),
        ),
        _ => (
            column(header, BANK_PARTIES),
            // 银行无编号时备注参与身份。分类单独读取摘要，保持历史备注列的优先级。
            column(header, &["商品说明", "商品", "摘要", "备注"]),
        ),
    }
}

const COMBINED: &str = "对方账号与户名";
const BANK_PARTIES: &[&str] = &["对方户名", "交易对方", COMBINED, "对方"];
const BANK_ACCOUNTS: &[&str] = &["对方账号", COMBINED];

/// 终端变化摘要须遮盖所有敏感列，包括未选中的别名。
pub fn sensitive_column(name: &str) -> bool {
    let key = label(name);
    [BANK_ACCOUNTS, ALIPAY_METHOD, WECHAT_METHOD]
        .iter()
        .any(|keys| keys.contains(&key.as_str()))
        || matches!(key.as_str(), "账号" | "卡号" | "交易卡号" | "对方账户")
}

/// 仅清理终端展示。银行合列中的账号不得经由交易对方回显，原文和无编号流水身份保持原样。
pub fn cli_counterparty<'a>(
    source: &str,
    value: &'a str,
    original: &OriginalRow,
) -> FtResult<&'a str> {
    if !matches!(source, "icbc_credit" | "icbc_debit" | "ccb_debit") {
        return Ok(value);
    }
    let (account, name) = value.split_once(['/', '／']).unwrap_or((value, ""));
    let account = account.trim().trim_start_matches('\'');
    let has_digit = account.chars().any(char::is_numeric);
    if !account.is_empty()
        && account.chars().all(|c| {
            c.is_numeric()
                || c.is_whitespace()
                || matches!(c, '*' | '＊' | '-')
                || (has_digit && matches!(c, 'X' | 'x' | 'Ｘ' | 'ｘ'))
        })
    {
        // 只核对像账号的值。独立户名和工行信用卡的交易场所也可能以数字和斜杠开头。
        let cells: std::collections::BTreeMap<String, String> =
            serde_json::from_str(original.json()?)
                .map_err(|_| FtError::internal("import_source_invalid"))?;
        let header: Vec<_> = cells.keys().cloned().collect();
        let party = display_columns(&header, source).0;
        let declared = match party {
            Some("对方户名") if source == "icbc_credit" && cells["对方户名"].is_empty() => {
                cells.get("交易场所")
            }
            Some(key) if label(key) != COMBINED => cells.get(key),
            _ => None,
        };
        if declared.is_some_and(|v| v.trim() == value.trim()) {
            return Ok(value);
        }
        return Ok(crate::bank_name_part(name));
    }
    Ok(value)
}

pub fn named(cell: &str, aliases: &[&str]) -> bool {
    aliases.contains(&label(cell).as_str())
}

/// 只有零钱提现的支付方式指向到账侧。其他平台付款列不能用来更新对方账号。
pub fn account_names(source: &str, withdrawal: bool) -> &'static [&'static str] {
    match source {
        "wechat" if withdrawal => WECHAT_METHOD,
        "ccb_debit" | "icbc_debit" | "icbc_credit" => BANK_ACCOUNTS,
        _ => &[],
    }
}

/// 复导比较展示值时，沿用首次解析所选的原文列。
pub fn display_columns<'a>(
    header: &'a [String],
    source: &str,
) -> (Option<&'a str>, Option<&'a str>) {
    let (party, note) = display_indices(header, source);
    (
        party.map(|i| header[i].as_str()),
        note.map(|i| header[i].as_str()),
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

pub(crate) const CATEGORY: &[&str] = &["交易分类", "分类"];
pub(crate) const DIRECTION: &[&str] = &["收/支", "收/付", "收支", "收支方向"];
pub(crate) const ALIPAY_METHOD: &[&str] = &[
    "收/付款方式",
    "收/付款方式（支付渠道）",
    "收/付款方式(支付渠道)",
    "支付方式",
];
pub(crate) const WECHAT_METHOD: &[&str] = &["支付方式", "收/付款方式"];
pub(crate) const ALIPAY_STATUS: &[&str] = &["交易状态", "当前状态"];
pub(crate) const WECHAT_STATUS: &[&str] = &["当前状态", "交易状态"];

pub(crate) fn category_and_direction(header: &[String]) -> (Option<usize>, Option<usize>) {
    (column(header, CATEGORY), column(header, DIRECTION))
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
        let (counterparty, note) = display_indices(header, source.as_str());
        let (category, direction) = match source {
            SourceType::Alipay => category_and_direction(header),
            _ => (None, column(header, DIRECTION)),
        };
        let amount = match source {
            SourceType::CcbDebit => exact_column(header, "交易金额"),
            SourceType::IcbcCredit => exact_column(header, "入账金额"),
            SourceType::IcbcDebit => column(header, &["收入/支出金额", "交易金额"]),
            SourceType::Alipay | SourceType::Wechat => {
                let mut amounts = ["金额(元)", "金额（元）", "金额"]
                    .iter()
                    .filter_map(|name| exact_column(header, name));
                let only = amounts.next()?;
                amounts.next().is_none().then_some(only)
            }
        }?;
        let (record_type, status, payment_method) = match source {
            SourceType::Alipay => (
                None,
                column(header, ALIPAY_STATUS),
                column(header, ALIPAY_METHOD),
            ),
            SourceType::Wechat => (
                exact_column(header, "交易类型"),
                column(header, WECHAT_STATUS),
                column(header, WECHAT_METHOD),
            ),
            _ => (exact_column(header, "摘要"), None, None),
        };
        Some(Self {
            time: column(
                header,
                &["交易时间", "付款时间", "创建时间", "入账日期", "交易日期"],
            )?,
            amount,
            counterparty,
            note,
            record_type,
            direction,
            status,
            balance: column(header, &["账户余额", "余额"]),
            card: exact_column(header, "交易卡号"),
            payment_method,
            category,
        })
    }

    /// 不向处理明细或日志回传原始单元格。
    fn row(
        &self,
        line: usize,
        cells: &[String],
        provider_id: &str,
        source: SourceType,
    ) -> Result<ParsedRow, RowIssue> {
        let raw = |index: Option<usize>| {
            index
                .and_then(|i| cells.get(i))
                .map(String::as_str)
                .unwrap_or_default()
        };
        let get = |index| raw(index).trim().to_owned();
        let display = |index| {
            if source == SourceType::Wechat {
                raw(index).to_owned()
            } else {
                get(index)
            }
        };
        let amount = parse_amount(&get(Some(self.amount))).ok_or(RowIssue::Amount)?;
        let (occurred_at, exact_second) =
            crate::wall_clock(raw(Some(self.time))).ok_or(RowIssue::Time)?;
        Ok(ParsedRow {
            issue: None,
            counterparty_account: String::new(),
            counterparty_account_attrs: Vec::new(),
            original: Default::default(),
            line,
            occurred_at,
            exact_second,
            amount,
            currency: "CNY".to_string(),
            counterparty: display(self.counterparty),
            note: display(self.note),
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
