## 1. 思考

- [x] 对照 #133 前的 App.kt，确认历史加载误依赖助手路由。C 类局部修复。Web、Android 和 iOS 共用助手实例、导航和历史行，均受影响。

## 2. 计划

- [x] 登录进入工作区时恢复该账号在此工作区的本机对话。首次打开助手再读取账户和分类。沿用会话协程，切换工作区时取消旧任务。Material 3 Navigation drawer 的 Overview 和 Specs 已核对，保留宽屏侧栏、窄屏抽屉及原有导航分组与尺寸。

## 3. 任务拆分

- [x] 在浏览器中保存合成对话，重新进入账本，展开导航，按标题直接打开原对话。检查原地址和回复，确认没有重发消息，目录请求只在对应入口发生。

## 4. 构建

- [x] 新增 compose-app-shell.e2e.ts 回归。修复前 Chromium 等待 10 秒仍找不到历史行。直接提前加载整个助手时，账本页目录请求断言收到 2 次，预期 1 次。App.kt 按会话恢复历史，LedgerAssistantScreen.kt 分开加载历史和目录。

## 5. 审查

- [x] 5a 独立复核了会话隔离、操作恢复、失败重试与最终 diff。已解决提前缓存目录导致新账户不可选的风险。目录失败时保留历史，避免再次查询未决收据，其他操作的失败恢复不变。复核无遗留发现。
- [x] 5b 独立防劣化与 UI 复用复核通过。沿用 LedgerAssistantNavigation、AssistantHistoryRow、主题 token 和排序。无新依赖、存储或接口变化，契约专项不适用。Hallmark audit 与独立设计复核中，账本保持选中，历史位于「新对话」下方，未见阻断项。检索 assistant.history 和 historyTitle，未修改用户文案。

## 6. 测试与 QA

- [x] 2026-12-30 11:09（上海），HEAD 与比较基线均为 24b95eff6，验证当前工作树。以下 Gradle 命令在 compose/ 执行，使用本机 Gradle 缓存中的 A2UI 0.3.0，临时脚本仅映射依赖路径。
  - `./gradlew --offline -I /tmp/naughty-qa/local.gradle :webApp:wasmJsBrowserDevelopmentExecutableDistribution --no-configuration-cache` 通过。
  - `./gradlew --offline -I /tmp/naughty-qa/local.gradle :shared:testAndroidHostTest --tests '*Assistant*' :shared:iosSimulatorArm64Test --tests '*Assistant*' --no-configuration-cache --continue` 通过，Android 49 项、iOS 40 项，均无跳过。未执行原生设备交互。
  - 在 qa/web 运行 `node_modules/.bin/playwright test --config=/tmp/naughty-qa/test.cjs -g 'restored ledger session|assistant conversations sit|assistant tool sheet'`，3 项通过。Chromium 390 × 844 和 1440 × 900 使用合成会话和模拟推理。覆盖导航、原对话地址、目录请求次数、无重复推理和目录故障重试。
  - `node /tmp/naughty-qa/check.mjs` 实测 http://127.0.0.1:5290/ 登录、发送消息、重新进入账本、展开历史并打开原回复。截图 /tmp/naughty-qa/history.png。正常流程接口均为 200，控制台有 Wasm memory 弃用提示。未接入真实模型或真实财务数据。
  - `openspec validate restore-assistant-sidebar-history --strict`、功能地图锚点检查和 `git diff --check` 通过。

## 7. 发布

- [x] 用户已确认登录后从侧栏直接打开历史对话的演示。已核对功能地图总览和现金账本模块。主规格 shared/ledger-assistant 及词表已覆盖本机历史，用户选择恢复既定行为，无需新增通用规则。未改 README 所述用法、协议、命令、配置或迁移。回退本次加载时机修复即可恢复原行为，不涉及数据迁移。
