## MODIFIED Requirements

### Requirement: 非管理员打开运维面板回到主页面

非系统管理员访问运维面板地址时，客户端 MUST 回到主页面并替换地址栏，MUST NOT 渲染运维面板内容、404 页面或错误提示，也不解释原因或插入中间页。主页面地址在有选定工作区时为 `/w/<workspaceId>/`，未确定工作区时为 `/`。系统管理员访问同一地址 MUST 正常打开运维面板，不跳转。未登录时先按既有登录流程处理，登录后按本要求判定。后端运维接口 MUST 继续只对系统管理员开放。系统管理员身份与用户 ID 判定沿用 `authentication/user-workspace-access`，本要求不另行定义。

#### Scenario: 非系统管理员打开 `/admin`

- **WHEN** 已登录但不是系统管理员的用户访问 `/admin`
- **THEN** 客户端 MUST 显示主页面，标题与内容都为主页面
- **AND** 地址栏 MUST 替换为该用户主页面地址，浏览器后退 MUST NOT 回到 `/admin`

#### Scenario: 系统管理员打开 `/admin`

- **WHEN** 系统管理员访问 `/admin`，即使当前未选定工作区
- **THEN** 客户端 MUST 显示运维面板，不跳转

#### Scenario: 尚未确定工作区时打开 `/admin`

- **WHEN** 已登录的非系统管理员当前会话尚未选定工作区
- **THEN** 客户端 MUST 停留在工作区选择页，不伪造主页面
- **AND** 选定工作区后 MUST 按本要求回到主页面
