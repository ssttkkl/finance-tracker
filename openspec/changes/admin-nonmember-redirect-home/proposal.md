## Why

非系统管理员手输或收藏了 `/admin` 时，现在会停在一个内容为「Page not found」的页面上：既没有说明为什么打不开，也把用户留在了一个不存在的目的地。主页面是用户此时唯一能做的事，直接回去比展示 404 更符合预期。

## What Changes

- 非系统管理员访问 `/admin` 时回到主页面，并替换地址栏；不再渲染 404 页面。
- 系统管理员访问 `/admin` 的行为不变；运维面板仍然不出现在主导航。
- 不新增提示文案、不新增跳转中间页，也不改变后端接口权限（非管理员调用 `/api/v1/admin/**` 仍是 403）。

## Capabilities

### Added Capabilities

- `shared/system-configuration` 新增「非管理员打开运维面板回到主页面」要求。

## Impact

- 前端路由与外壳：`compose/shared` 的 `core/AppRouting.kt`、`app/App.kt`、`app/AppShell.kt`。
- Web、Android、iOS 共用同一套路由判定，三端行为一致；Android/iOS 无 URL 概念，只表现为回主页面。
