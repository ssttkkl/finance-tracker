//! 标准流水类型由账单的业务字段决定。借记卡的方向可能由金额推导，不能用它证明业务类型。

use crate::{ParsedRow, SourceType};

/// 判定结果，写库时直接落 `record_type` / `record_subtype`。
struct Classification {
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
    Classification {
        record_type,
        record_subtype,
    }
}

pub(crate) const WECHAT_WITHDRAWAL: &str = "零钱提现";

pub fn neutral_credit_repayment(category: &str, direction: &str) -> bool {
    direction.trim() == "不计收支" && category.trim() == "信用借还"
}

fn mybank_transfer(row: &ParsedRow) -> bool {
    row.category == "其他"
        && row.counterparty == "网商银行"
        && row.status == "交易成功"
        && row.amount != "0"
        && row.note == "转出到网商银行"
}

pub(crate) fn income_direction(direction: &str) -> bool {
    matches!(direction.trim(), "贷" | "收" | "收入" | "收款" | "转入")
}

fn outgoing_direction(direction: &str) -> bool {
    matches!(direction.trim(), "借" | "支" | "支出" | "付款" | "转出")
}

fn wechat_personal(kind: &str) -> bool {
    ["转账", "微信红包", "群收款", "二维码收款"]
        .iter()
        .any(|word| kind.contains(word))
}

fn wechat_charge(kind: &str) -> bool {
    matches!(kind.trim(), "充值" | "零钱充值" | "充值缴费")
}

fn consumption(kind: &str) -> bool {
    kind.contains("消费") || kind.contains("购物") || kind.contains("支出")
}

fn return_kind(kind: &str) -> bool {
    ["退款", "退回", "退还"]
        .iter()
        .any(|word| kind.contains(word))
}

/// 原交易状态会随退款进度更新，独立回款在交易类型中另有标记。
pub(crate) fn wechat_original_payment(kind: &str, direction: &str) -> bool {
    outgoing_direction(direction)
        && !return_kind(kind)
        && !kind.contains("退货")
        && (consumption(kind)
            || wechat_charge(kind)
            || wechat_personal(kind)
            || kind.contains("红包"))
}

/// 历史负向退款和新原支出共用微信的退款状态证据。
pub fn wechat_refunded_status(status: &str) -> bool {
    if matches!(status, "已全额退款" | "对方已退还") {
        return true;
    }
    // 微信状态可在金额前后带说明。这里仅识别金额起始，实际抵扣金额取现金组成项。
    let spaces = |c: char| c.is_ascii_whitespace() || c == '\u{b}';
    status.split("已退款").skip(1).any(|suffix| {
        let after_bracket = suffix
            .strip_prefix(['(', '（'])
            .unwrap_or(suffix)
            .trim_start_matches(spaces);
        let amount = after_bracket
            .strip_prefix('¥')
            .unwrap_or(after_bracket)
            .trim_start_matches(spaces);
        amount.as_bytes().first().is_some_and(u8::is_ascii_digit)
    })
}

/// 仅决定是否进入微信退回的原订单查找，不能替代原交易号和金额核对。
pub fn wechat_returned_transfer(kind: &str, direction: &str, status: &str) -> bool {
    let status = status.trim();
    wechat_original_payment(kind, direction)
        && (wechat_personal(kind) || kind.contains("红包"))
        && (matches!(status, "已退回" | "已退还") || wechat_refunded_status(status))
}

