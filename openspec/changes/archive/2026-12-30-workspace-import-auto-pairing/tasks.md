## 交付阶段

- [x] 1. 思考。A 类，查阅项目上下文、活动变更、词表、产品编码规范及受影响规格和代码。成员偏好跨平台、存储与导入确认，可能影响收支统计。
- [x] 2. 计划。Web、Android、iOS 共用 Compose 设置与身份接口，CLI 使用同一导入服务。默认开启，关闭不再生成建议，已有预览按原设置确认。
- [x] 3. 拆分。覆盖强证据退款、开关双向切换、手动配对、隔离、失败恢复、迁移与布局。
- [x] 4. 构建。独立工作树中先写测试。旧服务设置接口返回 501，缺版本的服务未通过版本断言，管理目录和回读测试先因缺少新接口失败。用户已确认标题与开关居中、说明在下方和独立保存反馈。
- [x] 5. 审查。独立审查和处置见下。
- [x] 6. 验证。双库、CLI、浏览器与原生测试。
- [x] 7. 发布准备。核对文档、同步规格并归档，提交和推送当前分支。

## 审查与处置

- 5a 独立复核产品、工程、DX、安全及范围。阻断项为延迟写入可能覆盖新设置，以及失败时清空当前值和用户意图。增加成员独立版本，旧版本冲突不覆盖。写入响应中断后核对原会话设置，双网络失败保留目标并锁定，恢复只回读，重进页面也不丢弃待核实意图。回归及独立复审通过。更新 Compose 启动表和部署权限说明。
- 5b 由 codebase-degradation-review 分派独立检查。contract-design-review 核对身份接口、成员锁、输入、版本、双库、计划快照和兼容性，通过。补强精确退款、查看者保存及非法输入测试。旧 JSON 计划缺字段的兼容性按 serde 默认值静态复核，未运行新旧版本混部。
- ui-reuse-review 核对管理目录、分组、主题、列宽和开关。设置行需要以开关中心对齐并在下方显示说明，局部布局复用原字段列宽和间距。设计复核提出的失败状态与双网络失败阻断项已修复并复审通过。未增加通用控件。
- 审查基线为 24b95eff6f0067a68283ca094b9387a6181a5230，验证时 HEAD 为 0667f8ad8。两次流程提交仅改 AGENTS.md 与 UI 设计规范。以下结果针对最终功能工作树，2026-12-30，上海时间。

## 验证证据

- Rust 目录执行 `cargo test --workspace`，248 项通过。独立空白测试库执行 `cargo test -p ft-store --test investment -- --ignored`，另 1 项通过。格式和身份、路由、入口生成校验通过，168 个入口无缺漏。
- 使用本机 PostgreSQL 16 专用测试库，显式设置 FT_TEST_POSTGRES_URL。执行 `python3 scripts/gate/test_startup.py --pg`，空库、版本 7／8 升级、并发、失败回滚和 SQLite 版本拒绝通过。隔离 Python 环境补齐 Excel 语料依赖后执行 `python3 scripts/gate/run_matrix.py --pg`，30 组通过。矩阵调度单测 7 项通过。
- `scripts/verify/import-pairing.sh` 覆盖默认自动接受、关闭时无建议、预览后两种切换、手动搜索与保存、用户及工作区独立、查看者、过期版本、同值保存、非法输入和越权拒绝。本机旧 ft 不支持脚本的注册参数，另将本次 Rust CLI 安装到临时目录为 ft，使用独立状态和临时 SQLite 复跑通过，未替换用户本机程序。
- 在 compose 目录执行 `./gradlew -I /tmp/hb.gradle --no-configuration-cache`。Maven Central 返回 403，临时脚本从本机缓存读取同版本 A2UI。Android 主机 `:shared:testAndroidHostTest` 的 AccessViewModelTest、SessionCacheRepositoryTest、ManagementNavigationTest、SettingsDirectoryTest、WorkspaceManagementViewModelTest 共 78 项通过。iOS `:shared:iosSimulatorArm64Test` 后三组共 18 项通过。客户端 `:client-operations:jvmTest` 的 WorkspaceAccessTest 13 项通过。无跳过。按默认范围未做原生设备交互和屏幕阅读器测试。

- 11:23 使用 `FT_API_PROXY_ORIGIN=http://127.0.0.1:18243 FT_COMPOSE_PREVIEW_PORT=5198 FT_GRADLE_INIT_SCRIPT=/tmp/hb.gradle node qa/web/scripts/start-compose-demo.mjs` 构建，Chrome 1440 × 900 连接独立 SQLite 和当前 Rust 服务。访问 http://127.0.0.1:5198/w/8985213c-5f78-4a25-a238-a71013bcb8fa/workspace-management，通过目录定位个人设置，开关关闭后刷新仍关闭，再开启。模拟 409 冲突保留当前值，模拟服务端已写入后响应中断及首次 GET 中断，随后自动回读成功。该操作只发一次 PUT。控制台有预期的 409、两次网络故障、对应诊断和既有 Kotlin Wasm memory 弃用提示。
- 截图 `/tmp/hb3-{before,after,reload,reject,unknown,recovered}.png`。宽屏标题与开关中心差 0.5 px，开关位置在反馈前后保持不变。独立设计复核及 Hallmark audit 覆盖标题、开关、说明、错误与恢复状态。检查了各语言资源、管理目录、设置行与视觉层级，未发现模板化布局、遮挡或无关装饰。0 critical · 0 major · 0 minor。
- OpenSpec 变更严格校验、文档新增链接、术语搜索、`git diff --check` 通过。归档同步工作区管理、交易关系和数据库运行时三份主规格。

## 发布与反思

已核对 README、Compose 启动条件、命令、身份合同、功能地图、词表、迁移和评审记录。未新增 CLI 命令、配置变量或投资功能。按 design 中的升级、回退和观察方案准备交付，未执行生产操作。

用户决定的成员范围和预览生效时间只适用于导入，写入相应业务规格。每轮演示直接展示截图、交付前检查并修复明显错位适用于所有 UI 演示，已按用户明确要求写入 AGENTS.md 和 UI 设计规范 §4.3。原生设备验证范围不变。
