## 1. 思考

- [x] 以基线 `37dfd61b3` 检查浏览器规格、现有类型、共享详情及表单。账号与类型为同一只读字段；记账类型选择归并在同一面板内，独立顶部工具栏原本在记账遮罩之外。改动复用现有草稿、保存合同和弹层宿主。记账币种与发生时间仅做新建表单呈现调整，归入 B 类局部调整。
- [x] 通过 grilling 核对截图与明确给出的文案和布局，沿用现有类型及账号值，记账入口直接提供三选一。

## 2. 计划

- [x] 记录信息架构、删减项、验收、跨端影响与回退边界。

## 3. 任务拆分

- [x] 按已保存详情、编辑字段与记账表单验收拆分浏览器回归、共享呈现、可选字段及术语更新。

## 4. 构建

- [x] 在未改动的 Web 构建中运行新增 Playwright 场景，确认账号括注和三项选择组断言失败，再实施共享呈现及资源修改。
- [x] 浏览器在旧版复现三项未铺满，以及 Compact 与 Wide 的记账、流水详情面板起点均比预期低 64 px。新版验证账号括注、缺少账号、独立编辑标签、可选字段、三项等宽、方向键、切换保留输入、工具栏覆盖与退出确认。宽屏旧表单的币种宽度为 252 px，发生时间仍为两项；新增回归先复现，再验证 112 px 固定宽度和组合选择。

## 5. 审查

- [x] 独立工程与 UI 复用审查。作用域为共享账号呈现、既有字段组件、Connected button group 与 Web 语义桥接；无数据库、领域模型或接口改动，契约专项不适用。修正编辑取消测试入口，使用 Web 既有无障碍桥补齐三项及禁用语义。可选字段保留现有合法值和输入约束。
- [x] Hallmark audit 及独立设计复核检查已保存详情、新建普通及转账表单。检查标签层级、窄屏按钮宽度、换行、滚动和固定操作栏，无 critical 或 major。方向键焦点问题已修正并重审，无剩余 finding（0 critical／0 major／0 minor）。代表证据为 Chromium 390×844、768×844、1440×844 的演示走查；键盘及最终自动化结果见第 6 阶段。

- [x] 等宽与工具栏覆盖的独立复核检查现有按钮组、草稿回调及 Web 根弹层复用。Chrome 390 px 三项宽度相差至多 1 px，320 px 英文长标签换行时三项等高；390 和 1440 px 均已核对遮罩、关闭及恢复交互。流水详情和编辑通过相同根弹层，独立复核覆盖内部详情状态、关联弹层归属和放弃确认顺序，无阻断发现。截图见 `/tmp/ft-cash-toolbar-independent-390.png` 和 `/tmp/ft-cash-toolbar-independent-1440.png`。

- [x] 记账币种与发生时间通过独立工程、UI 复用与视觉复核。新建复用同一 112 dp 币种列宽和现有模态宿主；Material 3 控件提供日期及时间输入的校验。390 px Chrome 演示中修改日期和时分，取消保留原值，确定一起应用。左下角“现在”取同一次本地时点并刷新选择器内两项，输入框清除入口已移除，无阻断发现。

## 6. 测试与 QA

- [x] `openspec validate inline-cash-counterparty-account-type --strict` 通过。变更基线和验证 HEAD 均为 `37dfd61b3`，验证时间 2026-12-06（Asia/Shanghai）。
- [x] `:shared:compileAndroidMain` 成功。账号与记账变更执行 `:shared:testAndroidHostTest --tests '*CashCreation*Test' --tests '*CashIssueActionTest' --tests '*CashFormValidationTest'`，30 项全部通过。较早实施版的全套 1,149 项中 20 项失败、10 项跳过；独立基线全套重跑的失败测试名与错误信息逐项相同。面板层级修改后重跑记账、账号类型和校验相关 30 项 Android 单测，全部通过；更新币种和时间选择器后重跑相关 25 项，全部通过。
- [ ] `:shared:compileKotlinIosArm64 :shared:iosSimulatorArm64Test` 在 Xcode SwiftPM 准备阶段缺少可用的 iOS 26.2 目标。通过 PR 的 Compose CI 执行 `:shared:iosSimulatorArm64Test :shared:linkDebugFrameworkIosSimulatorArm64` 补验。本次未进行原生设备交互。
- [x] 本机 Chrome 打开 `http://127.0.0.1:5190/` 演示。验证记账入口、普通／转账切换及滚动至备注与对方信息。390×844 的 Chrome 无障碍树识别三项 radio、支出默认选中、切换至内部转账后的选中状态，以及可选字段和账号记录类型的可访问名称。截图留在 `/tmp/ft-cash-ui-demo-ordinary.png`、`/tmp/ft-cash-ui-demo-optional.png`、`/tmp/ft-cash-ui-independent-transfer-390.png` 和 `/tmp/ft-cash-ui-browser/`。
- [x] 最终版 `:webApp:wasmJsBrowserDevelopmentWebpack` 通过。Chrome／Playwright 在 `http://127.0.0.1:5191/w/workspace-1/` 使用合成快照运行 `compose-local-first-cash.e2e.ts` 中的 5 项相关测试，全部通过。390×844 中记账、详情和编辑均覆盖原工具栏，记账 Escape 显示确认并可继续或放弃。1440×900 中记账、详情和编辑侧板均从 16 px 顶部留白开始，点击工具栏位置由遮罩处理，取消编辑返回原详情。新版金额和币种布局、详情及编辑截图见 `/tmp/ft-cash-occurrence-final/`。发生时间通过真实日历与小时输入修改，取消保留旧值、确定同时应用。更新后复跑确认清除按钮消失、“现在”位于底部左侧；固定浏览器时间 2026-10-01T16:42:00Z 时，Asia/Shanghai 选择器确认显示 10 月 2 日 00:42，取消仍保留原值。截图见 `/tmp/ft-cash-now-verified/`。
- [x] 独立 Chrome 验证上海与洛杉矶时区的跨午夜取值，确定后日期正确。洛杉矶 320 px 的输入模式中，Material 日期标题可比输入框早一天，点击“现在”之前即可出现。已记录该显示差异。
- [x] 新版演示的键盘复核覆盖 Tab、四个方向键、首尾循环、Space 和 Enter；方向键仅移动焦点。RTL 与禁用状态通过代码复核。浏览器真实 DOM 的 `node --test tests/compose-control-accessibility.node-test.mjs` 通过。

## 7. 发布

- [x] 已核对词表、主规格对应的 delta、两级功能地图及资源引用。新建表单选择和可选标签仅适用于当前记账任务，账号类型布局仅适用于收支详情。固定币种列宽和日期时间合并仅适用于“记一笔”；用户决策已体现于本次规格，无需新增通用规范。
- [x] 用户确认向 `main` 提 PR 并合入。归档同步主规格；PR 的 Compose CI 补验本机暂不可用的 iOS 环境。回退通过撤回本次代码、资源和规格提交。
