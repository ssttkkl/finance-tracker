//! 工作区 DTO。

use serde::{Deserialize, Serialize};

pub const WORKSPACE_HEADER: &str = "x-ft-workspace-id";

#[derive(Debug, Clone, Serialize)]
pub struct WorkspaceSummary {
    pub id: String,
    pub name: String,
    pub role: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct CreateWorkspaceRequest {
    pub name: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct RenameWorkspaceRequest {
    pub name: String,
}
