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

/// 来源行 → 类型。`text` 是「交易类型 / 交易分类 / 摘要」的拼接，`negative` 是金额符号。
pub fn classify(source: SourceType, row: &ParsedRow, negative: bool) -> Classification {
    if source == SourceType::Alipay && neutral_credit_repayment(&row.category, &row.direction) {
        return of("repayment");
    }
    let text = format!("{} {} {}", row.record_type, row.category, row.note);
    let text = text.trim();
    let has = |needle: &str| text.contains(needle);

    // 冲正与退款优先：这两个一旦成立，后面的渠道分支都不该再改。
    if has("冲正") {
        return of("reversal");
    }
    if has("退款成功") || has("已全额退款") || has("退货") || has("退款") {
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
            if has("充值") || has("零钱充值") || has("购买理财通") {
                return of("transfer_out");
            }
            if has("信用卡还款") {
                return of("repayment");
            }
            let income_side = row.direction.contains("收入") || row.direction.contains("收款") || row.direction.trim() == "转入";
            if has("转账") {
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
            if has("转账") || has("汇款") || has("汇入") || has("入账") {
                return of(if negative { "transfer_out" } else { "transfer_in" });
            }
        }
    }

    of(if negative { "consumption" } else { "income" })
}

/// 金额已经按收支列规范化。中性行还需要按渠道和交易类型补方向。
pub fn classify_document(source: SourceType, document: &mut crate::ParsedDocument) {
    for row in &mut document.rows {
        if source == SourceType::Wechat && row.record_type.trim() == "转账"
            && !matches!(row.direction.trim(), "收入" | "收款" | "转入" | "支出" | "付款" | "转出")
        {
            row.missing_transfer_direction = true;
            row.record_type.clear();
            continue;
        }
        let negative = row.amount.starts_with('-');
        let classification = classify(source, row, negative);
        let outflow = match source {
            SourceType::Alipay => neutral_credit_repayment(&row.category, &row.direction),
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
            missing_transfer_direction: false,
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
            direction: String::new(),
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
        assert!(document.rows[1].missing_transfer_direction);
        assert!(document.rows[1].record_type.is_empty());
        assert_eq!(document.rows[2].record_type, "repayment");
        assert_eq!(document.rows[2].record_subtype, "credit_repayment");
    }

    #[test]
    fn bank_summaries_map_to_types_with_valid_subtypes() {
        assert_eq!(classify(SourceType::IcbcDebit, &row("银联入账", "银联入账", "100"), false).record_type, "transfer_in");
        assert_eq!(classify(SourceType::IcbcDebit, &row("利息", "利息", "1.88"), false).record_type, "interest");
        assert_eq!(classify(SourceType::IcbcDebit, &row("银转证", "银转证", "-5000"), true).record_type, "investment_out");
        assert_eq!(classify(SourceType::Alipay, &row("转账红包", "退款成功", "-28"), true).record_type, "refund");
        let refund = classify(SourceType::Alipay, &row("", "退款", "28"), false);
        assert_eq!(refund.record_subtype, "not_applicable");
    }
}
