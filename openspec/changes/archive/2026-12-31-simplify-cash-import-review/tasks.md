## 1. 思考

- [x] 核对导入会话、账本、账户准备、来源问题和跨端展示合同。B 类局部修复与小步交互改动，范围见设计。

## 2. 计划

- [x] 依用户确认收敛核对、草稿修改、账户分组与文件故障。沿用现有组件和导航，完成设计预检。

## 3. 任务拆分

- [x] 测试覆盖金额一致、组合与多个缺项、草稿直达、子类型、权限、重选、服务故障、结果读取、重复请求及重试。覆盖跨行 CSV、工作表行号、无证据和旧响应、错误位置组合。用真实浏览器复现 Web 菜单关闭后旧节点滞留，验收选择、取消、连续打开、原表单定位与键盘。核对输入更新、清空回退、子类型和组合缺项、保存后状态及退出清理失败。跨断点保留编辑，灰色锚点不能改选。按账本字段规则检查分摊输入超限、首错定位与多个问题并存。两行分摊同时填错，提交后逐位改正第一行，验证输入不会跳到第二行。测试同一位置重选文件后丢失响应再刷新，测试旧草稿仅自动补子类型时暂存和退出。

## 4. 构建

- [x] 失败回归覆盖同一草稿的多个缺项、合计矛盾、清除和补回，保存后直达修改。服务端按不同字段保留资金、账户和类型问题。重算后撤下已处理问题，客户端按实际输入更新，仍由服务端决定是否入账。缺项、错误和保存共用同一份修改内容。自动预选可单独暂存，退出只保护用户编辑。
- [x] 一套分页读取取代预览的双重首屏请求和游标。统一预览金额、错误解释与只读详情。账户操作立即生效，退出不撤销，未决请求保留恢复入口。文件重选区分新输入与密码重试，保留各文件的错误编号，文件名同服务端文件引用匹配。提交成功先展示收据，失败重试只重做尚未完成的保存或读取。
- [x] 补充可空记录位置字段，`python3 rust/scripts/gen-identity.py` 同步 Kotlin。CSV 记录、Excel 行和无位置的 PDF 沿用现有诊断位置。Web 导入和草稿复用 WebRootOverlay 和 Material 选项，修复独立弹窗残留的语义节点。辅助技术名称包含字段与错误。保留输入、调整焦点请求和宽窄屏切换。Android 设备测试补齐既有宿主构造缺失的配置仓库替身。

## 5. 审查

- [x] 5a 独立工程、产品、设计与最终 diff 按产品编码规范检查保真、校验、并发、权限、可恢复性、复杂度和回退。高风险发现包括分页失效后仍可确认、已成功写入后恢复信息失败被当作未提交、跨断点丢输入、金额修正时光标跳到另一账户。改为失效即停、收据优先、按草稿保留输入、只在提交报错时定位。逐位输入验证第一账户金额留在原行。
- [x] 中风险发现包括重选中断或过期后的刷新、同一批不同错误串号、丢失响应后新行号配上旧文件名、退出清理失败、账户重名后重置表单、禁用菜单仍能改选、旧草稿唯一子类型不能暂存、合计或账户错误未按当前输入更新。对应回归由失败转绿，独立复审无剩余阻断。没有降低转正式、关联或币种校验。
- [x] 5b 独立执行 `codebase-degradation-review`。`contract-design-review` 覆盖版本、可选位置组合、预览与详情、错误阶段、幂等和会话恢复。`ui-reuse-review` 覆盖列表、草稿、文件、账户和弹层，重用现有组件，移除重复明细、补齐按钮和撤销流程。其他页面及原生端不启用 Web 菜单。视觉和原生设备实测不属于两项专项审查。
- [x] Hallmark audit 与独立设计复核检查信息层级、资产与已有颜色、提示靠近字段、长表单滚动、宽窄屏、键盘与触控。复核本轮脱敏截图及文字，搜索旧撤销、补齐和待处理用语。视觉项 critical 0、major 0、minor 0。用户已确认本轮演示。列表原有统一的“草稿待补充”文案会误导已经补齐的用户。按用户另行确认的统一“草稿”方案，单独跟进列表文案与详情缺项。

## 6. 测试与 QA

