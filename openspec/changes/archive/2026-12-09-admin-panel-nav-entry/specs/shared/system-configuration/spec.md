## MODIFIED Requirements

### Requirement: 非管理员打开运维面板回到主页面

非系统管理员访问运维面板地址时，客户端 MUST 回到主页面并替换地址栏，MUST NOT 渲染运维面板内容、404 页面或错误提示，也不解释原因或插入中间页。主页面地址在有选定工作区时为 `/w/<workspaceId>/`，未确定工作区时为 `/`。系统管理员访问同一地址 MUST 正常打开运维面板，不跳转。未登录时先按既有登录流程处理，登录后按本要求判定。后端运维接口 MUST 继续只对系统管理员开放。系统管理员身份与白名单判定沿用 `authentication/user-workspace-access`，本要求不另行定义。

#### Scenario: 非系统管理员打开 `/admin`

- **WHEN** 已登录但不是系统管理员的用户访问 `/admin`
- **THEN** 客户端 MUST 显示主页面，标题与内容都为主页面
- **AND** 地址栏 MUST 替换为该用户主页面地址，浏览器后退 MUST NOT 回到 `/admin`

#### Scenario: 系统管理员打开 `/admin`

- **WHEN** 系统管理员访问 `/admin`
- **THEN** 客户端 MUST 显示运维面板，不跳转

#### Scenario: 尚未确定工作区时打开 `/admin`

- **WHEN** 已登录用户当前会话尚未选定工作区
- **THEN** 客户端 MUST 停留在工作区选择页，不伪造主页面
- **AND** 选定工作区后 MUST 按本要求回到主页面

## ADDED Requirements

### Requirement: 运维面板入口只对系统管理员显示

在提供浏览器地址的 Web 端，系统管理员的侧边导航 MUST 包含运维面板入口，非管理员的导航 MUST NOT 出现该入口。入口 MUST 与其他导航条目使用同一套呈现（图标、文字标签、选中态与紧凑屏抽屉），点击 MUST 打开运维面板并保持地址为 `/admin`。不提供浏览器地址的端 MUST NOT 新增该入口。

#### Scenario: 系统管理员看导航

- **WHEN** 系统管理员在 Web 端登录并展开侧边导航
- **THEN** 导航 MUST 出现运维面板入口，选中时与当前页面一致
- **AND** 点击后 MUST 打开运维面板，导航中该项为选中态

#### Scenario: 普通成员看导航

- **WHEN** 已登录但不是系统管理员的用户展开侧边导航
- **THEN** 导航 MUST NOT 出现运维面板入口
- **AND** 导航其余条目 MUST 与改动前一致

#### Scenario: 原生端

- **WHEN** 系统管理员使用 Android 或 iOS 应用
- **THEN** 导航 MUST NOT 新增运维面板入口
