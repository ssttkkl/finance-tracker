# user-workspace-access Specification

## Purpose

为个人和团队账本提供邮箱密码身份、受保护会话及工作区成员角色，使所有工作区内财务数据只能由获授权用户访问与操作。
## Requirements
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

### Requirement: 工作区成员角色限制数据访问

工作区 MUST 可有多个 `admin`、`editor` 和 `viewer` 成员。`admin` 可以管理成员与邀请，`editor` 可以读取和修改该工作区账本，`viewer` 只能读取。所有 Web 账本请求 MUST 从当前会话选定的成员工作区解析数据，不得信任客户端传入的工作区标识。

#### Scenario: 成员访问自己的工作区

- **WHEN** 已登录 `editor` 选择其成员工作区并请求新增现金流水
- **THEN** 系统 MUST 只在该工作区写入，并沿用既有账本审计和投影规则

#### Scenario: 非成员访问工作区

- **WHEN** 已登录用户选择或请求不是其成员的工作区
- **THEN** 系统 MUST 拒绝请求且不得泄露该工作区账本数据

#### Scenario: viewer 尝试写入

- **WHEN** `viewer` 调用账本写入、导入或关系修改端点
- **THEN** 系统 MUST 返回权限不足错误，且不得改变账本、关系或投影

### Requirement: admin 使用一次性限时邀请链接添加成员

工作区 `admin` MUST 能创建指定为 `editor` 或 `viewer` 的随机邀请链接。邀请 MUST 在接受后失效，并且到期后不能接受；接受者必须先登录。重复接受、过期邀请或非 admin 创建邀请不得授予成员资格。

#### Scenario: 接受有效邀请

- **WHEN** 尚未加入该工作区的已登录用户接受由该工作区 admin 创建、未过期且未使用的 `editor` 邀请
- **THEN** 系统 MUST 将该用户以 `editor` 身份加入该工作区，并使邀请失效

### Requirement: 既有 default 工作区安全归属

注册 MUST NOT 根据邮箱授予任何既有工作区成员资格。新用户通过创建工作区或接受有效邀请取得相应权限。

#### Scenario: 注册时已有默认工作区

- **WHEN** 任意邮箱完成首次注册且已有 `default` 工作区
- **THEN** 响应中不包含该工作区，不能仅凭注册读取或管理其账本

### Requirement: 用户与工作区接口具有可重复的性能门禁

系统 MUST 对注册、登录、会话读取、创建/切换工作区、邀请创建/预览/接受以及成员读取/角色更新/移除运行固定负载的 HTTP 性能门禁。认证操作 MUST 单独计入 Argon2 成本；同一矩阵 MUST 在 SQLite 和显式配置的 PostgreSQL `_test` 数据库上运行。

#### Scenario: 持续集成运行 SQLite 性能门禁

- **WHEN** 在未配置 `FT_TEST_POSTGRES_URL` 的环境运行性能测试
- **THEN** 系统 MUST 运行 SQLite 固定样本并报告每项操作的 p95，PostgreSQL 项 MUST 明确标记为跳过而非回退到其他数据库

#### Scenario: 配置 PostgreSQL 测试库后运行性能门禁

- **WHEN** `FT_TEST_POSTGRES_URL` 指向名称以 `_test` 结尾的专用数据库
- **THEN** 系统 MUST 在该数据库运行与 SQLite 相同的性能矩阵，并应用相同的接口预算合同

### Requirement: 注册登录凭据只接受字符串

注册和登录的 JSON 请求中，`email` 与 `password` 一旦提供 MUST 是字符串。系统 MUST 拒绝数字、布尔、数组、对象和显式 `null`，不得用字符串转换使其成为有效凭据。缺省字段继续按现有空字符串语义处理，字符串邮箱规范化、密码规则、未知账户保护和令牌合同保持不变。

#### Scenario: 非字符串凭据
- **WHEN** 注册或登录的 `email` 或 `password` 明确为非字符串 JSON 值
- **THEN** 系统 MUST 返回 `400` 与既有安全错误形状，错误码为 `invalid_credentials`，且不得创建用户或认证会话

