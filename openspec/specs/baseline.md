# 当前实现边界与待定差异

[返回规格总览](README.md)

本页以 `37cdc1cb0` 及其工作树为基线。主规格描述已接入的行为和验收要求。标为未接入的场景只在对应入口接通后适用。以下差异保留原验收要求，代码现状不能直接作为放宽要求的依据。这里记录源码可见的行为，不代表已部署或通过实机验证。

## 需要决定的差异

| 规格 | 当前实现及影响 | 待定问题 |
|---|---|---|
| [认证错误](authentication/user-workspace-access/spec.md) | [注册与登录](../../compose/rust/crates/ft-server/src/auth.rs)对重复注册返回 409 和 `auth_email_unavailable`。登录才统一返回 401。注册反馈能区分邮箱是否已用。 | 注册是否也要隐藏邮箱存在性？ |
| [默认工作区归属](authentication/user-workspace-access/spec.md) | [注册](../../compose/rust/crates/ft-server/src/auth.rs)依次保存用户、处理指定管理员归属和创建会话。后续失败时没有覆盖三步的共同事务。 | 创建用户后归属失败时应整体回滚，还是提供可重复的补救操作？ |
| [现金流水类型](cash-ledger/cash-record-classification/spec.md) | [来源分类](../../compose/rust/crates/ft-import/src/record_type.rs)在无行错误且结构化规则未命中时，可能按负数判消费、其余判收入。未确定的流水可能直接参与统计。 | 证据不足时是否一律保留草稿？ |
| [对方账号匹配](cash-ledger/counterparty-account-transfer-matching/spec.md) | [单对转账建议](../../compose/rust/crates/ft-server/src/relation.rs)按同币种、等绝对金额、相反方向、规范化交易对方相同和转出后 72 小时内筛选。该路径无法覆盖唯一账号匹配的 7 天窗口、跨币种及排除已知不匹配账号的全部场景。 | 账号证据与一般候选规则如何排序？ |
| [银证转账](investment/cash-investment-funding-relations/spec.md) | [扫描](../../compose/rust/crates/ft-server/src/legacy_write.rs)按 ID 顺序取前 500 对同币种组合，再比较去掉负号的金额文本，只生成待核对项。未完整限制外部资金类型、方向和 UTC 日期窗口，可能漏选或误选。 | 是否保留唯一自动确认及机构例外？ |
| [投资同步](import/investment-connector-sync/spec.md) | [操作同步](../../compose/rust/crates/ft-server/src/legacy_write.rs)预检拒绝 `transfer`，逐项提交 `investment_import`，其他项可能跳过且计入 `applied`。后项失败时前项可能已保存。 | 操作同步与连接器是否应共用整批事务和成功计数？ |
| [投资事件](investment/investment-event-model/spec.md) | [批量入口](../../compose/rust/crates/ft-server/src/invest/batch.rs)缺少时间、币种或类型时分别默认 Unix 纪元、CNY、`funding`。缺失事实可能变成确定值。 | 哪些字段必须显式提供？ |
| [部署诊断](shared/deployment-diagnostics/spec.md) | [Rust 入口](../../compose/rust/crates/ft-server/src/main.rs)未能核实完整请求编号、关联日志和脱敏异常帧链路。存活检查成功无法证明诊断链路可用。 | 由服务还是部署层提供关联证据？ |

## 工作树中的在途行为

| 入口 | 工作树可见范围 | 尚不能作为已交付行为的部分 |
|---|---|---|
| [账单更新](../changes/rust-server-migration/specs/import/statement-import/spec.md) | 未提交的[来源更新](../../compose/rust/crates/ft-server/src/import/)（`updates.rs`）区分新增、更新和稍后处理。可靠交易号与关键事实一致时才考虑更新，保留手工修改的备注和交易对方。 | 单成员且没有补丁的更新才可稍后处理。来源列变化会影响冲突判定，不能推广为任意同号覆盖。 |
| [在线客户端](../changes/compose-online-client/proposal.md) | 未提交的[关联详情](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashDetailRelations.kt)在双方和已选组成项可确定时显示新增关联，仅在任一侧有多个组成项时显示选择摘要。 | 未确认所有平台的交互表现。在线接入不等于全部旧离线场景均可用。 |
| [投资组合](investment/portfolio-valuation/spec.md) | [行情模块](../../compose/rust/crates/ft-market/src/)含未提交的证券、加密资产及预测市场报价代码，其中 `prediction.rs` 和同名子目录尚未跟踪。 | 组合刷新未接通估值。行情查询不代表投资活动已同步。 |

[客户端性能变更](../changes/add-client-operations-performance-gate/proposal.md)仍以 CLI 加密 SQLite、整份快照及本地增量刷新为前提，与当前在线读取方式不同。其离线场景不适用于当前 CLI，归档前需要重新确定性能验证对象。

## 查阅已接入的路径

- [服务端启动](shared/kotlin-backend-parity/spec.md)与[数据库版本](shared/runtime-database/spec.md)适用于当前 Rust 镜像。[部署配置](../../render.yaml)与[本地编排](../../compose.yaml)使用同一服务端构建。
- [账本分区读取](shared/ledger-snapshot-sync/spec.md)、[收支列表](cash-ledger/cash-ledger-browser/spec.md)和[命令行](shared/ledger-cli/spec.md)分别约束原始分区、收支投影和终端操作。各入口的游标和数量限制不能混用。
- [现金来源](import/local-import-pipeline/spec.md)以[解析器支持的渠道](../../compose/rust/crates/ft-import/src/lib.rs)为准。工银亚洲活期账户和券商文件未接入该入口。[账户独立操作](accounts/multi-currency-accounts/spec.md)与[最终导入事务](import/statement-import/spec.md)各自生效。
