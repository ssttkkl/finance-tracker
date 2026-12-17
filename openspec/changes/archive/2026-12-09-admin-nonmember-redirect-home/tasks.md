# 任务：非管理员打开 /admin 回到主页面

## 1. 思考

- [x] 读 `openspec/specs/shared/system-configuration/spec.md`、`authentication/user-workspace-access`、`core/AppRouting.kt`、`app/App.kt`、`app/AppShell.kt`、`presentation/AccessViewModel.kt` 与 `AdminSystemRoutingTest`。
- [x] 确认现状：`parseAppRoute("/admin")` 得到 `SYSTEM_ADMIN`；外壳对非管理员把标题映射成 404 并渲染「Page not found」（`AppShell.kt` 的 `shellTitlePage` 与 `SYSTEM_ADMIN` 分支）。证据：`/tmp/ft-smoke/login-member-03-admin.png`（1440×900，成员账号，标题与内容均为 Page not found）。
- [x] 分级：B 类轻量变更。只改前端路由判定与外壳，不动接口、存储、契约与文案资源；风险集中在三端共享的路由与浏览器历史。
- [x] 需求已由用户明确（「普通成员访问 `/admin` 直接跳转到主页面，url=/」），不涉及新的范围、语义或验收取舍，本轮不重复澄清。

## 2. 计划

- [x] `proposal.md` 记录价值、范围、非目标与影响面。
- [x] delta：`shared/system-configuration` 新增「非管理员打开运维面板回到主页面」，含非管理员、管理员、尚未选定工作区三个场景；白名单判定改为引用 `authentication/user-workspace-access`，不重复定义跨模块合同。
- [x] 实现选择：路由层两个纯函数 `adminPanelRedirect`（目标页）与 `adminPanelRedirectRoute`（目标路由）；外壳按同一判定推导当前页，标题与内容同源，不依赖 effect 时序；跳转用 `replaceBrowserPath`（替换历史而非新增），满足「后退不回到 `/admin`」。
- [x] 非目标：不改后端 403；不改管理员面板内容；不为跳转加提示文案或中间页。

## 3. 任务拆分

1. [x] `AdminSystemRoutingTest` 增加回归：判定结果、目标路由（带/不带工作区、字段清理）、外壳标题同源。
2. [x] `core/AppRouting.kt` 新增 `adminPanelRedirect`、`adminPanelRedirectRoute`。
3. [x] `app/AppShell.kt`：`DestinationScaffold` 内推导 `page`，标题与内容分发都用它；删除 `SYSTEM_ADMIN` 分支里与 `NOT_FOUND` 逐字重复的 404 回退渲染；删除多余的 `shellTitlePage`。
4. [x] `app/App.kt`：新增替换地址的 `LaunchedEffect`，调用 `adminPanelRedirectRoute`。
5. [x] 文档：`docs/shared/feature-map.md`、`compose/README.md` 的「非管理员看到 404」改为主页面。

## 4. 构建

- [x] 先红：仅保留新测试、暂存实现改动后 `:shared:wasmJsBrowserTest --tests com.finance.tracker.AdminSystemRoutingTest` 编译失败（`Unresolved reference 'adminPanelRedirect'`；并暴露 `shellTitlePage` 原本被 `@Composable` 标注、纯函数测试不可调用）。
- [x] 后绿：实现落地后 `AdminSystemRoutingTest` 8 项、`AdminSystemConfigViewModelTest` 9 项，失败 0（`:shared:wasmJsBrowserTest`，2026-12-09）。
- [x] `:webApp:wasmJsBrowserDistribution`、`:shared:compileAndroidMain` 通过。

## 5. 审查

5a（范围与代码）+ 5b（代码库防劣化，含 `ui-reuse-review` 关注点）由独立只读上下文执行，结论如下（按严重级别）。

### 采纳并已改

