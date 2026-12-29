/// 手工转账的两端共用子类型，方向由端点角色确定。
pub struct TransferTypes {
    pub outgoing: &'static str,
    pub incoming: &'static str,
    pub subtype: &'static str,
}

impl TransferTypes {
    pub fn classify(exchange: bool, involves_loan: bool) -> Self {
        if exchange {
            Self {
                outgoing: "fx_out",
                incoming: "fx_in",
                subtype: "currency_exchange",
            }
        } else if involves_loan {
            Self {
                outgoing: "repayment",
                incoming: "repayment",
                subtype: "credit_repayment",
            }
        } else {
            Self {
                outgoing: "transfer_out",
                incoming: "transfer_in",
                subtype: "ordinary_transfer",
            }
        }
    }
}
