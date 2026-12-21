//! 流水类型判定：把来源的行文本映射到 `cash_transactions.record_type` / `record_subtype`。
//!
//! 旧实现在 `CashRecordTypeRules.classifyType`（HEAD `compose/business-domain`）里做同一件事：
//! 先判冲正/退款/还款，再按渠道（微信交易类型、支付宝交易分类、银行摘要）分支，最后落类型。
//! 这里按同样的判据顺序移植了账本实际用到的子集；未命中稳定判据时退回按符号的
//! `consumption` / `income`，与旧实现的兜底一致。
//!
//! `record_subtype` 必须满足 `ck_cash_transactions_record_type_subtype`：
//! transfer_* → ordinary_transfer，repayment → credit_repayment，withdrawal_* → withdraw_to_bank，
//! fx_* → currency_exchange，其余一律 not_applicable。

use crate::{ParsedRow, SourceType};

/// 判定结果，写库时直接落 `record_type` / `record_subtype`。
pub struct Classification {
    pub record_type: &'static str,
    pub record_subtype: &'static str,
}

fn of(record_type: &'static str) -> Classification {
    let record_subtype = match record_type {
        "transfer_in" | "transfer_out" => "ordinary_transfer",
        "repayment" => "credit_repayment",
        "withdrawal_in" | "withdrawal_out" => "withdraw_to_bank",
        "fx_in" | "fx_out" => "currency_exchange",
        _ => "not_applicable",
    };
    Classification { record_type, record_subtype }
}

pub fn neutral_credit_repayment(category: &str, direction: &str) -> bool {
    direction.trim() == "不计收支" && category.trim() == "信用借还"
}

/// 使用来源交易类型、交易分类或银行摘要判断类型。商品和自由备注不能证明发生了转账或退款。
pub fn classify(source: SourceType, row: &ParsedRow, negative: bool) -> Classification {
    if source == SourceType::Alipay && neutral_credit_repayment(&row.category, &row.direction) {
        return of("repayment");
    }
    let kind = format!("{} {}", row.record_type, row.category);
    let has = |needle: &str| kind.contains(needle);
    if kind.contains("冲正") {
        return of("reversal");
    }
    let personal = match source {
        SourceType::Wechat => ["转账", "微信红包", "群收款", "二维码收款"].iter().any(|word| kind.contains(word)),
        SourceType::Alipay => kind.contains("转账红包"),
        _ => false,
    };
    let personal_return = personal || (source == SourceType::Wechat && row.record_type.contains("红包"));
    if personal_return
        && ["退款", "退回", "退还"].iter().any(|word| kind.contains(word) || row.status.contains(word))
    {
        return of("transfer_reversal");
    }
    let refunded = match source {
        SourceType::Wechat => row.status.contains("退款"),
        SourceType::Alipay => row.status == "退款成功",
        _ => false,
    };
    if refunded || kind.contains("退货") || kind.contains("退款") {
        return of("refund");
    }

    match source {
        SourceType::Wechat => {
            // 微信导出把类型写在「交易类型」列里，`收/支` 对中性行是 `/`，只能按类型定向。
            if has("零钱提现") {
                return of("withdrawal_in");
            }
            if has("零钱通取出") || has("零钱通转出") {
                return of("withdrawal_in");
            }
            if matches!(row.record_type.trim(), "充值" | "零钱充值" | "充值缴费") {
                return of("consumption");
            }
            if has("购买理财通") {
                return of("transfer_out");
            }
            if has("信用卡还款") {
                return of("repayment");
            }
            let income_side = row.direction.contains("收入") || row.direction.contains("收款") || row.direction.trim() == "转入";
            if personal {
                return of(if income_side { "transfer_in" } else { "transfer_out" });
            }
            if has("理财通") || has("零钱通存取") {
                let income = ["转出", "取出", "赎回", "到账"].iter().any(|k| has(k));
                return of(if income { "transfer_in" } else { "transfer_out" });
            }
        }
        SourceType::Alipay => {
            if has("账户存取") || has("提现") {
                return of(if negative { "withdrawal_out" } else { "withdrawal_in" });
            }
            if row.direction != "不计收支" && (has("还款") || has("信用借还")) {
                return of("repayment");
            }
            if has("投资理财") || has("余额宝") || has("余利宝") || has("基金") {
                return of(if negative { "investment_out" } else { "investment_in" });
            }
            if has("转账") || has("红包") {
                return of(if negative { "transfer_out" } else { "transfer_in" });
            }
        }
        SourceType::CcbDebit | SourceType::IcbcCredit | SourceType::IcbcDebit => {
            if has("利息") || has("结息") {
                return of("interest");
            }
            if has("手续费") || has("年费") || has("工本费") {
                return of("fee");
            }
            if has("购汇") || has("结汇") || has("外币") {
                return of(if negative { "fx_out" } else { "fx_in" });
            }
            if has("银证转账") || has("银转证") || has("证转银") || has("基金") {
                return of(if negative { "investment_out" } else { "investment_in" });
            }
            if has("还款") {
                return of("repayment");
            }
            if has("提现") {
                return of("withdrawal_in");
            }
            if has("转账") || row.record_type.trim() == "转帐" || has("汇款") || has("汇入") || has("入账") {
                return of(if negative { "transfer_out" } else { "transfer_in" });
            }
        }
    }

    of(if negative { "consumption" } else { "income" })
}