#### Scenario: 正常字符串及缺省
- **WHEN** 请求使用字符串凭据或省略某个凭据字段
- **THEN** 系统 MUST 继续按相应入口的必填和格式规则验证。登录失败不区分未知邮箱与错误密码，重复注册按邮箱不可用处理

### Requirement: 接受邀请前可确认登录身份

Web、Android、iOS MUST 在接受邀请前展示将加入的工作区、获授权限以及当前登录邮箱。用户可换账号并继续同一邀请。已使用或过期的邀请 MUST 告知用户向邀请人索取新链接。

#### Scenario: 从已有登录切换到另一账号

- **WHEN** 用户在已有会话下打开有效邀请并选择更换登录账号
- **THEN** 回到登录，保留原邀请；另一个账号登录后重新展示原邀请，须显式接受才加入。

### Requirement: 凭据规范化与会话期限

服务端 MUST 将邮箱去除首尾空白并转小写，结果须含 `@`，最多 320 个 Unicode 标量值。注册密码按原文计 12 至 256 个 Unicode 标量值。登录按原文核验，不重新套用注册长度限制。会话从创建时计时，默认 30 天，`FT_SESSION_TTL_SECONDS` 允许 60 至 31,536,000 秒。

#### Scenario: 会话达到期限

- **WHEN** 会话达到到期时间，即使用户此前刚读取过账本
- **THEN** 服务端 MUST 拒绝继续使用该令牌

### Requirement: 邀请的预览和已有成员接受规则

邀请有效期默认 7 天，服务端 MUST 将指定秒数限制在 60 秒至 30 天之间。明文令牌只在创建时返回，服务端保存摘要。未登录也能预览工作区名称、角色和有效标志。预览不存在、已使用、已过期的邀请分别返回 404、409、410。

#### Scenario: 成员接受不同角色的邀请

- **WHEN** 已有成员登录后接受仍有效的邀请
- **THEN** 系统 MUST 保留其原角色，在同一事务内消耗邀请并将当前会话切换到该工作区

### Requirement: 系统管理员身份独立于工作区角色

系统 MUST 支持由部署方以环境变量声明的系统管理员用户 ID 列表 `FT_ADMIN_USER_IDS`。系统管理员身份 MUST 与工作区 `admin`／`editor`／`viewer` 角色正交：工作区管理员不因此获得运维权限，系统管理员也不因此获得任何工作区的账本写权限。会话 MUST 只向本人暴露该身份标志，供客户端决定是否显示运维入口。未声明名单时 MUST 视为没有任何系统管理员。

#### Scenario: 系统管理员访问运维接口

- **WHEN** 不可变用户 ID 在名单内的已登录用户请求运维接口
- **THEN** MUST 允许读写系统配置，且不要求该用户属于任何工作区

#### Scenario: 工作区管理员访问运维接口

- **WHEN** 用户只是某工作区的 `admin`，用户 ID 不在名单内
- **THEN** 运维接口 MUST 拒绝该请求并返回既有权限错误，不改动系统配置

#### Scenario: 会话暴露管理员身份

- **WHEN** 名单内的用户登录并读取会话
- **THEN** 会话 MUST 标记该用户为系统管理员；名单外用户的会话 MUST 标记为非管理员

#### Scenario: 未声明名单

- **WHEN** 部署环境未配置管理员名单
- **THEN** 任何账号 MUST 都不具备系统管理员身份，运维入口与接口均不可用

#### Scenario: 注册与授权分离

- **WHEN** 未列入名单的用户注册或登录，即使邮箱在历史部署的管理员邮箱列表内
- **THEN** 该用户 MUST 无权读取或修改系统配置。服务端只从已认证会话读取用户 ID，不能信任请求中的身份标志。

### Requirement: 键盘下的身份表单

登录注册 MUST 支持键盘上方滚动纠错。

#### Scenario: 提交存在本地错误的表单

- **WHEN** 提交存在本地错误的表单
- **THEN** MUST 定位首个错误并保留密码要求
