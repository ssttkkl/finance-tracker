# 任务：运维面板接入侧边导航

## 1. 思考

- [x] 读 `app/AppNavigation.kt`（`AppDestination`、`appDestinations`、`titleKeyFor`）、`app/AppShell.kt`（`NavigationDestinations`、`RailGlyph`、`navigationGlyphFor`、抽屉与 rail 两处调用点）、`core/AppRouting.kt`、主规格 `shared/system-configuration`、`AdminSystemRoutingTest`、`AppNavigationTest`。
- [x] 现状：`appDestinations` 是静态列表，`AdminSystemRoutingTest` 断言其中不含 `SYSTEM_ADMIN`；主规格写「运维面板 MUST 继续不出现在主导航中」。用户本次要求「接入侧边导航，并且只有管理员能看到」，与本 change 相关的要求需要 MODIFIED。
- [x] 平台范围沿用既有决策：锚点仍为「仅 Web 提供入口」，`navigationDestinations` 以 `getBrowserLocation() != null` 判断，Android 与 iOS 不新增入口。用户本次只要求侧边导航与管理员可见，未要求改平台范围。
- [x] 分级：B 类。只改导航条目可见性与图标，不动路由、接口、存储；风险是导航列表被其他测试引用。

## 2. 计划

- [x] `proposal.md` 记录价值、范围与影响。
- [x] delta：MODIFIED 既有「非管理员打开运维面板回到主页面」要求（去掉「不出现在主导航」），新增「运维面板入口只对系统管理员显示」要求，含管理员、成员、原生端三个场景。
- [x] 实现选择：新增 `navigationDestinations(systemAdmin, hasBrowserLocation)` 纯函数，`appDestinations` 本身不变（其余测试仍按基础列表断言），`NavigationDestinations` 改为接收条目列表；图标用 `ic_build`（扳手），与工作区管理的齿轮区分。
- [x] 非目标：不改 `/admin` 路由、非管理员回主页面逻辑与接口权限；不新增文案（复用既有 `navigation_system_admin`）。

## 3. 任务拆分

1. [x] `AdminSystemRoutingTest` 改为断言：成员看不到、非浏览器端的系统管理员看不到、Web 端系统管理员可见且排在末尾、基础列表不变、标题键不变。
2. [x] `app/AppNavigation.kt`：`systemAdminDestination` 与 `navigationDestinations(...)`。
3. [x] `app/AppShell.kt`：`NavigationDestinations` 接收 `destinations`，抽屉与 rail 两处按会话身份传入；新增 `NavigationGlyphKind.ADMIN` → `ic_build`，并在 `navigationGlyphFor` 中映射 `SYSTEM_ADMIN`。
4. [x] 文档：`docs/shared/feature-map.md`、`compose/README.md` 说明入口位置与可见范围。

## 4. 构建

- [x] 先红：新断言在实现前编译失败（`Unresolved reference 'navigationDestinations'`）。
- [x] 后绿：`AdminSystemRoutingTest` 8 项通过（`:shared:wasmJsBrowserTest`，2026-12-09）。
- [x] `:webApp:wasmJsBrowserDistribution`、`:shared:compileAndroidMain` 通过。

## 5. 审查

- [x] 5a 范围复核（本人）：改动只涉及导航列表与图标，路由、接口、存储与其他页面无变化；`AppNavigationTest` 对 `appDestinations` 的断言仍成立（基础列表不变，管理员条目由函数追加）。
- [x] 5b（减缓化）：条目复用既有 `AppDestination` 数据形状与 `NavigationDestinationItem` 呈现，没有新增第二套导航渲染；文案复用既有字符串，未新增资源。图标新增一个 `NavigationGlyphKind` 分支，未引入新图标库。
- [x] 已知取舍：侧边导航在折叠态只显示图标，管理员条目在工作区管理（齿轮）之下、用扳手区分；语义仍由 `navigation-system-admin` 测试标记与折叠/展开时的文字标签提供。

## 6. 测试与 QA

- [x] 真实浏览器冒烟（Chromium headless，生产 wasm 构建 + 同源反代 `http://127.0.0.1:8080`）：
  - 管理员 1440×900：左侧 rail 比成员多一项（扳手），点击后地址变为 `/w/<workspaceId>/admin`，面板打开且该项为选中态（`nav-01-admin-wide.png`、`nav-02-admin-opened.png`、`nav-05-admin-expanded.png`）。
  - 成员 1440×900：rail 只有原有四项，无运维入口（`nav-03-member-wide.png`）。
  - 管理员 390×844：抽屉列出「System configuration」，与其它条目同样式（`nav-04-admin-compact-drawer.png`）。
  - 脚本 `/tmp/ft-smoke/nav-smoke.mjs`、`nav-click.mjs`，截图在 `/tmp/ft-smoke/`（仓库外，不入库）。
- [x] 跨端影响：导航为共享组件，判定函数按 `hasBrowserLocation` 区分端行为；Android/iOS 仅做相称编译（`:shared:compileAndroidMain`），未跑设备交互。

## 7. 发布

- [x] 文档：`docs/shared/feature-map.md`、`compose/README.md`。
- [x] `openspec archive admin-panel-nav-entry --yes` → `openspec/changes/archive/2026-12-09-admin-panel-nav-entry`；主规格 `shared/system-configuration` 同步：新增 1 条要求、修改 1 条要求（去掉「不出现在主导航」）。
- [x] 归档后 `openspec validate --all --strict` 通过：`Totals: 42 passed, 0 failed (42 items)`。
- [x] 未新增文案与视觉体系，沿用既有导航条目样式。
