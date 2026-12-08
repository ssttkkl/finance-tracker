## 1–3. 思考、计划与任务拆分

- [x] C 类测试合同修复。基线 `e71b7225c` 上从 PR #127 日志定位两项 Web E2E，实际 Chrome 复现 GET 误解析和分页响应误读。性能失败日志均符合超出耗时或 RSS 预算。
- [x] 基线 `0e29635ab` 上的 GitHub trace 显示注册入口已挂载，但强制点击时不可见。修复限于此测试的操作同步，没有用户可见行为变化。
- [x] 注册修复后的本机全量 Chromium 运行复现记一笔类型选择坐标不同步。失败截图中最终三个选项对齐，布局断言需在稳定时统一采样。
- [x] GitHub 的 `47806911271` 和 `47806911303` 在 `a9b91cec9` 复发 401/403 擦除用例空白异常，后一轮也影响离线重开。将测试浏览器中每次真实账本查询 Worker 请求延迟 2.1 秒，本机 Chrome 158 经相同步骤复现两个用例和同样的 Gradle `Error`，XML 定位为 Mocha 默认的 2 秒上限。远端旧报告仅有异常类型，无法定位当时的具体延迟环节。

## 4. 构建

- [x] 修正助手能力请求和只读脚本夹具、分页缓存断言。保留工具面板关闭与滚动、零写入、断网重开和金额断言。验证只改 Web 测试，共享及原生端产品代码未触及。
- [x] 注册入口和提交按钮复用现有稳定点击操作。在实际浏览器中暂时延迟注册入口可见性，原代码出现同样的 `Element is not visible`，修正后完成注册。
- [x] 使用现有布局等待和同帧坐标采样复测记一笔，保留原动作和布局断言。
- [x] Wasm 浏览器测试的 Mocha 上限设为 15 秒。Gradle 输出完整异常。两套 GitHub 工作流在 Wasm 测试步骤失败时保留 XML 和 HTML 报告。

## 5. 审查

- [x] 独立复核确认保留分页金额、缓存发布、离线恢复和工具面板的定位与零写入断言。无业务代码或协定变化，UI 复用与契约专项不适用。
- [x] 独立复核注册按钮的可见定位、视口与尺寸、注册成功和实际请求体断言。没有阻断项。变更限于 Web 测试，共享实现和 Android、iOS 行为无变化。
- [x] 独立复核记一笔仍要求三个按钮严格纵向对齐、等宽、铺满表单宽度，保留键盘切换、草稿值和放弃确认。显式检查从左到右的选项顺序。无阻断项。
- [x] 独立复核 Wasm 测试框架的等待与报告范围，生产 Worker、撤权存储／旧对象围栏和离线重开的实际断言均未更改。无阻断项。

## 6. 测试与 QA

- [x] `CI=1`、Chrome 158、本机后端与合并后的 Web 构建，两项原失败场景复跑通过。证据 `/tmp/rainy-pr127/{web-red,web-final}.log`。
- [x] Wasm 失败用例单跑、`:shared:wasmJsTest` 全量及三次强制重跑均通过。原 CI 只报 `Error`，未取得缓存清理失败阶段，保留全部断言。证据 `/tmp/rainy-pr127/wasm-{red,full,repeat-*}.log`。
- [x] `0e29635ab` 的助手和离线修复经 GitHub run `47794177119` 验证通过。该轮唯一 Web E2E 失败为注册入口不可见。Compose client 的 GitHub 注解确认 macOS arm64 runner 容量受限，任务未获分配且没有执行步骤。
- [x] 2026-12-07，基线 `0e29635ab` 和 `origin/main@46c5e39a` 上的注册测试修复，在正式 Web 预览和 `CI=1` 下以 Playwright Chromium 151 连续重跑 8 次通过，Node 24 补跑 4 次通过。延迟可见性探针和重复执行证据位于 `/tmp/rainy-pr127/web-registration-*.log`。
- [x] 同一 Chromium 预览下，记一笔类型组测试修复前 10 次失败 8 次，修复后 10 次全部通过，补验布局顺序后 4 次全部通过。证据 `/tmp/rainy-pr127/web-cash-layout-{before,after,order}.log`。
- [x] Node 24 的 `npm run test:node` 44 项通过。实际重跑 `:shared:wasmJsBrowserTest --rerun --no-configuration-cache`，1,106 项中 24 项跳过，零失败。证据 `/tmp/rainy-pr127/{web-node24-final,wasm-browser-pr-rerun}.log`。
- [x] 在正式 Web 预览和本机 SQLite 后端，以 Node 24、Playwright Chromium 151、`CI=1` 执行完整 Web E2E，76 项通过、8 项沿用已有跳过。证据 `/tmp/rainy-pr127/web-ci-final.log`。
- [x] `a9b91cec9` 的最终 Web 修改用同一设置按 CI 的单 worker 完整复跑，76 项通过、8 项跳过。证据 `/tmp/rainy-pr127/web-single-worker.log`。
- [x] 2026-12-07，在 `a9b91cec9` 上用同一 Gradle／Chrome 158 跑 Worker 延迟探针，2 秒时两项失败、15 秒时两项通过。保留 2 秒再运行能从 Gradle 直接读到超时详情。退出探针后实际运行 `:shared:wasmJsBrowserTest --rerun :shared:wasmJsTest --no-configuration-cache`，1,106 项中 24 项已有跳过，零失败。Workflow actionlint、Karma 脚本语法及 diff 校验通过。证据 `/tmp/rainy-pr127/wasm-{gradle-delay-*,gradle-full-diagnostic,test-15s-full}.log`。
- [ ] 核对远端非性能检查。

## 7. 发布

- [x] 校验 diff 和 OpenSpec。修复仅涉及测试合同，现有产品行为、功能地图和性能预算没有变化。性能排除仅适用于本次 PR 排障，无需增加通用规则。
