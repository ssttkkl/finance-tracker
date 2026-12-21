# Compose 功能地图

Rust 现金账单导入使用随包分发的 PDFium，PDF 和工作簿均在独立进程解析。解析结果和预览可暂存在内存或 R2，真实存储桶尚未联调。接入范围见[导入模块](import/feature-map.md)。

Compose Web、Android 和 iOS 登录后在线读取工作区和收支账本。身份操作及工作区创建、切换使用 [Rust 身份合同](../compose/rust/crates/ft-contracts/identity.json)，创建或选择工作区后按当前会话读取数据。请求发不出去时显示“网络异常”。见[共享规则](shared/feature-map.md)和[工作区模块](workspace/feature-map.md)。

本文是页面级功能、业务路径、实现证据、跨端覆盖与待办的统一盘点入口。按模块查页面，再进入模块文档查看入口、主路径、分支、失败恢复和实现证据；行为合同以 [OpenSpec 主规格](../openspec/specs/README.md) 为准。

> 盘点日期：2026-11-02。导入及共用备注编辑修复见 [规范对齐任务](../openspec/changes/archive/2026-11-03-align-cash-import-product-rules/tasks.md)，Web 验证与独立设计复核已完成。Compose Web、Android、iOS 共用 `compose/shared`，共享代码不代表各平台设备 QA 全部完成。

## 产品总览

[收支账本](cash-ledger/feature-map.md)支持从终端记账、查询单笔流水、收支列表、收支详情和月度汇总。

[导入页](import/feature-map.md)按当前工作区加载账户。加载失败时可手动重试。预览排队时页面保持处理中，CLI 自动等待最终结果。

