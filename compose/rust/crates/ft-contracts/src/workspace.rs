//! 工作区 DTO。

use serde::Deserialize;

pub const WORKSPACE_HEADER: &str = "x-ft-workspace-id";

pub use crate::auth::{CreateWorkspaceRequest, WorkspaceSummary};

#[derive(Debug, Clone, Deserialize)]
pub struct RenameWorkspaceRequest {
    pub name: String,
}
