## 1. 思考

- [x] 1.1 基线 `9ffee017a`，隔离分支 `violent-pony`。核对走查 07、13、55、60、当前规格与待归档的走查修复。外框、复用列表和跨端交互均受影响，按 A 类验证。无持久化或服务端变化。

## 2. 计划

- [x] 2.1 记录长按、取消悬浮按钮、工具栏右侧操作与紧凑布局决定，列明信息架构、删除项、设计预检、验收和跨端影响。
- [x] 2.2 用户于 2027-01-01 确认按当前原型接入。Chromium 151 在 320、360、390、411、768、1280 像素宽验证接入应用骨架的原型，覆盖普通态和多选态下账户、分类、流水类型的图文配对及窄屏换行、手机全屏与宽屏侧边详情、删除标题和输入标签的名称同步。交互证据在本机 `qa/local-evidence/android-ui-audit/p0/preview/`。HTML 的演示列表和底层原有详情通过定位衔接，最终客户端直接调用原详情。

## 3. 任务拆分

- [x] 3.1 平台构建、原型、失败测试、布局、演示、复核及跨端回归按依赖顺序进行。共享层承担操作与布局。Web 验证导航、键鼠与遮罩，Android 验证手机和平板触控与字号，iOS 验证编译和单测。

## 4. 构建

- [x] 4.1 隔离仅 Android 可用的窗口选项，保留原生配置并恢复 Web 构建。证据 `qa/local-evidence/android-ui-audit/p0/build-web-baseline.log`。基线命令 `cd compose && FT_COMPOSE_DEMO_MODE=true FT_API_ORIGIN= ./gradlew :webApp:wasmJsBrowserDistribution --no-configuration-cache` 在两个共享文件报错 `No parameter with name 'decorFitsSystemWindows' found`。
- [x] 4.2 Chromium 151 在旧客户端 360、411、1280 像素宽运行 15 项断言均失败。相邻月份交接时手机重叠 22 像素、平板重叠 39 像素，成员邮箱仅余 32 像素，主要操作仍在底部，删除框未显示目标。新增位移单测在旧版缺少实现。证据见本机 `qa/local-evidence/android-ui-audit/p0/red/{check,unit-before}.log`。
- [x] 4.3 实施账本顶栏、紧凑筛选、金额和分组交接，保留原本状态与权限。
- [x] 4.4 成员身份优先显示。用户确认删除弹窗保留 Material 3 输入框自身的浮动标签。改名后使用新名称，旧名和空值不可提交。已复验聚焦、输入、清空、取消和长名称。

## 5. 审查

- [x] 5.1 独立工程及范围审查通过。检查权限、选中状态、分页、金额来源、离开页面、窗口边界、测试和回退。修复超长工作区名遮住按钮、改名后输入未更新确认状态、短屏展开侧栏时汇总被裁切。600 × 320 中英文固定侧栏后，首行金额完整，仍有 63 像素明细区。确认测试由实际邮箱识别移除对象，模拟响应含本人和工作区范围。未改正式财务逻辑、存储或权限。
- [x] 5.2 独立代码库防劣化及 UI 复用复审通过。恢复待确认与全部类型同组、待处理行警示色和各窗口的月份排布。复用原有选择控件、权限文案、金额颜色、表格内缩和焦点令牌，保持共享组件职责。无需后端契约专项。
- [x] 5.3 Hallmark audit 与独立设计复审通过。核对顶栏操作层级、金额对齐、图标与小字、空态、明暗主题、键盘焦点、字号、跨月滑动和长名称。权限菜单显示目标邮箱，焦点可见且关闭后返回触发处，深色多选操作文字对比度至少 4.72∶1。待处理底色与选中边线同时可辨。原四项主要问题已清零。极窄英文标题仍可省略，主要操作保留，属于非阻断项。按范围检索旧入口和用户文案，无残留的悬浮菜单入口。

## 6. 测试与 QA

- [x] 6.1 2027-01-01，分支 `violent-pony`，比较基线 `9ffee017a`。演示仓库单独提交后 HEAD 为 `feb08d60b`，构建与验证使用的源码相同。本机证据根目录为 `qa/local-evidence/android-ui-audit/p0/`。
- [x] 6.2 在 `compose/` 使用 `FT_COMPOSE_DEMO_MODE=true FT_API_ORIGIN=` 运行 `./gradlew :shared:compileAndroidMain :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 :webApp:wasmJsBrowserDistribution --no-configuration-cache`。全部成功。运行 `:shared:testAndroidHostTest :shared:iosSimulatorArm64Test`，通过 Android Host 954 项和 iOS 939 项。通过外部 Gradle 初始化脚本排除需要外部服务及双库响应的 `*IntegrationTest*`。没有存储、后端或投资变更，未执行双库契约、投资及性能专项。见 `web-v5/build-client.log` 和 `regression/units.log`。
- [x] 6.3 Chromium 151 在 `http://192.168.1.111:5296/w/demo-workspace/` 及其 `workspace-management` 页面验证 320、360、390、411、768、1280 像素宽。触屏长按、复选、分类与删除取消、详情返回、刷新、记账、导入、筛选、权限菜单、改名后删除确认及 255 字目标通过。核对跨月正反滚动、固定侧栏、极矮窗口，未见页面脚本或请求错误。见 `web-v5/`、`regression/layout6/`。
- [x] 6.4 Android 模拟器手机 1080 × 2400、平板 2560 × 1600 验证长按或勾选、取消、详情呈现和删除标签。手机补验 360 dp 宽、150% 字号，合成长邮箱另有独立样例。见 `android/{p,t}-v5-*.png` 及 `android/p-large-members.png`。未在 iOS 执行设备交互。iOS 发布前可用相同路径核对触控和软键盘。
- [x] 6.5 在 `qa/web` 运行 `npm run test:node` 通过 45 项。仓库根目录运行 `FT_API_PROXY_ORIGIN=http://127.0.0.1:29381 FT_API_ORIGIN= node qa/web/scripts/run-compose-playwright.mjs compose-cash-month-summary.e2e.ts compose-management.e2e.ts compose-core-ui-workflows.e2e.ts -g 'month summary|月末滚动|横屏固定|手机成员邮箱|手机长按|批量设置分类只刷新|关闭 Web 详情|移除成员在确认前|管理角色' --workers=2`，非演示客户端、隔离 SQLite 服务及合成成员响应共 13 项通过。测试按窗口滚动到成员区，以完整邮箱定位移除按钮。见 `regression/online-final.log`。TypeScript 5.9.3 对六份变更测试执行 `tsc --noEmit --skipLibCheck --target es2023 --module esnext --moduleResolution bundler` 通过。
- [x] 6.6 OpenSpec 1.7.0 对本变更和三个受影响的主规格严格验证通过。核对相关链接、术语和差异，无空白错误。

## 7. 发布

- [x] 7.1 同步账本、工作区、跨端展示规格与功能地图。手机长按、独立顶栏、图标与删除目标均为对应业务的明确决定，现有通用规则已覆盖组件和无障碍要求，无需新增跨产品规范。README、命令、配置与词表无新增概念或操作变化。保留其他在途变更。若有问题，成组回退本次界面、资源和测试并保留平台对话框编译修复。后续关注极窄英文标题、超长身份及小窗口滚动。未创建 PR 或部署。