[收支账本](cash-ledger/feature-map.md#f-03-收支账本)显示组合支付已选账户。金额待分摊的草稿不计入收支。

Rust 可将已有的疑似重复草稿另存为独立收支，或并入财务事实相符且没有关联的候选流水。合并时，服务端可一并采用账单提供的收支备注、交易对方、对方账号和分类，保留手填内容。支持按确认状态分页查看[收支维护预览](cash-ledger/feature-map.md)。可修改独立正式收支的备注、交易对方和分类，保留原始流水。单账户手工收支可改金额、账户、币种、时间和类型。也可保存独立草稿的备注、交易对方、分类和已有支付项分摊。保存分摊后仍保留草稿，转正式后才计入收支。采用账单更新时，正式流水的账单备注和用户手填的收支备注分别保存。列表保留“草稿待补充”，详情显示当前待处理原因。

普通记账和转账只在打开表单时读取[本次登录的恢复记录](shared/feature-map.md)，无需下载整本账。单笔记账与直接保存草稿分开处理。草稿保存要求当前流水版本。服务端随分摊变化更新待处理原因。

当前共有 **11 项页面级功能**，分布在 5 个有页面的业务模块。账户与共享规则由现有任务承载，没有独立页面。编号保持稳定，F-04 的详情面板与 F-07 的管理页分组仍各计一项独立任务。

| 模块 | 页面级功能 | 主要用户任务 | 详情与证据 |
|---|---|---|---|
| 认证 | F-01 登录与注册 | 登录、注册、恢复会话 | [认证模块](authentication/feature-map.md) |
| 工作区 | F-02 工作区选择与创建；F-06 邀请预览与接受；F-10 管理 | 进入工作区、接受邀请、管理资料／权限／成员 | [工作区模块](workspace/feature-map.md) |
| 现金账本 | F-03 收支账本；F-04 收支详情与记账；F-07 收支分类管理；F-11 账本助手 | 浏览、记账、编辑、处理草稿及导入后的退款和转账建议、批量设置分类和删除收支、分类管理（客户端与 CLI 支持创建、改名、移动、排序和确认删除）、对话确认记账、Markdown 查账和报告导出 | [现金账本模块](cash-ledger/feature-map.md) |
| 导入 | F-05 现金账单导入 | 准备文件和账户、预览、确认导入、查看结果。Rust CLI 支持多文件、逐组改选账户、查看处理明细和按预览 ID 确认，新流水保存账单原文。微信或支付宝账单缺少有效交易号时拒绝整份文件。微信普通转账缺少收支方向时只跳过这一行，原因见处理明细。支持 8 位日期和 14 位交易时间。支付宝不计收支的信用还款按付款账户流出记账。银行账单缺少可靠本方账号和流水号时按文件内的行位置识别重复上传。Rust 与 Compose 共享请求支持在线追加、替换、移除文件和取消会话，超限时保留原预览，缺密码或识别失败可按文件重试。Rust 按来源选择生成在线预览，预计保存项和未导入项分别分页，按显示时区汇总整批预览的月度收支。Rust 支持按会话确认、按收据 ID 或操作键恢复收据和按页读取导入结果。账户改名等操作改变账本版本后必须重新预览。账本可按收据筛选本次待确认。Compose 共享任务支持确认、重启后查询提交结果、恢复预览中的账户选择和修改、查看单笔详情、将新流水留作草稿、填写组合支付分摊并修改单成员条目的公开字段。三端正式导入页已接入在线任务，完整业务验收尚未完成 | [导入模块](import/feature-map.md) |
| 投资 | F-08 投资持仓；F-09 投资流水 | 查看估值与表现、浏览事件与来源证据 | [投资模块](investment/feature-map.md) |
| 账户 | 无独立页面 | 记账和导入与投资按用途读取各自的完整账户列表。导入时可创建账户和补齐币种，CLI 支持多币种建户和追加币种 | [账户模块](accounts/feature-map.md) |
| 共享规则 | 无独立页面 | 支撑 Web 启动与浏览器兼容提示、导航、响应式、展示、时间、演示模式、部署诊断与 Render 启动迁移等共同规则 | [共享规则与工程证据](shared/feature-map.md) |

```mermaid
flowchart TD
    A[F-01 登录与注册] -->|需选择或创建| B[F-02 工作区选择与创建]
    A -->|已有有效工作区| C[F-03 收支账本]
    B --> C
    C --> D[F-04 收支详情与记账]
    C --> E[F-05 现金账单导入]
    C --> F[F-08 投资持仓]
    C --> G[F-09 投资流水]
    C --> H[F-10 管理]
    C --> K[F-11 账本助手]
    H --> I[F-07 收支分类管理]
    J[F-06 邀请预览与接受] -->|接受后进入受邀工作区| C
```

图表示主要任务之间的到达关系，不表示所有页面都是独立路由。邀请可在登录前打开；已有有效会话和工作区时可直接进入对应页面。账户、投资账单导入、连接器及 Agent 操作指引不因后端能力存在而计为客户端页面。Rust 支持[按批次写入投资事件](import/feature-map.md#无独立页面的能力)，券商文件导入尚未接入。

[收支账本](cash-ledger/feature-map.md)的列表、筛选、分页、月度汇总、目录、流水详情和账单原文由 Rust 提供。Rust 支持记账时[新建账户](accounts/feature-map.md)、普通收入、支出、内部转账（含还款和换汇）及按操作 ID 查询收据。[账户修改与补齐币种](accounts/feature-map.md)已接入 Rust。Rust 支持同时修改手工转账的转出和转入流水，也可修改合并收支的备注和分类。独立草稿支持补填资金信息、分摊和转正式。新导入的流水保存支付方式和退款信息，修改草稿金额时同步更新。已有账单更新可以逐条处理，独立流水支持采用账单中的备注等信息、替换或清空账单原文。导入、记账恢复、关联建议与助手仍在迁移。

四份实际格式账单的 Web 回归已通过，本地 XLSX 沿原表头规则自动识别来源；完整覆盖见[导入回归夹具](import/cash-import-fixtures.md)。手工记账、转账及旧现金新增／校准已直接协调规范条目，保留原余额和投资行为；旧投影读取及服务端暂存导入 HTTP 方法已退役；物化表和内部旧编排尚待清理，离线状态呈现与重新联网完整流程、完整逐项导入结果页面和整个变更验收仍未完成。

旧综合财务报表 `/api/v1/reports/finance` 已退役；账户余额和独立投资事件、持仓与估值读取保持。该接口不对应页面，现金汇总沿本机完整事实派生，边界见[投资模块](investment/feature-map.md)。

`ft` 提供登录、工作区、账户、现金收支、分类及整批现金导入的终端入口。整批确认可使用上次预览的内容，按原批次查询受理、取消或入账结果。CLI 通过本地 npm 包安装，入口与验证见 [账本 CLI](../compose/README.md#账本-cli)。应用页面统计沿用上述 11 项。Compose 三端和 CLI 在服务声明支持分页时逐页读取完整账本快照和原键收据。Compose 的首次同步、普通刷新和导入后刷新共用这一入口，旧服务沿用原读取方式。

## 页面入口索引

工作区内页面使用 `/w/<workspaceId>/` 上下文；认证、工作区选择和邀请入口见各行说明。切换工作区保留当前子页面路径。

| ID | 页面级功能 | 入口或承载方式 |
|---|---|---|
| F-01 | [登录与注册](authentication/feature-map.md#f-01-登录与注册) | 无有效会话时的应用入口，登录／注册共用页面 |
| F-02 | [工作区选择与创建](workspace/feature-map.md#f-02-工作区选择与创建) | 认证后的入口。首次创建预填可编辑的名称 |
| F-03 | [收支账本](cash-ledger/feature-map.md#f-03-收支账本) | `/w/<workspaceId>/` |
| F-04 | [收支详情与记账](cash-ledger/feature-map.md#f-04-收支详情与记账) | 从 F-03 查看含账号记录类型括注的详情，或在新增表单选择支出、收入、内部转账 |
| F-05 | [现金账单导入](import/feature-map.md#f-05-现金账单导入) | `/w/<workspaceId>/cash-import`，全屏任务 |
| F-06 | [邀请预览与接受](workspace/feature-map.md#f-06-邀请预览与接受) | `?invite=<token>`；Native 内部 URI 为 `finance-tracker://invite/<token>` |
| F-07 | [收支分类管理](cash-ledger/feature-map.md#f-07-收支分类管理) | F-10 内嵌分组；`/w/<workspaceId>/cash-categories` 深链接定位该分组 |
| F-08 | [投资持仓](investment/feature-map.md#f-08-投资持仓) | `/w/<workspaceId>/investment-holdings` |
| F-09 | [投资流水](investment/feature-map.md#f-09-投资流水) | `/w/<workspaceId>/investment-events` |
| F-10 | [管理](workspace/feature-map.md#f-10-管理) | `/w/<workspaceId>/workspace-management` |
| F-11 | [账本助手](cash-ledger/feature-map.md#f-11-账本助手) | `/w/<workspaceId>/assistant` 新对话；`/w/<workspaceId>/assistant/<conversationId>` 本机已有对话 |

## 跨端覆盖与待办

10 项功能均有 Web、Android、iOS 共用的 Compose 入口。下表区分已记录的验证范围与仍待验收项；未单列的平台范围不推定通过。各模块正文集中保存代码、主规格与验证记录链接，历史结果不能替代当前缺口。

| 功能 | 已记录的实现与验证范围 | 当前待办或边界 |
|---|---|---|
| F-01／F-02 | 认证恢复、工作区进入／创建已实现；共同入口壳有 Web Chrome 与 Android QA 记录 | 未形成覆盖全部状态与平台的验收矩阵，具体范围见 [认证](authentication/feature-map.md) 和 [工作区](workspace/feature-map.md) |
| F-03 | 共享账本已接搜索、筛选、分页、批量操作和对应结果核对；账本、导入预览和关联搜索共用瀑布流组件，账本类型列显示待处理原因；本次 Web Chromium 390／768／1440 代表视口与 Android Host／iOS Simulator 编译已验证 | 未做原生设备交互 QA；见 [现金账本](cash-ledger/feature-map.md) |
| F-04 | Rust 提供流水详情和关联搜索。先选择同笔支付、退款冲销或个人转账，再查看可以关联的流水和付款组成 | Rust 支持主动添加单条关联并处理手填值冲突，可接受或拒绝单条建议，也可选择其他流水。移除已确认关联可保留或恢复手填值。还没找到另一条流水时，可以拒绝建议或自行查找。双方都只有一项付款时，可从发起流水的备选中选择一条。改选后原推荐流水保留原收支。多项付款通过搜索选择具体账户和金额。联合建议的对象已确定、每条流水都只有一项付款且能合并时，可整组接受或忽略。多套方案和单独忽略失效组仍在迁移。见 [F-04](cash-ledger/feature-map.md#f-04-收支详情与记账) |
| F-05 | 共享文件／账户准备、预览、确认和收据已接入；仅多渠道时分组账户，预览列表显示类型及待处理原因；实际格式月度切片、并发追加、批量补币种、完整月度汇总、gzip/紧凑写集传输及真实浏览器回归入口见 [导入](import/feature-map.md) | 未做原生设备交互 QA；iOS 文件选择器交回后的完整导入、未知账户与账户编辑分支待验收；见 [导入](import/feature-map.md) |
| F-06 | 邀请预览、接受共用 Rust 合同，失效时提示索取新链接，支持取消和内部 URI | HTTPS Universal Links 待部署域名与签名配置；见 [F-06](workspace/feature-map.md#f-06-邀请预览与接受) |
| F-07 | 目录、搜索、排序、编辑、删除已实现；查看者只读入口含物理与语义激活保护；有 Wasm 单测、Web／Android 搜索创建、新 Android 管理布局及 iPad 11 部分操作证据 | iOS 新布局与分类完整操作集待设备验证；见 [F-07](cash-ledger/feature-map.md#f-07-收支分类管理) |
| F-08 | Web E2E、Android 三布局主题 QA、iPad 11 估值／详情及 iPad 13 wide 深色布局有通过记录 | 既有结果仅覆盖所列范围；Rust 估值和行情模块尚未接入持仓接口，见 [F-08](investment/feature-map.md#f-08-投资持仓) |
| F-09 | Web E2E、Android 详情／分页、iPad 11 详情／加载更多有通过记录 | 投资账户、流水列表和详情请求绑定原工作区。Rust 已接通账户和详情，分页列表待切换。见 [F-09](investment/feature-map.md#f-09-投资流水) |
| F-10 | 成员列表返回前检查当前会话，成员权限、资料、删除和邀请绑定原工作区 ID，复制和改名使用 Snackbar，切换进度显示于目标工作区行；Web E2E 与 Android 管理 QA、iOS 改名／角色／邀请有记录 | 新 iPhone／iPad 管理布局及 iOS 删除流程待设备验收；见 [F-10](workspace/feature-map.md#f-10-管理) |

**共同缺口：** Compose Web `1.12.1` 关闭详情弹层后无障碍树不恢复；草稿保存及公共备注决策已补齐有限的 Web 控件状态导出，整体无障碍 QA 仍保留未通过状态，不升级 Compose。问题与历史浏览器证据见 [共享规则](shared/feature-map.md#web-已知缺陷与历史验证)。目前仍没有覆盖全部页面、平台、窗口尺寸与状态的完整矩阵。

**部署边界：** 现金导入的真实库迁移、旧外部原文件对象清理及部署尚未执行，不能把代码接通、后端验收或共享入口视为实际部署。条件见 [导入模块](import/feature-map.md#后端能力与客户端边界) 的实施记录。

### 跨端影响检查

任何 Web／Mobile 页面、文案、交互、表单校验、弹层、状态或响应式变化都必须执行 Cross-platform Impact Check，在对应 `tasks.md` 写明 Web、Native、共享层是否受影响及理由，不得默认另一端无影响。

- Web compact 与 Native Phone 共用产品合同；Native regular／wide 按逻辑宽度适配 Android 多形态、iPhone 和 iPad，wide 保持 Web 大屏导航层级、区域顺序及筛选／详情／操作关系。
- 共享文案、状态、语义 ID、操作、响应式与确认／错误／结果语义；渲染控件可以不同。差异须登记于 [presentation 合同](../openspec/specs/shared/cross-platform-presentation/spec.md) 或 OpenSpec，否则按 defect。
- 未覆盖的 Native 页面登记缺口，不用伪页面或静默跳转掩盖。
- 当前 Web／QA 位于 `compose/`。

## 统计口径

- 一项可独立完成的用户任务计为一个页面级功能；路由页面、详情面板或管理页分组均可承载，同一任务跨窗口／平台只计一次。
- 登录／注册、记账的新建／查看／编辑、导入的文件／账户／预览／确认／结果均为各自任务内部模式或步骤。
- 邀请、工作区管理、分类管理、投资持仓和投资流水分别计数；F-07 嵌入 F-10 后仍保留独立分类任务。
- 重定向、路由守卫、导航壳、加载态、错误态、筛选和确认弹窗不另计页面。
- “共享实现覆盖”须有可达的 Compose 入口和真实 API 流程；仅有后端接口、文案、原型、规格或不可达导航不计为当前客户端实现。各 target 的实际验收范围分别登记。

## 维护规则与依据

1. 本总览与 `docs/<module>/feature-map.md` 各模块共同组成唯一功能盘点。模块文档保存业务路径、限制和证据，总览保存页面索引、统计与跨端待办；行为以 [主规格](../openspec/specs/README.md) 为准。
2. 所有功能改动，包括后端能力新增客户端入口、Web／Native／共享 presentation 改动，必须同组更新相关模块及总览的页面数、覆盖、证据和待办。
3. 每次核对模块归属、页面入口、主路径、关键分支与失败／取消／恢复出口。新增页面先登记各平台状态，一端未实现时同时登记另一端对齐 TODO。
4. 只有真实页面入口、API 流程与相称验证均完成后，才移除对应缺口；共享代码不代表设备 QA，通过的历史记录不覆盖新布局或新流程。
5. 平台特有控件可不同，但行为、文案、状态、语义和业务结果须遵守 [跨端展示规格](../openspec/specs/shared/cross-platform-presentation/spec.md)。工程、导航壳和共同验证证据集中见 [共享规则](shared/feature-map.md)。
6. 纯文档、词表、功能地图、`AGENTS.md` 或 `README.md` 改动不创建 OpenSpec 变更；涉及代码改动时遵守仓库 OpenSpec 门禁，在对应 `tasks.md` 保存准确的验证证据。

## Kotlin 后端迁移状态

后端和 CLI 使用 Rust，见[运行说明](../compose/README.md)和[服务端变更](../openspec/changes/rust-server-migration/tasks.md)。Compose Web、Android、iOS 通过[应用入口](../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/FinanceTrackerGraph.kt)绑定当前会话。收支查询、记账、账户、分类与批量删除请求在线服务。现金账单由 Rust 解析、生成预览和确认，见[导入模块](import/feature-map.md)。

旧端侧计算、写集和本地存储仍有代码或调用方。Web 启动不再预加载导入 Worker。关联、维护、投资和助手的覆盖及旧链路清理进度见[客户端变更](../openspec/changes/compose-online-client/tasks.md)。尚未完成三端整体验收。
