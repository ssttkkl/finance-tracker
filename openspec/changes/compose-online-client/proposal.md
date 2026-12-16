## Why

Rust 已接管服务端与 CLI，Compose 仍从本地账本计算核对结果、流水和投资汇总。用户确认沿用 Compose，在三个平台逐项改为直接请求 Rust，保留既有业务功能。

## What Changes

- 按现金导入、收支查询与编辑、关联核对、投资和其他账本操作逐项核验并切换。先补服务端缺口，所有调用方切换后删除旧链路。
- **BREAKING** 正式客户端不再提供离线计算和离线写入。直接发送请求，发送失败提示“网络异常”。
- 验收要求 Web、Android、iOS 使用相同业务合同，核对、金额、筛选、分页、关系、写入和收据恢复与原有行为一致。无需重写界面、增加联网探测或更换 UI 框架。

## Capabilities

### Modified Capabilities

- `shared/client-operations` 规定 Compose 在线请求、计算归属及失败边界。

- `cash-ledger/cash-ledger-browser` 由 Rust 在同一版本上计算收支列表、筛选、月度汇总和详情。

## Impact

涉及 compose/shared、client-operations、business-domain、cashImportWorker 与 Rust HTTP 接口。服务端既有合同缺陷在 rust-server-migration 修复。切换前逐项核对主规格，按实际变动补齐对应业务 delta。显式演示环境不接触真实账本。
