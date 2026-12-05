## 1. 思考

- [x] 核对 Compose 与 ft 的共用等待流程。Compose 从通用宿主接口继承 500 毫秒等待；按 B 级调整单一客户端节奏。

## 2. 计划

- [x] 用户选定约 1 秒一次。将间隔限定在 Compose 自动状态查询。

## 3. 任务拆分

- [x] 测试先记录查询时间与终态，再调整 Compose 宿主，复核跨端影响和实际浏览器请求。

## 4. 构建

- [x] 在 Android 主机回归测试中用虚拟时间复现查询发生于 0、500、1,000 ms。Compose 会话所有者的等待钩子改为 1 秒后，查询发生于 0、1,000、2,000 ms，且仅发出一次提交并返回原收据。

## 5. 审查

- [x] 独立审查共享等待循环、Compose 宿主和 ft 的原等待钩子。初始查询在循环前发出，取消走独立入口，终态立即结束轮询，原收据读取和 120 秒等待上限沿用现有流程。无阻断发现。无接口、领域模型或 UI 组件变化，契约与 UI 复用专项不适用。

## 6. 测试与 QA

- [x] 2026-12-06，基线 `37dfd61b3`。Gradle `:shared:testAndroidHostTest` 运行新增轮询测试、`LedgerSessionImportsTest` 和 `ImportTaskViewModelTest`，191 项通过。Android Debug 和 Web Wasm 生产分发构建通过。Chromium 通过真实 API 和专用 PostgreSQL 验证取消重开及弹窗打开时先入账两条流程，持续轮询的请求间隔为 1,012–1,020 ms。重新核实可立即发出首次查询。Web、Android、iOS 使用同一 Compose 宿主；共享 CLI 默认值无变化。iOS 模拟器构建因 Xcode 26.2 缺少运行时阻塞，已运行 `:shared:compileKotlinIosSimulatorArm64` 至目标解析步骤。

## 7. 发布

- [x] 更新总览和导入功能地图，核对并同步主规格。用户指定的 1 秒仅适用于 Compose 导入，未推广为通用规则。回退可撤销宿主的等待间隔修改。
