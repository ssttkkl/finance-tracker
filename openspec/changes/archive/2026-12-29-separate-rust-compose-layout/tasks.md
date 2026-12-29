## 1. 思考
- [x] B 类。路径跨工程但边界确定，内容可用 Git 树直接比较，无业务语义、UI 或持久化改动。已定位生成器、夹具、测试、容器、CI 和运维入口。

## 2. 计划
- [x] 用户确认同一次交付整理目录。更新跨端规格工具位置，投资继续暂停。

## 3. 任务拆分
- [x] 先验证原测试能发现路径断裂，再修正引用并验证独立构建和跨工程读取。

## 4. 构建
- [x] 移动工程和工具，更新跨工程路径及隐私排除规则。仅移动时三项生成校验、Node 启动诊断测试、Gradle verifyIdentityContracts 均发现失效路径。已修正，Web 镜像和静态站保留生成校验所需文件。

## 5. 审查
- [x] 5a 独立审查对照产品编码规范检查工程边界、异常、资产与发布风险。阻断项为本机未跟踪的原始映射可能进入 Git 或 Web 构建。已覆盖迁移前后的映射、QA 本机材料和缓存，独立复审通过。
- [x] 5b 独立执行 codebase-degradation-review。历史对照脚本曾定位到仓库的上一级，已改为仓库根并验证历史提交和工作树，移除没有调用者且目标不存在的 Playwright 配置。复审通过。生成文件只变来源路径，未改协议、交互或组件，不触发契约和 UI 实现专项。
- Web、Android、iOS 共享 Gradle 校验，页面和使用流程不变。客户端计算盘点中，草稿分摊资格与金额校验、分类上级选择仍涉及本地业务判断，后续需结合服务端合同评估。本次不调整这些行为。

## 6. 测试与 QA
- [x] 2026-12-29 23:11–23:22 CST，在隔离工作树验证，HEAD 和目录变更基线为 e4e8ba9d4，合并目标 9c2ed45fe。归档后 openspec validate --all --strict 通过 41 项，暂存差异检查通过。
- [x] 在 rust/ 执行 cargo fmt --all -- --check、cargo clippy --workspace --all-targets --locked -- -D warnings、cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked。248 通过，1 项投资 PostgreSQL 测试按原设置忽略。gen-identity.py、gen-routes.py、gen-entrypoints.py 的 --check 通过。scripts/verify/run-all.sh --pg 在 SQLite 和隔离的 PostgreSQL 18 online_test 通过启动检查和 28 组验证，含真实 CLI 和 PDFium。
- [x] compose/ 下 Gradle 离线构建使用已有依赖缓存和仓库外镜像配置。:business-contracts:jvmTest、:client-operations:jvmTest、:shared:testAndroidHostTest 复用缓存，排除三类投资联调。:androidApp:assembleDebug、:webApp:wasmJsBrowserDistribution、:shared:compileKotlinIosArm64 通过。:shared:iosSimulatorArm64Test 896 项通过，:shared:wasmJsTest 909 项通过、18 项跳过。未做原生设备操作，无 UI 变化。
- [x] python3 compose/tests/test_build_wasm_web.py 16 项、node --test compose/tests/*.node-test.mjs 7 项、npm --prefix qa/web run test:node 45 项通过。Chromium 390×844 从 http://127.0.0.1:50925 访问新预览服务和临时 Rust 实例，Playwright 9 项通过，覆盖注册、工作区恢复、管理员、收据恢复、分类和导入。无测试失败，未单独归档控制台日志或截图。
- [x] docker compose config、Render 清单和 CI 目录解析、隔离复制 Web 镜像输入后的生成校验、git check-ignore、Moby patternmatcher、211 个变动链接、历史证据树 007bbc77e（735 张截图及 4 份 HTML）、git diff --check 通过。历史脚本 bash -n 和缺少 REF、无旧模块、已有目录不符三个拒绝分支通过。Docker 引擎未启动，未执行镜像构建和旧栈对照，前者由有 Docker 的构建环境验证，后者仅供历史分析。

## 7. 发布
- [x] 同步 README、功能地图、词表链接、脚本说明、部署入口和跨端规格，归档时保留历史正文。用户选择按工程职责整理目录，属于仓库布局，不新增业务或通用编码规则。
- 线上状态单独验证。Render 服务需更新构建目录、检查独立空库、配置暂存并验证就绪和 Web 访问。登录凭据失效时无法确认控制台设置。真实 R2 留上线前，未触碰原库。回退使用同一版本配套的构建路径和数据库，详见设计。