/// 先检查可独立判定的账单事实，再处理渠道业务类型。借记流水自带符号。
fn normalize_row(source: SourceType, row: &mut ParsedRow) -> Result<(), crate::RowIssue> {
    use crate::RowIssue;
    if ft_core::LedgerTime::local_wall_clock_to_utc(&row.occurred_at).is_none() {
        return Err(RowIssue::Time);
    }
    if row.currency.is_empty() {
        return Err(RowIssue::Currency);
    }
    let direction = row.direction.trim();
    let negative = row.amount.starts_with('-');
    match direction {
        "借" | "支" | "支出" | "付款" | "转出" => {
            if !negative && row.amount != "0" {
                row.amount.insert(0, '-');
            }
        }
        "贷" | "收" | "收入" | "收款" | "转入" => {
            if negative {
                return Err(RowIssue::DirectionConflict);
            }
        }
        _ if matches!(source, SourceType::CcbDebit | SourceType::IcbcDebit) => (),
        "不计收支" if source == SourceType::Alipay => (),
        "/" | "中性" | "不计收支" if source == SourceType::Wechat && row.record_type.trim() != "转账" => (),
        _ => return Err(RowIssue::Direction),
    }
    if source == SourceType::Alipay {
        row.amount = crate::tabular::apply_account_transfer(
            std::mem::take(&mut row.amount), &row.category, &row.note,
        );
    }
    Ok(())
}

