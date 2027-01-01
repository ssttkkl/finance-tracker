# 认证模块

[注册](../../rust/crates/ft-server/src/auth.rs)成功后直接登录，重复邮箱返回冲突，注册页在提交按钮上方提示“该邮箱已注册，请直接登录。”注册密码允许 12 至 256 个 Unicode 标量值，登录按原文验证。注册不授予已有工作区权限。未知邮箱和密码错误返回同一登录错误。需要会话的请求只能携带一个 `Authorization` 请求头，即使两个值相同也会被拒绝。

`ft-cli auth` 与 Compose 的注册、登录、读取会话和退出共用 [Rust 身份合同](../../rust/crates/ft-contracts/identity.json)。注册和登录按字段名提交邮箱和密码。服务端拒绝按位置排列的数组，不创建用户或会话。登录响应缺少用户 ID 或工作区列表时，客户端拒绝替换令牌。终端安装和密码输入见[账本 CLI](../../compose/README.md#账本-cli)。


[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

本模块包含 **1 项页面级功能**：F-01 登录与注册。认证与工作区入口的页面外壳见 [共享规则](../shared/feature-map.md)。

## F-01 登录与注册

**入口：** 未登录时从应用入口打开。登录和注册是同一页面的两种模式。提交时，表单会滚到首个需要修正的输入框。键盘打开时仍可滚动查看密码要求、确认密码和提交按钮。

**主路径：** 启动或刷新 → 恢复有效会话 → 进入当前工作区；没有有效会话 → 登录或切换注册 → 认证成功 → 进入已有工作区，或进入 F-02 选择／创建工作区。

**失败与恢复：** 认证失败保留表单，可修改输入或重试。

登录、注册或切换工作区后，客户端用当前会话在线读取账本。输入错误的密码不会撤销原令牌。[会话仓库](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/SessionCacheRepository.kt)将请求失败的原因交给登录页，网络请求无法发出时显示“网络异常”。旧会话失效时只清理该会话的数据，保留新会话的未决记账操作。最后一个会话清空后再删除共享密钥。验证范围见[在线客户端任务](../../openspec/changes/archive/2026-12-29-compose-online-client/tasks.md)。

### 实现与验证证据

登录／注册使用 `FinanceTheme` 下的标准 Material 3 浮动标签、辅助文本和控件形状，与工作区和未登录邀请共用响应式外壳与居中卡片。Web Chrome 和 Android 的既有入口 QA 记录见 [入口呈现任务](../../openspec/changes/archive/2026-10-12-app-shell-entry-presentation/tasks.md)；历史结果不代表所有平台和状态已验收。

- [`AccessScreens.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/AccessScreens.kt)
- [`AuthResponsiveShell.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/AuthResponsiveShell.kt)
- [`webApp`](../../compose/webApp/build.gradle.kts)
- [`androidApp`](../../compose/androidApp/src/main/kotlin/com/finance/tracker/MainActivity.kt)
- [`iosApp`](../../compose/iosApp/iosApp/ContentView.swift)
- [`auth-page-spacing-shell`](../../openspec/changes/archive/2026-10-12-auth-page-spacing-shell)

## 相关规格

- [认证页面](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/AccessScreens.kt)
- [认证与工作区访问规格](../../openspec/specs/authentication/user-workspace-access/spec.md)
