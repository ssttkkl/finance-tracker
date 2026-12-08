## 1–3. 思考、计划与任务拆分

- [x] C 类局部文案修复。用户已逐字定稿。核查共享资源、表单调用点与原保存恢复规格。基线 `5c72b94bc` 的资源断言失败，Chrome 390 × 844 实测显示旧提示。

## 4. 构建

- [x] 默认中文及两套简体中文资源采用同一定稿，资源断言通过。沿用现有状态和反馈组件。

## 5. 审查

- [x] 独立复核资源覆盖、唯一调用点、无法继续原保存时的返回入口及 delta，未发现阻断。鉴权、契约、组件、交互及主题无差异，无需追加契约或 UI 复用专项。Hallmark 复核实际提示的层级、文案及换行，宽窄屏均完整可读。

## 6. 测试与 QA

- [x] 2026-12-07，Chrome 390 × 844 与 1440 × 900 在隔离的本机预览 19778 使用当前 Web 开发构建。注入不可解码的本机待恢复记录，点击「记一笔」，逐字检查完整提示，确认保存按钮隐藏，然后点「返回」。零写入请求，无额外页面异常。证据为 `/tmp/cash-save-copy-qa/browser-{old,new}.log` 及 `{mobile,wide}.png`。
- [x] `FT_COMPOSE_DEMO_MODE=false FT_API_ORIGIN= ./compose/gradlew -p compose :shared:testAndroidHostTest --tests '*CashCreationViewModelTest' :shared:iosSimulatorArm64Test --tests '*CashCreationViewModelTest' :webApp:wasmJsBrowserDevelopmentWebpack --continue` 通过。Android 和 iOS 各 6 项测试通过。Web、Android 和 iOS 共用原表单及字符串资源；原生设备交互未执行。

## 7. 发布

- [x] OpenSpec 严格校验 39 项通过，`git diff --check` 通过。现有功能地图与词表仍准确。用户定稿属于单条状态提示，沿用现有 UI 用语规则。
