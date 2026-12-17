use super::{snapshot::Snapshot, ApiResult, AppState, Json, ReadWorkspace, State};
use ft_contracts::cash_ledger::*;

pub(crate) async fn account_list(
    state: &AppState,
    access: &crate::workspace_access::WorkspaceAccess,
    view: &str,
) -> ft_core::FtResult<Vec<AccountReference>> {
    let (mut tx, _) = access.begin_read(state).await?;
    let items = match view {
        "cash" => Snapshot::cash_accounts(&mut tx, &access.workspace).await?,
        "investment" => Snapshot::investment_accounts(&mut tx, &access.workspace).await?,
        _ => return Err(ft_core::FtError::bad_request("invalid_filter")),
    };
    tx.commit().await?;
    let (check, _) = access.begin_read(state).await?;
    check.commit().await?;
    Ok(items)
}

pub(crate) async fn cash_catalog(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
) -> ApiResult<CashCatalog> {
    let (mut tx, _) = access.begin_read(&state).await?;
    let (revision, accounts) = Snapshot::directory_rows(&mut tx, &access.workspace).await?;
    let mut data = Snapshot::default();
    data.load_categories(&mut tx, &access.workspace).await?;
    tx.commit().await?;
    let items = data
        .catalog
        .iter()
        .map(|id| {
            let item = &data.categories[id];
            CatalogCategory {
                id: id.clone(),
                name: item.name.clone(),
                parent_id: item.parent_id.clone(),
                ancestors: item.path[..item.path.len() - 1].to_vec(),
                description: item.description.clone(),
                sort_order: item.sort_order,
                depth: item.depth,
                revision,
            }
        })
        .collect();
    Ok(Json(CashCatalog {
        accounts,
        categories: CatalogCategories { revision, items },
        options: options(),
    }))
}

fn option(value: &str, label: &str) -> SimpleOption {
    SimpleOption {
        value: value.into(),
        label: label.into(),
    }
}

fn options() -> LedgerOptions {
    let record_types = [
        ("consumption", "消费"),
        ("refund", "退款"),
        ("reversal", "冲正"),
        ("transfer_reversal", "转账退回"),
        ("withdrawal_in", "提现入账"),
        ("withdrawal_out", "提现"),
        ("transfer_in", "转账入账"),
        ("transfer_out", "转账转出"),
        ("repayment", "还款"),
        ("income", "收入"),
        ("investment_in", "投资转入"),
        ("investment_out", "投资转出"),
        ("interest", "利息"),
        ("fee", "费用"),
        ("fx_in", "换汇转入"),
        ("fx_out", "换汇转出"),
        ("other", "其他"),
    ]
    .into_iter()
    .map(|(value, label)| RecordTypeOption {
        value: value.into(),
        label: label.into(),
        subtypes: match value {
            "transfer_in" | "transfer_out" => vec![
                option("ordinary_transfer", "普通转账"),
                option("cross_border_remittance", "跨境汇款"),
                option("internal_account_transfer", "账户间转账"),
            ],
            "fx_in" | "fx_out" => vec![option("currency_exchange", "币种兑换")],
            "repayment" => vec![option("credit_repayment", "信用卡还款")],
            "withdrawal_in" | "withdrawal_out" => vec![option("withdraw_to_bank", "提现到银行")],
            _ => vec![option("not_applicable", "")],
        },
    })
    .collect();
    LedgerOptions {
        record_types,
        relation_types: vec![
            option("payment_mirror", "同笔支付"),
            option("transfer_pair", "个人转账"),
            option("refund_offset", "退款冲销"),
        ],
    }
}
