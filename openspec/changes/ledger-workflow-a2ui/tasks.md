## 1. 思考

- [x] 首批只为「记一笔」确认展示业务卡。流水、详情、汇总和分析沿用 Markdown 回复，缺项可通过对话补齐；附件沿用聊天保存。
- [x] 确认卡宏由宿主持有。原卡重开后可恢复编辑及确认，表单当前值通过宿主 A2UI 动作提交，复用对话记录。
- [x] 同一对话只允许最新的待确认卡操作，旧待确认卡保留并标为「已过期」。有效提交后表单与按钮禁用，表单下方显示「正在提交」，核实成功后原位显示「已写入」。
- [x] A 类。影响共享 UI、现有对话和 Koog 检查点恢复、账本权限、冻结写入和旧版兼容。

## 2. 计划

- [x] 定义 Markdown 正文、独立文件保存、宿主确认与恢复边界。结果模板、通用 UI 声明和模型结构化界面事件不进入首批。
- [x] 核对 A2UI v1.0 上游 `aaf3b14e` 和本机 Android 0.3.0 发布物。解码器拒绝官方 `1.0`，接受 `v1.0`，目录和无障碍元数据行为须另行验证。证据为 `~/.paseo/qa/ledger-a2ui-protocol/codec.log`。
- [x] 确认卡对照 fragile-ferret 的 Compose「记一笔」参考 `fe6598397`。类型用全宽等分 tonal Connected button group；金额占余量，币种列宽 112；全部适用字段直接展示。发生时间用单一字段和支持「现在」的选择器。
- [x] 用户确认[最新原型](http://127.0.0.1:19746/confirmation-only/)，进入 Compose 实施。

## 3. 任务拆分

- [x] 先写 Markdown 结果合同与缺少账户／时间的提议测试，确认旧实现失败。增加过期与旧记录兼容、宿主动作白名单、转账精确金额和附件顺序回归。
- [x] 按宿主绑定、真实浏览器交互、原生命令编译及单元测试拆分验收。权限、结果未知和现有收据重放单独核对。
- [ ] 分别用合成模型和真实模型验证四个流程。查询与分析走正文，工具成功发送的文件独立交付，记账才产生确认卡。

## 4. 构建

- [x] 保留 Koog、现有工具往返和 Markdown 渲染；流程脚本将查询结果交给助手组织正文，移除自动业务结果卡。
- [x] 实现宿主确认卡、发生时间与已知字段预填、原卡恢复及受控提交。复用既有收支与转账命令、收据及待核实路径。
- [x] 原卡字段、原工具调用和检查点在同一对话记录写入；旧卡状态保留。确认检查挂载身份和编辑版本，编辑与取消也验证挂载身份。
- [x] 复用聊天附件和平台保存，完成回复和中断回复都在正文后展示已发送文件。

## 5. 审查

- [x] GPT‑6.2 Astra 复核确认仲裁、检查点和权限隔离，基线 `0a4f9ca98`，[报告](/tmp/ledger-a2ui-astra-recheck.md)。报告中的结果卡属于已退出首批的设计。
- [x] 独立复核手工记账组件对应关系、等宽组、时间选择器与响应式。窄屏全屏、窄于 360 dp 时改用日期输入。Hallmark 复核正式宽窄截图的层级、字段可见性、提交锁定、表单内提示和主操作，沿用 FinanceTheme 与 Material 3。最终 diff 无未处理的阻断发现。
- [x] 独立复核确认首批范围内只保留宿主记账卡，原型查询结果无卡壳、模板事件或详情弹窗。复核发现原型只有附件文字链接可以保存，修正后按已有聊天合同整项可点、可用键盘保存，过期项无下载入口。
- [x] 独立工程与 UI 复核发现旧实例迟到动作、账号信息字段配对校验、旧结果重复、范围变更跳转、当前轮附件抢在流式正文前、跨页汇总混合账本版本及 Web 历史单选的无障碍状态。已在宿主动作、原卡迁移、共享表单和回复布局修正。二进制降级限制在 design 中记录。
- [x] 最终复核确认卡的滚动、表单实例、单选动作与禁用状态。真实 Web 发现日期选择器关闭后弹层的辅助节点仍可见，改用工程根弹层。复测 Escape 后面板隐藏，原对话可继续编辑和提交。

## 6. 测试与 QA

- [x] [确认卡选择器实测](http://127.0.0.1:19746/comparison/manual-card-smoke.json)覆盖 1440×900、390×844 和 320×640 的遮罩、焦点、键盘和触控；[确认卡字段与状态](http://127.0.0.1:19746/comparison/current-record-regression.json)覆盖编辑恢复、过期、提交锁定、跨币种转账和模拟收据。
- [x] Chrome 158 在 1440×900 和 390×844 验证[最新原型](http://127.0.0.1:19746/confirmation-only/)的流水、详情、汇总和分析直接显示正文，零查询表面；键盘激活附件可下载 CSV，过期入口失效；确认卡产生一条模拟收据，刷新后恢复已写入状态。[浏览器证据](http://127.0.0.1:19746/confirmation-only/qa/evidence.json)
- [x] Android 全量已试跑。17 项历史 HTTP 测试需配置 `FT_KOTLIN_CLIENT_CONTRACT_DIR`、`FT_KOTLIN_INVESTMENT_READ_CONTRACT_DIR`、`FT_KOTLIN_PORTFOLIO_CONTRACT_DIR` 和 `FT_KOTLIN_PORTFOLIO_HOST_FILE`。独立 `0a4f9ca98` 基线重现另 3 项收支导入恢复断言失败。本轮不修改导入。证据为 `/tmp/ledger-confirm-current-build.log`、`/tmp/ledger-confirm-baseline-test.log`。
- [x] 后端账本命令及推理合同定向测试 18 项通过。SQLite 和真实本机 PostgreSQL 专用库 `assistant_confirmation_1207_test` 均通过原命令幂等验证，无跳过。证据为 `/tmp/ledger-confirm-db-regression.log`。
- [x] Web Wasm 生产包、Android Host、iOS Simulator Arm64 构建通过。`FT_COMPOSE_DEMO_MODE=false FT_API_ORIGIN= ./compose/gradlew -p compose :shared:testAndroidHostTest --tests '*LedgerAssistant*' :shared:iosSimulatorArm64Test --tests '*LedgerAssistant*' :webApp:wasmJsBrowserDistribution --continue`。Android 38 项、iOS 31 项通过，均无跳过。2026-12-07，比较基线 `0a4f9ca98`，构建证据为 `/tmp/ledger-confirm-latest-build.log`。
- [x] 跨端影响：共享层负责卡片、编辑、命令、工具往返和附件顺序。Web 用根弹层、单选辅助语义和浏览器下载。Android 与 iOS 编译及测试覆盖共享卡片合同与平台日期转换，交互和系统保存未在设备上重跑。
- [x] 正式 Wasm 包用 Chrome 在 1440×900、390×844 验证[本机预览](http://127.0.0.1:18854/workflows-demo.html)。两轮各走通日期面板 Escape、刷新待确认卡零推理与零写入、提交锁定、连击只写一次、流水／详情／汇总只显示正文及原工具摘要。本机合成模型的 15 次推理请求均返回 200，实际下载 `workflow-qa.csv` 为 55 字节，核对金额和币种。证据为 `/tmp/ledger-confirm-product-qa/{wide,mobile}-final.log`、[提交中窄屏](http://127.0.0.1:18854/qa/mobile-submitting.png)、[正文宽屏](http://127.0.0.1:18854/qa/wide-markdown.png)、[附件窄屏](http://127.0.0.1:18854/qa/mobile-attachment.png)。
- [x] 正式宽屏二次验收快速把金额由 10 改为 12、18 后只提交最终金额；内部转账从 20.50 CNY 到 2.95 USD，实际账本命令金额与币种一致；新卡出现后旧卡显示「已过期」，两笔以外无写入。证据为 `/tmp/ledger-confirm-product-qa/advanced-final.log`、[转账卡](http://127.0.0.1:18854/qa/wide-transfer.png)及[旧卡](http://127.0.0.1:18854/qa/wide-replacement.png)。
- [x] 正式宽屏模拟后端已提交但响应断开。原卡提示核实，刷新只读取原收据并显示「已写入」，未发起推理。手动续跑后合计仍只有一次写请求。证据为 `/tmp/ledger-confirm-product-qa/recovery-final.log`。
- [ ] 正式真实模型仍需以同样本验收自然用语、跨币种按账户汇总和追问明细。权限撤回后的真实浏览器零写入、仅文件或多附件的浏览器顺序与过期边界未补跑。宿主动作白名单、附件排布及到期已有定向共享测试。

## 7. 发布

- [x] 核对规格、功能地图、回退合同和验证证据。OpenSpec 38 项严格校验、`openspec doctor` 与 `git diff --check` 通过。结果用正文、写入用确认卡的决定适用于账本助手，继续在本变更中维护。
- [ ] 保留 active change，待真实模型验收后再归档。复核回退时设备端已迁移卡片的恢复限制，并观察未知写入能否取回原收据。
