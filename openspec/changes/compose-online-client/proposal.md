## Why

Rust 已接管服务端与 CLI。Compose 的正式客户端在三个平台逐项改为直接请求 Rust，保留既有业务功能。

## What Changes

- 本轮完成现金导入、收支查询与编辑、关联、分类、账户、工作区和会话等非投资流程。先补服务端缺口，各端切换后删除不再调用的非投资链路。投资列表、持仓、行情和投资导入留待后续，不删除其仍需使用的共享能力。
- **BREAKING** 正式客户端不再提供离线计算和离线写入。直接发送请求，发送失败提示“网络异常”。
- 验收要求 Web、Android、iOS 使用相同业务合同，核对、金额、筛选、分页、关系、写入和收据恢复与原有行为一致。无需重写界面、增加联网探测或更换 UI 框架。

## Capabilities

### Modified Capabilities

- `shared/offline-ledger-cache` 移除全量账本缓存、本地汇总与离线访问，保留记账恢复记录和助手对话的隔离、加密与清理要求。

- `shared/client-operations` 规定 Compose 在线请求、计算归属及失败边界。

- `cash-ledger/cash-ledger-browser` 由 Rust 在同一版本上计算收支列表、筛选、月度汇总和详情。

## Impact

涉及 compose/shared、client-operations、business-domain、cashImportWorker 与 Rust HTTP 接口。服务端既有合同缺陷在 rust-server-migration 修复。切换前逐项核对主规格，按实际变动补齐对应业务 delta。显式演示环境不接触真实账本。
