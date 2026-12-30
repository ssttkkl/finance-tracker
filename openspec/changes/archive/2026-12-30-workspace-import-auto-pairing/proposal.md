## Why
用户希望逐笔核对收支，避免导入时自动合并或生成待处理建议。

## What Changes
管理页提供默认开启的个人开关。关闭后新预览不发现关系，确认不补扫。已有预览沿用生成时的值。保留手动搜索、已有关系、来源去重和分类。不改投资、配对算法或权限。

## Capabilities
### Modified Capabilities
- workspace/workspace-management
- cash-ledger/transaction-relations
- shared/runtime-database

## Impact
三端共用 Compose 管理页，Rust 身份接口和导入计划，双后端成员表。以用户和工作区隔离、预览一致性、关闭后无新建议及可手动关联为验收条件。
