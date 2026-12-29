## MODIFIED Requirements

### Requirement: 用户使用邮箱和密码建立受保护会话

系统 MUST 支持使用规范化邮箱地址和密码注册、登录与登出。密码 MUST 以强单向哈希保存；登录和注册响应 MUST 返回一次性随机会话令牌，后续浏览器请求 MUST 使用 `Authorization: Bearer <token>` 携带该令牌，服务端仅保存会话摘要。浏览器 MUST 将令牌持久化到 `localStorage`，显式退出时清除本地令牌并撤销服务端会话。认证不得依赖 Cookie。注册成功后直接建立会话。允许重复注册返回 409 和 `auth_email_unavailable`，登录失败不得区分未知邮箱和错误密码，任何错误不得泄露密码。

#### Scenario: 注册并登录

- **WHEN** 使用者提交此前未注册的有效邮箱和符合密码规则的密码
- **THEN** 系统 MUST 创建用户和受保护会话，并返回该用户可访问的工作区信息

#### Scenario: 位置数组无法替代注册、登录和创建工作区的对象

- **WHEN** 请求按字段顺序以数组传入邮箱和密码，或以单元素数组传入工作区名称
- **THEN** 服务端 MUST 返回 400。注册和登录返回 `invalid_credentials`，创建工作区返回 `payload_invalid`
- **AND** 不得创建用户、会话或工作区，也不得改变原会话的当前工作区

#### Scenario: 请求重复携带认证头

- **WHEN** 需要认证的请求携带多个 `Authorization` 请求头，即使令牌相同
- **THEN** 服务端 MUST 返回 401，不选择其中一个会话执行请求，不回显令牌

#### Scenario: 读取会话时退出登录

- **WHEN** 服务端已收到会话查询，读取工作区列表期间原会话已撤销或过期
- **THEN** 服务端 MUST 返回 401，不能返回用户和工作区信息
- **AND** 客户端 MUST 通过会话读取可访问工作区，通过成员接口读取当前工作区和成员。服务端 MUST NOT 另行提供 `GET /api/v1/auth/workspace` 或 `GET /api/v1/auth/workspaces`

#### Scenario: 跨来源浏览器继续使用会话

- **WHEN** 前端和 API 位于不同的 HTTPS origin，浏览器刷新页面或重新打开页面后请求会话和工作区接口
- **THEN** 前端 MUST 从 `localStorage` 读取会话令牌并通过 `Authorization` 请求头发送，系统不得要求跨来源 Cookie

#### Scenario: 无效登录

- **WHEN** 登录时使用格式有效但未注册的邮箱，或使用已注册邮箱和错误密码
- **THEN** 两种登录请求 MUST 均返回 401 和 `invalid_credentials`，不得创建会话

#### Scenario: 重复注册

- **WHEN** 再次注册已使用的规范化邮箱，且密码符合注册规则
- **THEN** 注册接口 MUST 返回 409 和 `auth_email_unavailable`，不建立新会话

### Requirement: 既有 default 工作区安全归属

注册 MUST NOT 根据邮箱授予任何既有工作区成员资格。新用户通过创建工作区或接受有效邀请取得相应权限。

#### Scenario: 注册时已有默认工作区

- **WHEN** 任意邮箱完成首次注册且已有 `default` 工作区
- **THEN** 响应中不包含该工作区，不能仅凭注册读取或管理其账本