pub fn classify_document(source: SourceType, document: &mut crate::ParsedDocument) {
    for row in &mut document.rows {
        if row.issue.is_none() {
            row.issue = normalize_row(source, row).err();
        }
        if row.issue.is_some() {
            row.record_type.clear();
            continue;
        }
        let negative = row.amount.starts_with('-');
        let classification = classify(source, row, negative);
        let outflow = match source {
            SourceType::Alipay => neutral_credit_repayment(&row.category, &row.direction),
            SourceType::Wechat if matches!(row.record_type.trim(), "充值" | "零钱充值") => {
                !matches!(row.direction.trim(), "收入" | "收款" | "转入")
            }
            SourceType::Wechat => matches!(
                classification.record_type,
                "withdrawal_in" | "transfer_out" | "repayment"
            ),
            _ => false,
        };
        if outflow && !negative && row.amount != "0" {
            row.amount.insert(0, '-');
        }
        row.record_type = classification.record_type.to_string();
        row.record_subtype = classification.record_subtype.to_string();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(record_type: &str, note: &str, amount: &str) -> ParsedRow {
        ParsedRow {
            issue: None,
            original: Default::default(),
            line: 1,
            occurred_at: "2024-01-01 00:00:00".to_string(),
            amount: amount.to_string(),
            currency: "CNY".to_string(),
            counterparty: String::new(),
            note: note.to_string(),
            record_type: record_type.to_string(),
            record_subtype: String::new(),
            category: String::new(),
            provider_id: String::new(),
            direction: "/".into(),
            status: String::new(),
            card: None,
            payment_method: String::new(),
            balance: String::new(),
        }
    }

    #[test]
    fn wechat_neutral_types_get_direction_and_type() {
        let mut document = crate::ParsedDocument {
            position: None,
            coverage: None,
            source_type: Some(SourceType::Wechat),
            rows: vec![
                row("零钱提现", "", "1000"),
                row("转账", "转账备注:微信转账", "500"),
                row("信用卡还款", "", "300"),
            ],
            warnings: Vec::new(),
            owner: None,
        };
        classify_document(SourceType::Wechat, &mut document);
        assert_eq!(document.rows[0].amount, "-1000");
        assert_eq!(document.rows[0].record_type, "withdrawal_in");
        assert_eq!(document.rows[1].amount, "500");
        assert_eq!(document.rows[1].issue, Some(crate::RowIssue::Direction));
        assert!(document.rows[1].record_type.is_empty());
        assert_eq!(document.rows[2].record_type, "repayment");
        assert_eq!(document.rows[2].record_subtype, "credit_repayment");
    }

    #[test]
    fn bank_summaries_map_to_types_with_valid_subtypes() {
        assert_eq!(classify(SourceType::IcbcDebit, &row("银联入账", "银联入账", "100"), false).record_type, "transfer_in");
        assert_eq!(classify(SourceType::IcbcDebit, &row("利息", "利息", "1.88"), false).record_type, "interest");
        assert_eq!(classify(SourceType::IcbcDebit, &row("银转证", "银转证", "-5000"), true).record_type, "investment_out");
        assert_eq!(classify(SourceType::IcbcDebit, &row("退货", "", "28"), false).record_type, "refund");
    }

    #[test]
    fn bank_transfer_summary_accepts_both_spellings() {
        for summary in ["转账", "转帐"] {
            let incoming = row(summary, "", "12302.04");
            assert_eq!(classify(SourceType::IcbcCredit, &incoming, false).record_type, "transfer_in");
            let outgoing = row(summary, "", "-12302.04");
            assert_eq!(classify(SourceType::IcbcDebit, &outgoing, true).record_type, "transfer_out");
        }
        let purchase = row("商户消费", "朋友转账", "-28");
        assert_eq!(classify(SourceType::Wechat, &purchase, true).record_type, "consumption");
        let unrelated = row("普通入金", "转帐", "28");
        assert_eq!(classify(SourceType::IcbcCredit, &unrelated, false).record_type, "income");
    }

    #[test]
    fn refund_uses_statement_type_or_status() {
        let mut income = row("", "此活动不退款", "28");
        income.category = "其他收入".into();
        assert_eq!(classify(SourceType::Alipay, &income, false).record_type, "income");
        income.status = "退款成功".into();
        assert_eq!(classify(SourceType::Alipay, &income, false).record_type, "refund");
        income.note = "冲正说明".into();
        assert_eq!(classify(SourceType::Alipay, &income, false).record_type, "refund");
        income.category = "转账红包".into();
        assert_eq!(classify(SourceType::Alipay, &income, false).record_type, "transfer_reversal");
        assert_eq!(classify(SourceType::Wechat, &row("其他收入", "退款活动", "28"), false).record_type, "income");
        assert_eq!(classify(SourceType::Wechat, &row("转账退回", "", "28"), false).record_type, "transfer_reversal");
        assert_eq!(classify(SourceType::Wechat, &row("红包退款", "", "28"), false).record_type, "transfer_reversal");
    }
}
