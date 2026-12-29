## Why

系统配置面板现在只能靠手输 `/admin` 进入，README 之外没有任何发现路径。系统管理员本来就常驻这个页面，把它放进侧边导航比记地址更符合预期；普通成员不该看到这个入口。

## What Changes

- 系统管理员的侧边导航新增「系统管理」入口，点击打开 `/admin`；非管理员的导航不出现该项。
- 入口沿用既有决策：只在提供浏览器地址的 Web 端出现，Android 与 iOS 不新增入口。
- 非管理员打开 `/admin` 仍然回到主页面（沿用上一 change 的要求），接口仍只对系统管理员开放。

## Capabilities

### Modified Capabilities

- `shared/system-configuration`：把「运维面板不出现在主导航中」改为「运维面板只对系统管理员出现在侧边导航中」。

## Impact

- 前端共享层：`app/AppNavigation.kt`（导航条目与可见性）、`app/AppShell.kt`（导航图标与两处调用点）。
- 仅 Web 端可见；Web、Android、iOS 共用同一份判定。