- [x] 2026-12-31 00:38 +0800，HEAD 与比较基线均为 1d8db00cdec431e94e76dddbf086bf4ed70c8067，覆盖本步工作树。Rust 命令在 rust 目录执行。
- [x] `cargo test --locked -p ft-core -p ft-import -p ft-server --no-fail-fast` 215 项、`cargo build --locked -p ft-cli -p ft-server`、`cargo clippy --locked -p ft-core -p ft-import -p ft-server -p ft-contracts --all-targets -- -D warnings`、`python3 scripts/verify/parse-worker.py target/debug/ft-server` 通过。`bash scripts/verify/cli-e2e.sh` 在 SQLite 和显式 `FT_TEST_POSTGRES_URL` 的 PostgreSQL 18 专用 `_test` 库各 167 条断言通过。两库运行 `python3 scripts/verify/cash-page.py` 与 `python3 scripts/verify/associations.py`，含访问控制、位置字段、缺项测试、重放及性能检查。双库留出 96 份合成响应供客户端验证。
- [x] 隔离 SQLite 用 `ft-cli import` 逐页读取 19 份实单、确认与重放。12,722 笔含 37 笔草稿，重导新增、修改均为 0，版本不变。对照 368 条 CSV、425 行微信工作表、另行重导的 953 行建行工作表与原表，位置一致。工行 PDF 1,633 行无虚构行号。上海时区和 UTC 各 40 个月，预览与账本各 125 项非零汇总差异 0。仅四份支付宝文件保存 3,190 笔，剩 5 笔待分摊。
- [x] 跨端影响检查。三端共用 Compose、读取校验、账户与草稿状态。Web 另修复选择器，Android 和 iOS 沿用原生菜单。JDK 21 在 `compose` 执行 `./gradlew --offline :shared:compileAndroidMain :androidApp:compileDebugKotlin :shared:compileAndroidDeviceTest :shared:compileKotlinIosArm64 :shared:iosSimulatorArm64Test :shared:compileKotlinWasmJs :client-operations:jvmTest :shared:testAndroidHostTest`。使用校验过的本机 Gradle 缓存和本轮 `FT_PAGE_FIXTURES`。Android 主机 952 项、iOS 模拟器单测 915 项、JVM 35 项通过。另过滤暂停的投资模块 3 个依赖专用服务的集成测试类共 5 项。iOS 链接有本机缓存警告，实际产物及单测正常。原生设备交互按默认范围未执行。
- [x] `qa/web` 下 `npm run test:node` 45 项、`npm run test:e2e -- tests/compose-live-demo.e2e.ts tests/compose-core-ui-workflows.e2e.ts tests/compose-local-import.e2e.ts` 按登录和受影响导入用例筛选 21 项通过。Chromium 151，`http://127.0.0.1:52397`，390×844、960×900、1440×1050。登录、切换工作区、滚动、预览、重选、四渠道取消保留币种、账户冲突、重复确认、重试、草稿与转正式。人工核对 trace 的预置离线、断连、409、404、410、503 和 Wasm 运行时弃用提示，无额外页面异常。额外本机浏览器验证丢失响应后渠道名与正确行号、唯一子类型直接暂存与退出、鼠标打开后首次触控关闭、Esc 和方向键。在 `http://127.0.0.1:53984/trial` 的独立合成账本演示。复核 `review-detail.png`、`payment-errors.png`、`draft-compact.png`、`draft-type-compact.png`、`draft-complete-compact.png`、`split-limit.png`、`saved-draft.png`、`account-conflict.png`、`file-interrupted.png` 和两种收据失败截图。用户确认界面与交互。
- [x] 编译、单测与浏览器操作在 2026-12-30 22:38 至 23:47 +0800 的 `156d0e4278b8d83010b2ac7b2e1b0f52b1b2ffc4` 工作树执行，包含共同验证的 `preserve-alipay-payment-components`。先单独提交付款项，再核对全部 77 个受影响的实现、测试与说明文件内容一致，按差异重跑契约生成及规格检查。
- [x] OpenSpec 严格校验与 `git diff --check` 通过。

## 7. 发布

- [x] 核对词表、入账和导入说明、账户及总览功能地图、命令与持久化示例、评审入口和链接。脱敏评审存于 `docs/reviews/cash-import.md`。未新增命令、配置、数据库迁移或第三方依赖。用户决定已写入对应导入、账户和账本规格。单渠道同名账户按工作区假设处理，合并仅按已有选项，不上升为全局规则。表单聚焦属于既有验证规则，不新增通用规范。
- [x] 发布前同步客户端读取能力，旧临时预览需重新准备。回退需保留已经生效的账户改动、已保存流水和提交凭证。用 `openspec-sync-specs` 核对并同步账户独立命令、退出保留账户和单一渠道选择三个完整要求。旧撤销选择被保留已生效操作的场景取代，保留并发保护和未知结果核对。其他能力交由 `openspec archive simplify-cash-import-review -y` 同步。仅归档并推送当前分支，不操作生产。观察导入失败、旧会话恢复及草稿分摊提示。
