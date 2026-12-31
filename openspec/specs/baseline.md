# 当前实现边界与待定差异

[返回规格总览](README.md)

本页依据 `rough-ostrich` 分支与同一工作树。已确定的调整在对应变更中落实，未决定的差异保留主规格验收要求。实现差异和待定取舍分开列出，未提交内容见[在途行为](#工作树中的在途行为)。源码可见范围不代表已部署或通过实机验证。

## 账单与转账

### 现金流水类型

[来源分类](../../rust/crates/ft-import/src/record_type.rs)和[导入计划](../../rust/crates/ft-server/src/import.rs)区分[异常行](import/statement-import/spec.md)和[缺少类型的有效交易](cash-ledger/cash-record-classification/spec.md)。前者跳过并说明原因，后者保留原金额和币种，类型留空，存为草稿且不计入统计。完整对方账号仅随预览详情返回。

### 转账建议与对方账号

[自动建议](../../rust/crates/ft-server/src/relation/transfers.rs)按[登记账号](cash-ledger/counterparty-account-transfer-matching/spec.md)排除明确不符的账户。唯一目标可在转出后 7 天内匹配，跨币种不比较面额。缺少可靠归属时仅在 72 小时内建议同币种等额、方向和类型合规的转账。非空同名只辅助排序。两种情况都要手动确认。[人工关联](cash-ledger/transaction-relations/spec.md)另按关系的共同约束判断。

### 同笔支付和原路退回

[导入匹配](../../rust/crates/ft-server/src/relation.rs)按[交易关联规则](cash-ledger/transaction-relations/spec.md)处理全额退款和微信原路退回。原订单双向唯一、金额和来源一致且关联校验通过时默认抵扣。已有决定的历史流水仍参与订单和同笔支付的唯一性判断。同批更新账单内容时按更新后的信息判断。手填内容冲突时保留建议。平台原订单唯一的部分退款逐笔给出建议，合计超过可抵扣金额时不自动挑选。普通消费缺少原订单证据时只给建议，微信转账或红包退回缺少明确原交易编号时不配对。

[同笔支付](../../rust/crates/ft-server/src/relation/mirrors.rs)要求同账户、同卡、同日、同币种、等额，双方候选唯一，且商户相同或支付凭证一致。证据和手填值无冲突时自动合并，保留两条原始流水。若一侧有多笔可选消费，另一侧只有一笔，导入后可从单笔一侧[选择备选](../../rust/crates/ft-server/src/cash_page/draft/addition/suggestion/alternatives.rs)。两侧都有多笔时，优先推荐同卡且支付凭证或商户能对应的组合。可以分别接受或拒绝，拒绝后可重新选择流水。暂不支持在同一建议中切换整套配对。

同笔支付和全额退款建议可以同时保留，确认前各渠道独立核对退款。已有单笔全额抵扣时，后到的消费仍可提示合并。两侧都全退时，先保留各自抵扣，避免只合并消费造成重复退款。工行信用卡和平台的四笔记录只有在两端都符合[完整组合的证据要求](cash-ledger/transaction-relations/spec.md)时才可以按渠道前缀核对退款，剩余部分须一起确认。

确认同笔支付后收到退款时，[退款匹配](../../rust/crates/ft-server/src/relation/events.rs)可使用两边的证据，共用一份可退金额。平台和银行的退款均已确认或在本次导入接受时，[整组合并](../../rust/crates/ft-server/src/relation/joint.rs)要求消费和退款分别唯一对应并通过同笔支付校验。部分退款只给建议。同批或分批补齐多笔退款后，消费和各笔退款都通过检查才整组合并。若消费已提前合并，两份退款的原订单和同笔支付证据都通过后，接受两边的抵扣只计一次。未接受的部分在详情整组决定。消费尚未合并时，若当次导入可确定完整方案且没有拒绝项，未决定的抵扣和同笔支付可在详情[整组处理](../../rust/crates/ft-server/src/cash_page/draft/addition/suggestion/joint.rs)。已单独接受的抵扣不随该组拒绝或解除。前批仍有效的独立退款建议可随本次补齐的另一侧一起处理。先前的接受、拒绝和已有分组保持不变，旧账不自动重算。

## 认证与工作区

### 注册反馈

[注册接口](../../rust/crates/ft-server/src/auth.rs)在一个事务中创建用户和会话，成功后直接登录。重复邮箱返回 409 和 `auth_email_unavailable`，可识别已注册邮箱。未知邮箱和错误密码登录均返回 401 和 `invalid_credentials`。

### 默认工作区归属

[工作区归属](authentication/user-workspace-access/spec.md)取决于创建或接受邀请。注册不授予既有工作区权限，不修改既有成员。

## 投资相关接口

以下仅记录现状。投资功能暂停开发。

### 银证转账

[候选扫描](../../rust/crates/ft-server/src/legacy_write.rs)从现金投资转入、转出与同币种投资事件的组合中，按 ID 取前 500 对。事件优先取付出金额，缺失时取换入金额。双方金额去掉负号后按文本比较，只生成待确认项。扫描没有完整限制外部资金类型、方向及 UTC 日期窗口，可能误选或漏选。候选写入、版本递增和收据保存也没有共同事务。[银证转账规格](investment/cash-investment-funding-relations/spec.md)中的唯一自动确认和受限机构例外仍未落实。

### 投资同步

[操作同步](../../rust/crates/ft-server/src/legacy_write.rs)在写入前拒绝含 `transfer` 的请求。每个 `investment_import` 独立提交，后项失败时前项可能已保存。其他类型会跳过，但仍计入 `applied`。该数值不能解释为成功导入笔数。外层操作列表的事务和计数口径需与[单批事件](investment/investment-event-model/spec.md)的整批回滚要求分开判断。[连接器同步](import/investment-connector-sync/spec.md)另有拉取活动和按业务身份去重的要求，保存游标不足以证明已接入。

### 投资事件

[批量写入](../../rust/crates/ft-server/src/invest/batch.rs)在字段缺失时将时间、币种和类型分别补为 Unix 纪元、CNY 和 `funding`，子类型取该类型允许列表首项。[单笔请求](../../rust/crates/ft-server/src/main.rs)要求提供类型和时间，币种缺失时请求结构使用空串。两者对缺失事实处理不同，可能改变资金归属及持仓重放结果。需按[事件模型](investment/investment-event-model/spec.md)分别查验必填事实、金额方向和重放结果。

## 部署诊断

[Rust 请求诊断](../../rust/crates/ft-server/src/diagnostics.rs)生成 `X-Request-ID`，允许跨域读取，按路由模板记录状态、耗时和版本。[Web 认证诊断](../../compose/shared/src/wasmJsMain/kotlin/com/finance/tracker/data/BrowserAuthDiagnostics.kt)和[启动脚本](../../compose/webApp/src/wasmJsMain/resources/startup.js)按同一请求编号定位登录结果。响应前未处理的 panic 返回固定 500，日志使用有界代码符号。独立后台任务、已经开始返回的流和进程终止不属于请求恢复范围。

[部署诊断](shared/deployment-diagnostics/spec.md)中的服务端错误上报只用本机接收端验证。真实接收方和生产代理的响应头仍需部署时检查，见[排查步骤](../../compose/README.md#部署后排查)。

## 工作树中的在途行为

| 入口 | 工作树可见范围 | 尚不能作为已交付行为的部分 |
|---|---|---|
| [在线客户端](../changes/archive/2026-12-29-compose-online-client/proposal.md) | 未提交的[新增关联预览](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashDetailRelations.kt)检查两端流水、修订及选中的支付项。无法对应时阻止确认，仅在任一侧有多个支付项时展示选择摘要。 | 多支付项展示仍待确认。已提交的联合建议整组拒绝不依赖此调整。 |
| [投资组合](investment/portfolio-valuation/spec.md) | [行情模块](../../rust/crates/ft-market/src/)已有证券、加密资产及汇率报价实现。多来源调度和适配改动未提交，预测市场的 `prediction.rs` 和同名子目录尚未跟踪。 | [组合接口](../../rust/crates/ft-server/src/legacy.rs)按账户、币种和类型累加付出、换入及费用。`total` 不能作为持仓市值，刷新时间也不能作为行情时间。 |

[客户端性能变更](../changes/add-client-operations-performance-gate/proposal.md)仍以 CLI 加密 SQLite、整份快照及本地增量刷新为前提，与当前在线读取方式不同。其离线场景不适用于当前 CLI，归档前需要重新确定性能验证对象。

## 查阅已接入的路径

- [账单更新](import/statement-import/spec.md#scenario-再次导入已有正式流水的账单变化)已接入 Rust、CLI 和 Compose。[来源更新](../../rust/crates/ft-server/src/import/updates.rs)只在可靠交易号、固定入账事实和来源列一致时比较变化。确认后更新原流水，保留手工修改的收支内容。独立流水可在 Compose 选择稍后处理。
- [联合关联建议](cash-ledger/transaction-relations/spec.md#scenario-固定成员的联合建议已失效)成员完整但不能再接受时，可用当前版本整组拒绝，保留原流水。
- [服务端启动](shared/kotlin-backend-parity/spec.md)与[数据库版本](shared/runtime-database/spec.md)适用于当前 Rust 镜像。[部署配置](../../render.yaml)与[本地编排](../../compose.yaml)使用同一服务端构建。
- [账本分区读取](shared/ledger-snapshot-sync/spec.md)、[收支列表](cash-ledger/cash-ledger-browser/spec.md)和[命令行](shared/ledger-cli/spec.md)分别约束原始分区、收支投影和终端操作。各入口的游标和数量限制不能混用。
- [现金来源](import/local-import-pipeline/spec.md)以[解析器支持的渠道](../../rust/crates/ft-import/src/lib.rs)为准。工银亚洲活期账户和券商文件未接入该入口。[账户独立操作](accounts/multi-currency-accounts/spec.md)与[最终导入事务](import/statement-import/spec.md)各自生效。
