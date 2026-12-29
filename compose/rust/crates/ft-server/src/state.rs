//! 应用状态。

use std::sync::Arc;

use ft_store::Db;

use crate::config::Config;

#[derive(Clone)]
pub struct AppState {
    pub db: Db,
    pub config: Arc<Config>,
    pub drafts: crate::cash_page::draft::Store,
    pub previews: crate::import::jobs::Queue,
    pub staging: crate::import::Staging,
}