/// 使用来源交易类型、交易分类或银行摘要判断类型。自由备注不能证明发生了转账或退款。
fn classify(source: SourceType, row: &ParsedRow, negative: bool) -> Option<Classification> {
    if source == SourceType::Alipay && neutral_credit_repayment(&row.category, &row.direction) {
        return Some(of("repayment"));
    }
    let kind = format!("{} {}", row.record_type, row.category);
    let has = |needle: &str| kind.contains(needle);
    if kind.contains("冲正") {
        return Some(of("reversal"));
    }
    let personal = match source {
        SourceType::Wechat => {
            wechat_personal(&kind)
                || (has("红包") && (return_kind(&kind) || return_kind(&row.status)))
        }
        SourceType::Alipay => kind.contains("转账红包"),
        _ => false,
    };
    let original = source == SourceType::Wechat && wechat_original_payment(&kind, &row.direction);
    if personal && (return_kind(&kind) || !original && return_kind(&row.status)) {
        return Some(of("transfer_reversal"));
    }
    let refunded = match source {
        SourceType::Wechat => !original && row.status.contains("退款"),
        SourceType::Alipay => row.status == "退款成功",
        _ => false,
    };
    if refunded || kind.contains("退货") || kind.contains("退款") {
        return Some(of("refund"));
    }

    match source {
        SourceType::Wechat => {
            // 微信导出把类型写在「交易类型」列里，`收/支` 对中性行是 `/`，只能按类型定向。
            if row.record_type.trim() == WECHAT_WITHDRAWAL {
                return Some(of("withdrawal_out"));
            }
            if has("零钱通取出") || has("零钱通转出") {
                return Some(of("withdrawal_in"));
            }
            if wechat_charge(&row.record_type) {
                return Some(of("consumption"));
            }
            if has("购买理财通") {
                return Some(of("transfer_out"));
            }
            if has("信用卡还款") {
                return Some(of("repayment"));
            }
            if personal {
                return Some(of(if income_direction(&row.direction) {
                    "transfer_in"
                } else {
                    "transfer_out"
                }));
            }
            if has("理财通") || has("零钱通存取") {
                let income = ["转出", "取出", "赎回", "到账"].iter().any(|k| has(k));
                return Some(of(if income {
                    "transfer_in"
                } else {
                    "transfer_out"
                }));
            }
        }
        SourceType::Alipay => {
            if has("账户存取") || has("提现") {
                return Some(of(if negative {
                    "withdrawal_out"
                } else {
                    "withdrawal_in"
                }));
            }
            if row.direction != "不计收支" && (has("还款") || has("信用借还")) {
                return Some(of("repayment"));
            }
            if has("投资理财") || has("余额宝") || has("余利宝") || has("基金") {
                return Some(of(if negative {
                    "investment_out"
                } else {
                    "investment_in"
                }));
            }
            if has("转账") || has("红包") {
                return Some(of(if negative {
                    "transfer_out"
                } else {
                    "transfer_in"
                }));
            }
        }
        SourceType::CcbDebit | SourceType::IcbcCredit | SourceType::IcbcDebit => {
            use SourceType::{CcbDebit, IcbcCredit, IcbcDebit};
            match (source, row.record_type.trim(), negative) {
                (CcbDebit, "无卡自助交易" | "充值" | "缴费", true)
                | (IcbcDebit, "无卡支付" | "缴费", true) => return Some(of("consumption")),
                (CcbDebit, "小额账户管理费" | "补扣小额账户管理费", true) => {
                    return Some(of("fee"))
                }
                (CcbDebit, "ATM取款", true) | (IcbcDebit, "预约取现", true) => {
                    return Some(of("withdrawal_out"))
                }
                (CcbDebit, "ATM存款", false) | (IcbcCredit, "转帐收入", false) => {
                    return Some(of("transfer_in"))
                }
                (IcbcCredit, "转帐收入", true) => return None,
                (IcbcDebit, "网转" | "ATM存款", _) => {
                    return Some(of(if negative {
                        "transfer_out"
                    } else {
                        "transfer_in"
                    }))
                }
                (IcbcDebit, "撤销交易", _) => return Some(of("reversal")),
                _ => {}
            }
            if has("利息") || has("结息") {
                return Some(of("interest"));
            }
            if has("手续费") || has("年费") || has("工本费") {
                return Some(of("fee"));
            }
            if has("购汇") || has("结汇") || has("汇兑") || has("换汇") {
                return Some(of(if negative { "fx_out" } else { "fx_in" }));
            }
            if has("跨境汇款") {
                return Some(Classification {
                    record_type: if negative {
                        "transfer_out"
                    } else {
                        "transfer_in"
                    },
                    record_subtype: "cross_border_remittance",
                });
            }
            if has("银证转账") || has("银转证") || has("证转银") || has("基金") {
                return Some(of(if negative {
                    "investment_out"
                } else {
                    "investment_in"
                }));
            }
            if has("还款") {
                return Some(of("repayment"));
            }
            if has("提现") {
                return Some(of("withdrawal_in"));
            }
            if has("转账")
                || row.record_type.trim() == "转帐"
                || has("汇款")
                || has("汇入")
                || has("入账")
            {
                return Some(of(if negative {
                    "transfer_out"
                } else {
                    "transfer_in"
                }));
            }
        }
    }

    if consumption(&kind) {
        return Some(of("consumption"));
    }
    if has("收入") || has("入金") || has("工资") {
        return Some(of("income"));
    }
    if source == SourceType::Alipay && row.direction == "不计收支" {
        if row.amount == "0" && row.status == "芝麻免押下单成功" {
            return Some(of("other"));
        }
        if mybank_transfer(row) {
            return Some(Classification {
                record_type: "transfer_out",
                record_subtype: "internal_account_transfer",
            });
        }
    }
    // 支付平台单列收支，银行借贷和借记卡的推导方向不能替代业务摘要。
    if matches!(source, SourceType::Alipay | SourceType::Wechat) {
        return match row.direction.trim() {
            "支出" | "支" | "付款" => Some(of("consumption")),
            "收入" | "收" | "收款" => Some(of("income")),
            _ => None,
        };
    }
    None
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
        _ if outgoing_direction(direction) => {
            if !negative && row.amount != "0" {
                row.amount.insert(0, '-');
            }
        }
        _ if income_direction(direction) => {
            if negative
                || (source == SourceType::Wechat && row.record_type.trim() == WECHAT_WITHDRAWAL)
            {
                return Err(RowIssue::DirectionConflict);
            }
        }
        _ if matches!(source, SourceType::CcbDebit | SourceType::IcbcDebit) => (),
        "不计收支" if source == SourceType::Alipay => (),
        "/" | "中性" | "不计收支"
            if source == SourceType::Wechat && row.record_type.trim() != "转账" => {}
        _ => return Err(RowIssue::Direction),
    }
    if source == SourceType::Alipay {
        crate::funding::validate_alipay_amount(row)?;
        row.amount = crate::tabular::apply_account_transfer(
            std::mem::take(&mut row.amount),
            &row.category,
            &row.note,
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
        // 零金额没有负号，信用卡仍然有借贷方向。
        let debit = source == SourceType::IcbcCredit && row.direction.trim() == "借";
        let Some(classification) = classify(source, row, negative || debit) else {
            row.record_type.clear();
            row.record_subtype.clear();
            continue;
        };
        let outflow = match source {
            SourceType::Alipay => {
                neutral_credit_repayment(&row.category, &row.direction)
                    || (classification.record_type == "transfer_out"
                        && classification.record_subtype == "internal_account_transfer")
            }
            SourceType::Wechat if matches!(row.record_type.trim(), "充值" | "零钱充值") => {
                !income_direction(&row.direction)
            }
            SourceType::Wechat => matches!(
                classification.record_type,
                "withdrawal_out" | "withdrawal_in" | "transfer_out" | "repayment"
            ),
            _ => false,
        };
        if outflow && !negative && row.amount != "0" {
            row.amount.insert(0, '-');
        }
        if source == SourceType::Wechat && classification.record_type == "withdrawal_out" {
            if let Some(tail) = crate::funding::withdrawal_tail(&row.payment_method) {
                row.read_counterparty_account(&tail);
            }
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
            counterparty_account: String::new(),
            counterparty_account_attrs: Vec::new(),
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
            exact_second: false,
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
        assert_eq!(document.rows[0].record_type, "withdrawal_out");
        assert_eq!(document.rows[1].amount, "500");
        assert_eq!(document.rows[1].issue, Some(crate::RowIssue::Direction));
        assert!(document.rows[1].record_type.is_empty());
        assert_eq!(document.rows[2].record_type, "repayment");
        assert_eq!(document.rows[2].record_subtype, "credit_repayment");
    }

    #[test]
    fn bank_summary_rules_are_channel_and_direction_specific() {
        use SourceType::{CcbDebit, IcbcCredit, IcbcDebit};
        for (source, summary, amount, expected) in [
            (CcbDebit, "无卡自助交易", "-9", "consumption"),
            (CcbDebit, "充值", "-9", "consumption"),
            (CcbDebit, "缴费", "-9", "consumption"),
            (CcbDebit, "补扣小额账户管理费", "-1", "fee"),
            (CcbDebit, "小额账户管理费", "-1", "fee"),
            (CcbDebit, "ATM取款", "-9", "withdrawal_out"),
            (CcbDebit, "ATM存款", "9", "transfer_in"),
            (IcbcDebit, "无卡支付", "-9", "consumption"),
            (IcbcDebit, "缴费", "-9", "consumption"),
            (IcbcDebit, "网转", "-9", "transfer_out"),
            (IcbcDebit, "网转", "9", "transfer_in"),
            (IcbcDebit, "转帐", "9", "transfer_in"),
            (IcbcDebit, "ATM存款", "9", "transfer_in"),
            (IcbcDebit, "预约取现", "-9", "withdrawal_out"),
            (IcbcDebit, "撤销交易", "9", "reversal"),
            (IcbcCredit, "转帐收入", "9", "transfer_in"),
        ] {
            let parsed = row(summary, "", amount);
            let kind = classify(source, &parsed, amount.starts_with('-'))
                .unwrap_or_else(|| panic!("{source:?} {summary}"));
            assert_eq!(kind.record_type, expected, "{summary}");
            assert_eq!(kind.record_subtype, of(expected).record_subtype);
        }
        for (source, summary, amount) in [
            (CcbDebit, "代理收款", "-1"),
            (CcbDebit, "充值", "1"),
            (CcbDebit, "小额账户管理费", "1"),
            (CcbDebit, "ATM取款", "1"),
            (CcbDebit, "ATM存款", "-1"),
            (CcbDebit, "无卡自助交易备注", "-1"),
            (IcbcDebit, "无卡支付", "1"),
            (IcbcDebit, "预约取现", "1"),
            (IcbcDebit, "金融付款", "-1"),
            (IcbcDebit, "充值", "-1"),
            (IcbcCredit, "缴费", "-1"),
            (IcbcCredit, "转帐收入", "-1"),
        ] {
            let parsed = row(summary, "无卡支付缴费转帐提现", amount);
            assert!(
                classify(source, &parsed, amount.starts_with('-')).is_none(),
                "{summary}"
            );
        }
    }

    #[test]
    fn signed_amount_and_free_text_do_not_establish_a_business_type() {
        for amount in ["-28", "28", "0"] {
            let mut parsed = row("业务办理", "消费或收入", amount);
            parsed.direction = if amount.starts_with('-') {
                "支出"
            } else {
                "收入"
            }
            .into();
            let mut document = crate::ParsedDocument {
                source_type: Some(SourceType::IcbcDebit),
                rows: vec![parsed],
                ..Default::default()
            };
            classify_document(SourceType::IcbcDebit, &mut document);
            let result = &document.rows[0];
            assert_eq!(result.issue, None);
            assert_eq!(result.amount, amount);
            assert!(result.record_type.is_empty() && result.record_subtype.is_empty());
        }
    }

    #[test]
    fn bank_summaries_map_to_types_with_valid_subtypes() {
        assert_eq!(
            classify(
                SourceType::IcbcDebit,
                &row("银联入账", "银联入账", "100"),
                false
            )
            .unwrap()
            .record_type,
            "transfer_in"
        );
        assert_eq!(
            classify(SourceType::IcbcDebit, &row("利息", "利息", "1.88"), false)
                .unwrap()
                .record_type,
            "interest"
        );
        assert_eq!(
            classify(
                SourceType::IcbcDebit,
                &row("银转证", "银转证", "-5000"),
                true
            )
            .unwrap()
            .record_type,
            "investment_out"
        );
        assert_eq!(
            classify(SourceType::IcbcDebit, &row("退货", "", "28"), false)
                .unwrap()
                .record_type,
            "refund"
        );
    }

    #[test]
    fn remittance_uses_bank_summary_and_requires_explicit_exchange_evidence() {
        for source in [SourceType::CcbDebit, SourceType::IcbcDebit] {
            for (summary, amount, kind, subtype) in [
                ("跨境汇款", "-28", "transfer_out", "cross_border_remittance"),
                (
                    "外币跨境汇款",
                    "28",
                    "transfer_in",
                    "cross_border_remittance",
                ),
                ("跨境汇款手续费", "-2", "fee", "not_applicable"),
                ("跨境汇款购汇", "-28", "fx_out", "currency_exchange"),
                ("跨境汇款汇兑", "28", "fx_in", "currency_exchange"),
                ("外币汇款", "-28", "transfer_out", "ordinary_transfer"),
            ] {
                let input = row(summary, "跨境汇款", amount);
                let result = classify(source, &input, amount.starts_with('-')).unwrap();
                assert_eq!(
                    (result.record_type, result.record_subtype),
                    (kind, subtype),
                    "{summary}"
                );
            }
        }
    }

    #[test]
    fn bank_transfer_summary_accepts_both_spellings() {
        for summary in ["转账", "转帐"] {
            let incoming = row(summary, "", "12302.04");
            assert_eq!(
                classify(SourceType::IcbcCredit, &incoming, false)
                    .unwrap()
                    .record_type,
                "transfer_in"
            );
            let outgoing = row(summary, "", "-12302.04");
            assert_eq!(
                classify(SourceType::IcbcDebit, &outgoing, true)
                    .unwrap()
                    .record_type,
                "transfer_out"
            );
        }
        let purchase = row("商户消费", "朋友转账", "-28");
        assert_eq!(
            classify(SourceType::Wechat, &purchase, true)
                .unwrap()
                .record_type,
            "consumption"
        );
        let unrelated = row("普通入金", "转帐", "28");
        assert_eq!(
            classify(SourceType::IcbcCredit, &unrelated, false)
                .unwrap()
                .record_type,
            "income"
        );
    }

    #[test]
    fn refund_uses_statement_type_or_status() {
        let mut income = row("", "此活动不退款", "28");
        income.category = "其他收入".into();
        assert_eq!(
            classify(SourceType::Alipay, &income, false)
                .unwrap()
                .record_type,
            "income"
        );
        income.status = "退款成功".into();
        assert_eq!(
            classify(SourceType::Alipay, &income, false)
                .unwrap()
                .record_type,
            "refund"
        );
        income.note = "冲正说明".into();
        assert_eq!(
            classify(SourceType::Alipay, &income, false)
                .unwrap()
                .record_type,
            "refund"
        );
        income.category = "转账红包".into();
        assert_eq!(
            classify(SourceType::Alipay, &income, false)
                .unwrap()
                .record_type,
            "transfer_reversal"
        );
        assert_eq!(
            classify(
                SourceType::Wechat,
                &row("其他收入", "退款活动", "28"),
                false
            )
            .unwrap()
            .record_type,
            "income"
        );
        assert_eq!(
            classify(SourceType::Wechat, &row("转账退回", "", "28"), false)
                .unwrap()
                .record_type,
            "transfer_reversal"
        );
        assert_eq!(
            classify(SourceType::Wechat, &row("红包退款", "", "28"), false)
                .unwrap()
                .record_type,
            "transfer_reversal"
        );
    }
}
