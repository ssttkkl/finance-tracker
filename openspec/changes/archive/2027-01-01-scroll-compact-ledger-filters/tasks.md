## 1. 思考

- [x] 1.1 B 类。HEAD 与比较基线均为 3b0a569be，验证当前隔离工作树。Web、Android 和 iOS 共用收支浏览与导入核对的月份组件。仅紧凑账本改变筛选滚动，Web 紧凑画布同时调整纵向触摸归属。无数据、服务端或投资功能改动。

## 2. 计划

- [x] 2.1 用户确认上滑收起、任意位置下拉回显、顶栏保留、平板固定、展开到顶后再刷新。单币种在一行显示收支，放不下按组换行，完整显示数字。

## 3. 任务拆分

- [x] 3.1 对照收支浏览、完整刷新及汇总可读性要求，覆盖跨月、触摸、键盘、刷新、多选、单币种、长金额及多币种。

## 4. 构建

- [x] 4.1 Chromium 390 宽上滑前后列表顶部原为 203 px。复用 Material 3 滚动行为，按实测高度移出筛选区。单币种旧版在 320、390 和 1280 宽均多出独立表头，新增三条回归先失败，复用 FlowRow 和 FinanceAmount 后通过。

## 5. 审查

- [x] 5a 独立工程复核覆盖产品范围、状态、失败、刷新与分页边界、输入、精度和复杂度。发现已有焦点时可在隐藏筛选项间切换，已在收起时仅清除组内焦点。复审 390×844 搜索聚焦后上滑，第二次 Tab 进入筛选区时列表从 72 回到 203 px，阻断解除。使用完整月汇总，不按分页重算，不变更写入路径。
- [x] 5b 独立防劣化及 UI 复用复核通过。沿用 enterAlwaysScrollBehavior、主题、间距和公共金额。低风险为 CSS 与窗口等级分别维护 600 断点，已补测 599 和 600 宽，未来改变断点需同步检查。未变更接口、模型或存储，不触发契约专项。
- [x] 5c 文字及术语搜索沿用“收入”“支出”“筛选”，无新增文案。Hallmark audit 与独立设计复核核对层级、对齐、对比度、动态收放及响应式，0 critical、0 major、0 minor。未另测深色主题。

## 6. 测试与 QA

- [x] 6.1 Chromium 使用隔离 SQLite 和真实 ft-server，FT_API_PROXY_ORIGIN=http://127.0.0.1:29381，通过 node qa/web/scripts/run-compose-playwright.mjs compose-cash-month-summary.e2e.ts compose-core-ui-workflows.e2e.ts -g '单币种|流水上滑|筛选覆盖页面|金额筛选拒绝|关闭 Web 详情|month summary|月末滚动|横屏固定|手机长按' --workers=1 验证焦点修复前的汇总及滚动，16 项通过。320、390、1280 的合成工作区分别检查长金额分组及示例同排，390、768、1440 验证多币种，600×320 验证侧栏。补测 390、599 和 600 到顶足量下拉均发出首屏请求。
- [x] 6.2 焦点修复后 Chromium 在 http://127.0.0.1:5359/w/demo-workspace/ 触摸上滑后反向下拉，320×568、390×844 列表顶部从 251、203 移到 72 再恢复，1280×844 始终为 163。http://192.168.1.111:5296/w/demo-workspace/ 于 390 和 1280 宽选择 CNY 并应用，汇总变为一行，未见页面异常和 HTTP 错误。截图见本地 qa/local-evidence/android-ui-audit/p0/scroll/month/，含 dev、lan 目录。
- [x] 6.3 2027-01-01 22:32 +08:00，在 compose 下执行 ./gradlew :shared:compileAndroidMain :shared:compileKotlinIosSimulatorArm64 :shared:testAndroidHostTest :shared:iosSimulatorArm64Test，Android 954、iOS 939 项常规单测通过。使用临时 Gradle init 脚本排除需外部服务的 Android IntegrationTest，未做原生设备交互及钥匙串专项。./gradlew :webApp:wasmJsBrowserDevelopmentWebpack 分别构建演示与在线版本。最终在线版使用仓库预览服务指向开发构建，Chromium 访问 http://127.0.0.1:5362/，Playwright 串行复跑单币种、跨月、触摸收放、焦点与刷新、手机长按和在线导入 9 项通过。导入场景含预期断网恢复，草稿无汇总时仍只显示月份。

## 7. 发布

- [x] 7.1 用户已确认手机月份标题在上、收支在下一行靠右，宽屏收支在月份右侧。已核对功能地图、规格与交付证据。交互与汇总决策限于收支浏览和共享月份汇总，现有金额与组件规范已覆盖一般原则，无需新增通用规则。未改变词表、README、接口、CLI、配置或迁移，双库矩阵不适用。回退本次提交即可恢复固定筛选和原汇总。未部署。
