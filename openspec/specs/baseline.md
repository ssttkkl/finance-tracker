# 当前实现边界与待定差异

[返回规格总览](README.md)

本页依据 `rough-ostrich` 的 `e8c7e72e6` 和同一工作树。已确定的调整在对应变更中落实，未决定的差异保留主规格验收要求。实现差异和待定取舍分开列出，未提交内容见[在途行为](#工作树中的在途行为)。源码可见范围不代表已部署或通过实机验证。

## 账单与转账

### 现金流水类型

[导入规则](import/statement-import/spec.md)要求跳过能定位到单行的数据异常，在处理明细中说明原因。[流水分类](cash-ledger/cash-record-classification/spec.md)另有一类有效交易，来源可辨认，但证据不足以确定业务类型。这类流水应保留为待确认草稿，排除统计。

[来源分类](../../compose/rust/crates/ft-import/src/record_type.rs)先排除已标记异常的行。其余行未命中来源规则时，按负数判为消费，其他金额判为收入。该分支没有单独标记类型待确认。[导入计划](../../compose/rust/crates/ft-server/src/import.rs)若无其他草稿或跳过原因，可将其正式入账，影响收支汇总。验收时需分别检查异常行、类型待确认的有效行和来源明确的普通收支。

### 转账建议与对方账号

[对方账号匹配](cash-ledger/counterparty-account-transfer-matching/spec.md)要求先用转出方的合法账号证据限定候选，排除已登记但明确不匹配的账户。仅目标唯一时可使用最长 7 天的窗口，并按时间差全局分配。同币种精确等额，跨币种不比较面额。[人工关联](cash-ledger/transaction-relations/spec.md)另按关系的共同硬约束判断。

[来源账户预选](../../compose/rust/crates/ft-server/src/import/context.rs)会查本人账号和尾号。[导入后的单对建议](../../compose/rust/crates/ft-server/src/relation.rs)没有读取这些登记信息或转出方的对方账号属性。它从未占用的正式单笔流水中，按转账、提现或还款角色、相反方向、同币种、等绝对金额和转出后 72 小时以内筛选。交易对方去掉首尾空白并转成小写后必须相同，双方为空也相同。每次从当前可选项中按时间就近取一笔，同一时刻按 ID 排序，结果仅为待确认建议。

因此，已登记且明确不匹配的账户仍可能被推荐，唯一账号对应的异名、跨币种或较晚到账流水可能被遗漏。缺少可用账号证据时，已确定按 72 小时内同币种等额、方向和类型合规的条件，只给待确认建议。同名仅辅助排序，空白不加分。

## 认证与工作区

### 注册反馈

[认证规格](authentication/user-workspace-access/spec.md)要求错误响应不泄露账户是否存在。[注册接口](../../compose/rust/crates/ft-server/src/auth.rs)成功时直接建立会话，重复邮箱返回 409 和 `auth_email_unavailable`，可据此识别已注册邮箱。已确定保留注册后直接登录，允许识别重复注册。

未知邮箱和错误密码的登录响应均为 401 和 `auth_invalid_credentials`，未知邮箱路径跳过密码验证。[客户端提示](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/App.kt)匹配的是 `invalid_credentials`，真实登录失败可能显示通用错误。[Web 测试替身](../../compose/qa/web/tests/compose-fixtures.ts)使用后一个错误码，不能证明真实接口提示正确。

### 默认工作区归属

[归属规则](authentication/user-workspace-access/spec.md)要求指定管理员首次注册时原子地建立或保留既有 `default` 工作区的管理员关系。[注册流程](../../compose/rust/crates/ft-server/src/auth.rs)按规范化邮箱判定资格，未验证邮箱归属。已有该工作区时，先注册指定地址的人可能取得管理权限。

用户、成员关系和会话分步写入，没有共同事务。成员写入失败可能留下已注册但没有权限的用户，重试注册受邮箱唯一性限制，登录不会补建成员。已确定删除指定邮箱授权，沿用工作区创建和邀请流程。

## 投资相关接口

以下仅记录现状。投资功能暂停开发。

### 银证转账

[候选扫描](../../compose/rust/crates/ft-server/src/legacy_write.rs)从现金投资转入、转出与同币种投资事件的组合中，按 ID 取前 500 对。事件优先取付出金额，缺失时取换入金额。双方金额去掉负号后按文本比较，只生成待确认项。扫描没有完整限制外部资金类型、方向及 UTC 日期窗口，可能误选或漏选。候选写入、版本递增和收据保存也没有共同事务。[银证转账规格](investment/cash-investment-funding-relations/spec.md)中的唯一自动确认和受限机构例外仍未落实。

### 投资同步

[操作同步](../../compose/rust/crates/ft-server/src/legacy_write.rs)在写入前拒绝含 `transfer` 的请求。每个 `investment_import` 独立提交，后项失败时前项可能已保存。其他类型会跳过，但仍计入 `applied`。该数值不能解释为成功导入笔数。外层操作列表的事务和计数口径需与[单批事件](investment/investment-event-model/spec.md)的整批回滚要求分开判断。[连接器同步](import/investment-connector-sync/spec.md)另有拉取活动和按业务身份去重的要求，保存游标不足以证明已接入。

### 投资事件

[批量写入](../../compose/rust/crates/ft-server/src/invest/batch.rs)在字段缺失时将时间、币种和类型分别补为 Unix 纪元、CNY 和 `funding`，子类型取该类型允许列表首项。[单笔请求](../../compose/rust/crates/ft-server/src/main.rs)要求提供类型和时间，币种缺失时请求结构使用空串。两者对缺失事实处理不同，可能改变资金归属及持仓重放结果。需按[事件模型](investment/investment-event-model/spec.md)分别查验必填事实、金额方向和重放结果。

## 部署诊断

[Web 认证诊断](../../compose/shared/src/wasmJsMain/kotlin/com/finance/tracker/data/BrowserAuthDiagnostics.kt)读取 `X-Request-ID`，[启动脚本](../../compose/webApp/src/wasmJsMain/resources/startup.js)仅记录符合格式的编号。[Rust 入口](../../compose/rust/crates/ft-server/src/main.rs)记录请求方法和路由模板，跨域显式暴露的响应头只有助手轮次头。[导入诊断](../../compose/rust/crates/ft-server/src/import/diagnostic.rs)单独采集调用帧。

当前未见服务端统一生成和返回请求编号、按编号关联安全日志与异常帧、配置后上报未预期异常的完整实现。[部署诊断验收](shared/deployment-diagnostics/spec.md)需要同一次请求的浏览器和服务端证据，存活检查无法覆盖。部署层是否额外提供编号尚未实测。

## 工作树中的在途行为

| 入口 | 工作树可见范围 | 尚不能作为已交付行为的部分 |
|---|---|---|
| [在线客户端](../changes/compose-online-client/proposal.md) | 未提交的[新增关联预览](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashDetailRelations.kt)检查两端流水、修订及选中的支付项。无法对应时阻止确认，仅在任一侧有多个支付项时展示选择摘要。 | 多支付项展示仍待确认。已提交的联合建议整组拒绝不依赖此调整。 |
| [投资组合](investment/portfolio-valuation/spec.md) | [行情模块](../../compose/rust/crates/ft-market/src/)已有证券、加密资产及汇率报价实现。多来源调度和适配改动未提交，预测市场的 `prediction.rs` 和同名子目录尚未跟踪。 | [组合接口](../../compose/rust/crates/ft-server/src/legacy.rs)按账户、币种和类型累加付出、换入及费用。`total` 不能作为持仓市值，刷新时间也不能作为行情时间。 |

[客户端性能变更](../changes/add-client-operations-performance-gate/proposal.md)仍以 CLI 加密 SQLite、整份快照及本地增量刷新为前提，与当前在线读取方式不同。其离线场景不适用于当前 CLI，归档前需要重新确定性能验证对象。

## 查阅已接入的路径

- [账单更新](import/statement-import/spec.md#scenario-再次导入已有正式流水的账单变化)已接入 Rust、CLI 和 Compose。[来源更新](../../compose/rust/crates/ft-server/src/import/updates.rs)只在可靠交易号、固定入账事实和来源列一致时比较变化。确认后更新原流水，保留手工修改的收支内容。独立流水可在 Compose 选择稍后处理。
- [联合关联建议](cash-ledger/transaction-relations/spec.md#scenario-固定成员的联合建议已失效)成员完整但不能再接受时，可用当前版本整组拒绝，保留原流水。
- [服务端启动](shared/kotlin-backend-parity/spec.md)与[数据库版本](shared/runtime-database/spec.md)适用于当前 Rust 镜像。[部署配置](../../render.yaml)与[本地编排](../../compose.yaml)使用同一服务端构建。
- [账本分区读取](shared/ledger-snapshot-sync/spec.md)、[收支列表](cash-ledger/cash-ledger-browser/spec.md)和[命令行](shared/ledger-cli/spec.md)分别约束原始分区、收支投影和终端操作。各入口的游标和数量限制不能混用。
- [现金来源](import/local-import-pipeline/spec.md)以[解析器支持的渠道](../../compose/rust/crates/ft-import/src/lib.rs)为准。工银亚洲活期账户和券商文件未接入该入口。[账户独立操作](accounts/multi-currency-accounts/spec.md)与[最终导入事务](import/statement-import/spec.md)各自生效。
