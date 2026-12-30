## 1. 思考

- [x] 核对账本、会话、详情和草稿问题合同。用补齐分摊并暂存的真实浏览器截图复现列表仍声称缺资料。B 类，限共享展示，不更改持久化或会计结果。

## 2. 计划

- [x] 根据用户确认统一标签，复用缺项说明。范围、跨端影响与回退见设计。

## 3. 任务拆分

- [x] 先让新标签断言在旧界面失败，补历史缺项与主动暂缓的失败单测。调整共享展示及四套资源，检查已有特殊问题和筛选。检查演示预览与暂存、过期问题和分项币种的初始定位。更新词表、功能地图与评审。

## 4. 构建

- [x] Android 主机测试和 Chromium 先复现两个列表仍使用旧标签。补充主动暂缓、有值但保留旧问题、单笔与组合缺付款信息的失败用例。Web、Android 和 iOS 共用现有行标签、详情、表单和语言资源。判断提示只读已返回的字段，缺项随输入变化，沿用原有保存与转正式校验。
- [x] 演示预览和暂存详情共用原有入账条件，按实际原因提供问题码。已保存草稿只有明细缺账户时，原有“采用上方账户与金额”紧跟在对应字段之后。组合支付的缺项打开分摊区。没有增加列表请求、接口、存储或财务规则。

## 5. 审查

- [x] 5a 独立产品、工程及差异复核覆盖了输入、保真、异常、权限、写入安全、兼容和复杂度。中风险发现均已关闭。缺项码可能过期，现按记录核对明确空值，保留金额不符、账户不可用和来源冲突。单笔主账户有值时还要检查付款明细。未返回明细与明确空列表分开，分项缺币种时不会误定位到已填总币种。演示数据不再把缺信息和主动暂缓混为一谈。
- [x] 5b 独立 `codebase-degradation-review` 确认请求、响应、存储和 CLI 合同不变。按 `contract-design-review` 核对现行问题语义与 Rust 写入约束，按 `ui-reuse-review` 检查组件复用、资源、首个缺项及窄屏操作。删除两套重复或不适用的资源，沿用原有 Material 组件和 token。没有引入新状态或跨页联动。
- [x] 词表、四套语言资源、字段名与读屏名称核对通过。`hallmark audit` 与独立设计复核覆盖 17 张合成截图，检查只读提示、标签、分摊、单笔修复与暂存后状态。0 critical · 0 major · 0 minor。未检查真机读屏和深色模式。

## 6. 测试与 QA

- [x] 2026-12-31 01:14 +0800，HEAD 与比较基线均为 002ecf3b9a1b06c9d1d2b67dc24fd9ed79b54fe6，覆盖本步工作树。`openspec validate --all --strict` 和 `git diff --check` 通过。
- [x] 在 `compose/` 使用 JDK 21 和本机已缓存的同版本依赖运行 `./gradlew --offline --no-configuration-cache --max-workers=4 :shared:compileAndroidMain :androidApp:compileDebugKotlin :shared:compileAndroidDeviceTest :shared:compileKotlinIosArm64 :shared:iosSimulatorArm64Test :shared:compileKotlinWasmJs :client-operations:jvmTest :shared:testAndroidHostTest`。Android 主机 958、iOS 模拟器单测 921、JVM 35 全部通过。iOS 链接有本机已有的缓存警告。Android 主机使用 SQLite 与 PostgreSQL 合成响应，过滤与本变更无关、需独立投资服务的 5 项集成测试。未执行原生设备交互。
- [x] 用本地 CLI 在隔离的 SQLite 测试工作区运行 `ft import prepare`、`preview`、`confirm` 和 `ft cash record`。19 份账单保存 12,722 笔。逐笔读取 37 笔草稿，32 笔仅缺流水类型、5 笔缺两个账户各自的分摊金额，与返回的问题路径全部一致。
- [x] 用合成数据在两套独立工作区执行 `ft cash edit --input` 和 `ft cash commit --review`，分别保留空付款明细、单个明细缺账户。Chromium 在 `http://127.0.0.1:59316/trial` 和 `http://127.0.0.1:60377/trial` 实际点击采用和暂存，`ft cash record` 读回均为草稿，问题已清空，账户、金额和币种一致。另外模拟含过期标记和分项缺币种的旧详情，核对当前提示。
- [x] `qa/web` 的 `npm run test:node` 45 项通过。Chromium 151 在 `http://127.0.0.1:59594` 的 1440 × 1050 和 390 × 844 视口运行 `npm run test:e2e -- tests/compose-core-ui-workflows.e2e.ts tests/compose-local-import.e2e.ts -g '在线导入从选择文件|未映射草稿|再次导入预览|现金金额错误显示' --trace on`，4 项通过。核对预览、待处理筛选、详情、分项补齐、暂存、转正式和键盘触控。故障注入之外未发现新网络或控制台错误，保留已有 Kotlin/Wasm 警告。
- [x] 同一构建在 `http://127.0.0.1:61465` 补跑登录与导入相关 21 条浏览器回归，全部通过。覆盖文件重选、异常行、保留账户改动、失效会话、确认与故障恢复。
- [x] 用户确认本轮列表标签和详情缺项演示。

## 7. 发布

- [x] 用户明确选择列表统一“草稿”，详情列出实际缺项。该判断适用于收支账本和现金导入，不推广成通用组件规则。已更新词表、功能地图总览、账本与导入模块和[全链路评审](../../../../docs/reviews/cash-import.md)。核对 README、命令、配置及接口示例，无须修改。无需数据库迁移，回退共享展示即可恢复旧提示，已保存事实不变。
- [x] 同步账本和导入会话的 5 条要求，归档后校验同分支交付。不涉及发布、部署或历史流水改写。
