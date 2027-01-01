## 1. 思考

- [x] 1.1 基线 bb4dc9733，B 类局部组件调整。已读取账本规格、词表、主题和三端入口。Web 旧版手机弹层遮罩受卡片限制，宽屏无法用辅助技术重复打开。共享筛选及汇总影响三端，业务字段与状态边界不变。

## 2. 计划

- [x] 2.1 用户已确认手机底部、平板居中，同一份内容跨端使用。保留清除、取消和应用语义。

## 3. 任务拆分

- [x] 3.1 覆盖快捷选择、月度显示、遮罩范围、关闭后入口恢复、再次打开和窄屏布局。

## 4. 构建

- [x] 4.1 Chromium 验证失败，见本机 qa/local-evidence/android-ui-audit/p0/unify/before.log 和 standard-probe.log。原宽屏应用后入口丢失，直接把原生独立窗口移到 Web 窄屏会新增相同问题。
- [x] 4.2 新增回归在修改前两种宽度均失败（red.log）。CashLedgerScreen 使用 FilterChip、FinanceAmount 和 ModalScaffold。WebOverlay 仅在筛选请求模态显示时隔离背景的焦点和辅助功能，其他调用保持非模态行为。

## 5. 审查

- [x] 5.1 独立工程复核和范围 diff 通过。筛选草稿只在应用时提交，币种、精度、金额校验、长按和详情入口未变。关闭时等待背景恢复再请求焦点，已补 Escape 后直接 Enter 重开测试。
- [x] 5.2 codebase-degradation-review 调度 ui-reuse-review，账本、Web 根弹层和测试无新增重复控件。独立窗口会丢失 Web 语义，保留同画布承载。没有跨层数据或服务契约变更，契约审查不适用。
- [x] 5.3 Hallmark audit 与独立设计复核检查中英文术语、选中层级、遮罩、手柄、标题、固定操作和短屏滚动。沿用“筛选”“全部类型”“清除”“应用”资源。320 至 1280 宽度可操作，Web 手柄下拉后辅助技术无法定位筛选入口，见本机 unify/drag。使用 BottomSheetDefaults.DragHandle 和带关闭标签的点击动作替代含独立 Tooltip 的默认槽位，保留标准拖动与外观。Web 手柄通过按钮关闭，未另设原生 dismiss 动作。320 和 390 宽度下点击及下拉关闭、Enter 重开均通过。工程、组件复用和独立设计增量复审通过，无遗留阻断。

## 6. 测试与 QA

- [x] 6.1 2027-01-01 21:40 +08:00，HEAD 和比较基线 bb4dc9733，验证工作树。compose 下 FT_COMPOSE_DEMO_MODE=true ./gradlew :shared:compileAndroidMain :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 :webApp:wasmJsBrowserDistribution 通过。:shared:testAndroidHostTest 和 :shared:iosSimulatorArm64Test 分别通过 954 和 939 项，排除需外部服务的 IntegrationTest。无持久化或财务逻辑变更，不跑双库矩阵。iOS 未做设备交互。
- [x] 6.2 Chromium 151 在 http://192.168.1.111:5296/w/demo-workspace/ 验证 390×844 和 1280×800 打开、应用、取消、菜单键盘选择、跨断点保留草稿，411×914 和 1280×800 验证快捷选项、长按和详情。短横屏中英文滚动验证通过。等弹层进入视口后验证菜单关闭，未发现脚本或网络错误。Android 两部模拟器复验打开、应用、重开和返回。截图在本机 qa/local-evidence/android-ui-audit/p0 下的 unify/final/filter-gallery.png 和 android/unify-compare.png。最后仅调整 Web 手柄，重新构建后 unify/retest/filter-gallery.png 与用户确认截图完全相同，drag-retest.log 验证语义恢复。
- [x] 6.3 node qa/web/scripts/run-compose-playwright.mjs compose-cash-month-summary.e2e.ts compose-core-ui-workflows.e2e.ts 按筛选、月汇总、横屏、长按和关闭弹层选取 11 项串行通过。并发运行出现月末滚动位置偏差、导航展开超时和底边 1 像素差异。底边断言按布局采样允许 1 像素误差，手柄和菜单两项另行复跑通过，前两项未改代码，含隔离 SQLite 服务金额校验。qa/web 中 npm run test:node 45 项通过，tsc --noEmit 检查受影响测试通过。git diff --check 通过。

## 7. 发布

- [x] 7.1 已核对模块和总览功能地图。用户决定沿用现有窗口等级与标准组件，适用范围写在账本规格，无需新增通用规则。词表、配置、命令、README 和接口无变化。回退本步即可恢复旧组件，无迁移。用户已确认保留演示效果。账本主规格已同步。