- **major｜核心验收只靠手测**：目标路由构造（工作区注入、`invitationToken`/`unmatchedPath`/`assistantConversationId` 清空）和「替换而非新增历史」缺自动化。处置：抽出 `adminPanelRedirectRoute` 并补 3 条测试（`/w/w1/`、`/`、字段清理），测试从 6 项增到 8 项。
- **minor｜跳转前一帧内容区为空**：原来靠 effect 在下一帧纠正，标题已是主页面而正文为空。处置：`DestinationScaffold` 内先推导 `page = adminPanelRedirect(...) ?: state.route.page`，标题与 `when` 分发都用它，形状正确不依赖 effect 时序；`shellTitlePage` 因此多余，已删除。
- **minor｜规格与实现不一致（工作区未选定时）**：`accessPhase != AUTHENTICATED` 时不跳转，`/admin` 会停在工作区选择页，与「MUST 替换地址」的无条件表述冲突。处置：delta 增加「尚未确定工作区」场景，并写明选定工作区后再回主页面。
- **minor｜跨模块合同重复**：白名单为空场景重复了 `authentication/user-workspace-access` 的既有合同。处置：delta 改为引用该能力，不再复述；相应场景删除。
- **minor｜注释与实现漂移**：`shellTitlePage` 注释写「避免闪一下 404」，而 404 渲染分支已删除。处置：函数删除，注释随实现一并消失。
- **minor｜冒烟证据缺管理员 reload 与路径细节**：处置见第 6 阶段，补齐管理员刷新与视口、URL、步骤、截图目录。
- **nit｜effect 内用 VM 最新会话 vs 组合期快照**：处置：补一行注释说明为什么读 `accessViewModel.state.value.session`。

### 复核后不成立

- **major｜「管理员刷新 `/admin` 会落到 404」**：复核代码与实测均不成立。`WORKSPACE_PREFIX` 是 `/w/`，`parseAppRoute("/w/<id>/admin")` 得到 `SYSTEM_ADMIN`（审查引用的 `AdminSystemRoutingTest` 断言的是字面量 `/workspace/w1/admin`，与该路径无关）。实测：管理员打开 `/admin` → 地址归一为 `/w/<id>/admin` → 刷新 → 仍是面板，地址不变（`/tmp/ft-smoke/redir-05-admin-reload.png`）。故不改归一化 effect，也不改 `appPathForRoute`。

### 记录为遗留（不在本 change 范围）

- **管理员不属于任何工作区时打不开面板**：客户端 `AUTHENTICATED` 需要已选定工作区（`AccessViewModel`），这类管理员停在 `WorkspaceAccessScreen`。属既有客户端门槛，服务端 `SystemAdminAccessTest` 已覆盖其身份判定；rows 已登记在 `openspec/changes/archive/2026-12-09-system-config-admin-llm/tasks.md` 的后续跟进里，本 change 不修。
- **离线时身份标志可能滞后**：离线恢复用缓存会话里的 `system_admin`，刚加入白名单的管理员离线打开 `/admin` 会被送回主页面，联网后恢复。面板本身需要联网，故只记录风险，不加特例。
- **`route.copy(page = …, workspaceId = …, 清三个字段)` 在 `App.kt` 出现 4 次**：本次已把其中一处收敛到 `adminPanelRedirectRoute`，其余三处（选页、返回、关二级页）属既有结构，留给后续统一。

## 6. 测试与 QA

- [x] 真实浏览器冒烟（Chromium headless，生产 wasm 构建 + 同源反代 `http://127.0.0.1:8080`，1440×900）：
  - 成员 `member@example.com` 打开 `/admin` → `page.url()` 变为 `/w/cb2ad862…/`，主页面渲染（`redir-01-member-admin.png`）。
  - 在同一地址 reload → 仍是 `/w/cb2ad862…/`（`redir-02-member-reload.png`）。
  - 浏览器后退 → 仍是 `/w/cb2ad862…/`，未回到 `/admin`（`redir-03-member-back.png`）。
  - 管理员 `ops@example.com` 打开 `/admin` → 面板正常，未跳转（`redir-04-admin.png`）；在该地址 reload → 仍是面板（`redir-05-admin-reload.png`）。
  - 紧凑视口 390×844 下成员打开 `/admin` → 主页面，无空白帧（`redir-06-member-compact.png`）。
  - 截图与脚本在 `/tmp/ft-smoke/`（仓库外，不入库）：`redirect-smoke3.mjs`（成员宽屏 /admin → reload → 后退、成员紧凑屏 /admin、管理员 /admin → reload）。登录页按坐标点击，需等 30s 待渲染完成后再输入。
- [x] 跨端影响：共享层路由与外判定，Web、Android、iOS 同源；原生端无 URL，仅表现为回主页面；无接口、存储、文案资源变化。原生端只做相称编译（`:shared:compileAndroidMain`），未跑设备交互。

## 7. 发布

- [x] 文档收尾：`docs/shared/feature-map.md`、`compose/README.md` 与本 change delta 同步。
- [x] 归档：`openspec archive admin-nonmember-redirect-home --yes` → `openspec/changes/archive/2026-12-09-admin-nonmember-redirect-home`；主规格 `shared/system-configuration` 同步新增该要求（+1 新增，其余不变）。
- [x] 归档后 `openspec validate --all --strict` 通过：`Totals: 42 passed, 0 failed (42 items)`。
- [x] 视觉无变化（仅跳转目标），未触发 Hallmark 预检与设计复核。
