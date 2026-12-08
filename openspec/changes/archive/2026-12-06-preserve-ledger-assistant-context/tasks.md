## 1. 思考

- [x] 查明旧轮工具结果在请求组装中的丢失点，并核对 DeepSeek 执行、压缩和技能目录。
- [x] 定级 A。影响推理合同、持久恢复、上下文预算与跨端行为。

## 2. 计划

- [x] 确定保留 Koog 和 DeepSeek 技能重读语义。
- [x] 用户确认首版仅自动压缩，供应商明确拒绝超长输入时只自动重试该模型调用一次。

## 3. 任务拆分

- [x] 将完整工具往返保留及目录重读与后续压缩和回查分步验收。

## 4. 构建

- [x] 让模型窗口保留预算内的旧轮工具往返，覆盖取消后更正的连续性。
- [x] 实现自动预算检查、工具结果裁剪、闭合边界摘要、原始结果分页回查，以及供应商明确超长后的单次恢复。

## 5. 审查

- 首步独立复核以 `c139ea3f7` 为比较基线，发现历史更正可能脱离原草稿。修复后复核同意以完整轮边界选取历史，实际 Koog 测试检查取消结果、原调用 ID 和更正原文；单轮自身超过硬限额留待压缩一步处理。
- [x] 对照 `5bf8c7c76` 独立核查工具划分、写入范围、鉴权、旧会话与 OpenAPI。修复同轮无法压缩、摘要可能丢失全部回查引用、旧版无法读取新会话字段及模型超长恢复范围过窄的问题。最终用 OpenAPI 3.1 约束协商字段，5 种合法样例通过、3 种非法组合拒绝。回查工具的中英文名称复用现有工具行及详情，不增加控件。目录连续翻页稳定，两页之间新增业务工具结果时可能使后续页重复一项。

## 6. 测试与 QA

- 首步在 `c139ea3f7` 之上验证，取消更正的两条预算回归先失败，修复后通过。`./gradlew --offline --no-configuration-cache :shared:testAndroidHostTest --tests '*LedgerAssistant*' :shared:compileKotlinWasmJs :shared:compileKotlinIosSimulatorArm64` 及 `./gradlew --offline --no-configuration-cache :backend:test --tests '*LedgerAssistantInferenceTest'` 通过。首步仅涉及三端共用的推理窗口。
- 2026-12-06 01:20 Asia/Shanghai，在 `5bf8c7c76` 之上运行 `./gradlew --offline --no-configuration-cache --max-workers=2 -Pkotlin.incremental=false :backend:test --tests '*LedgerAssistantInferenceTest' :shared:testAndroidHostTest --tests '*LedgerAssistant*' :shared:compileKotlinWasmJs :shared:compileKotlinIosSimulatorArm64 :backend:installDist`，后端 12 项通过，Android 宿主集中覆盖压缩、回查和现有写入、附件相关用例，Web Wasm、iOS 模拟器架构共享编译通过。Android、iOS 与 Web 共用上下文计划、回查逻辑和本机 SQLite 会话变更；服务端未新增业务持久化或 PostgreSQL 行为。
- 2026-12-06 01:31 Asia/Shanghai，浏览器发现上下文请求与通用客户端重复设置工作区头，纠正后在 `5bf8c7c76` 的工作树重新运行上述命令的测试与编译项，并添加 `--tests '*OpenApiContractTest'`。推理 12 项、OpenAPI 17 项以及 Android 共享助手用例通过；Koog 加 HTTP 测试逐次断言预算、摘要及推理各有唯一的工作区头，明确超长后原读取只执行一次。iOS 模拟器架构和 Wasm 共享编译通过。
- `./gradlew --offline --no-configuration-cache --max-workers=2 -Pkotlin.incremental=false :backend:test :shared:testAndroidHostTest` 的后端 1624 项中 1265 项通过、359 项跳过。Android 全量 1179 项中 1149 项通过、10 项跳过、20 项失败；在同环境用独立的 `5bf8c7c76` checkout 跑 Android 全量，20 项失败的用例名称与消息逐项一致。17 项需本机额外迁移或在线夹具，3 项是导入恢复断言，均非助手范围。没有用全量失败覆盖助手专项结论。
- [x] 2026-12-06 01:38–01:39 Asia/Shanghai，Chrome 正式 Wasm 预览访问 `http://127.0.0.1:18834`，视口 1440×900 与 390×844。隔离 Kotlin 后端和 HTTPS 合成供应商使用真实浏览器请求。16 次推理 POST 覆盖旧轮原工具往返、自动摘要、技能目录按需重读、刷新零推理、摘要漏引用后分页发现和查阅原文、明确超长只重跑推理一次、普通故障只出现原手动重试。浏览器没有页面异常，日志包含 Wasm 废弃提示与预期的故障用例诊断。另从确认卡保存一笔合成流水，收据返回后的溢出仍携带原工具 ID 和收据。网络只有一次写入 POST，SQLite 当前工作区只有一条 `cash_create_manual` 收据。证据在 `/Users/huangwenlong/.paseo/qa/ledger-context.lUxO18` 的 `browser-final.log`、`write.log`、`wide-history.png`、`narrow-overflow.png` 和 `wide-receipt.png`。
- 隔离 Web 正式包运行 `./gradlew --offline --no-configuration-cache --max-workers=1 -Pkotlin.compiler.execution.strategy=in-process '-Dorg.gradle.jvmargs=-Xmx7168m -Dfile.encoding=UTF-8' :webApp:wasmJsBrowserDistribution`，通过，见同目录 `web-verified.log`。默认 3 GiB Kotlin 编译内存在本机链接大 Wasm 产物时不足，正式包用命令行参数重跑。Ktor 实际服务同时验证三个非法版本组合返回 400，摘要返回 JSON 200 及旧版流式请求 200。
- Chrome 以 4 倍 CPU 降速重跑宽窄屏全流程，通过，见 `browser-slow.log`。包含约 34 KiB 的长回复样例，从预算响应到下一请求启动的 8 个样本为 3–50 ms，包含浏览器和协议调度，未单独量出同步计算 P95。

## 7. 发布

- [x] 核对功能地图、配置说明、OpenAPI 与旧会话回退。旧应用读取同一列中的原会话 JSON，旧推理服务回退到已有窗口选择；改回支持版本后可从原文重新建立摘要。用户对技能重读和自动恢复的取舍仅适用于账本助手，无需新增通用规范。此次以合成供应商覆盖自动压缩及写入边界，真实 DeepSeek 端到端和原生设备交互留作后续观察。
