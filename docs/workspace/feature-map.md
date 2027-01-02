# 工作区模块

工作区、成员和邀请操作发出后，响应中断或内容矛盾时，终端提示结果未知，保留本地选择。运行 `ft workspace list` 刷新会话，再按需查看成员。邀请令牌只在创建成功时返回一次。本机会话文件损坏时停止操作并保留原文件。

`ft-cli workspace` 支持列出、查看、创建、切换、改名和删除工作区，也能管理成员和邀请。读取成员期间退出或切换工作区，原请求不会返回成员列表。创建或切换工作区、接受邀请都会返回当前会话。创建、改名和删除都按名称字段读取，提交数组不会改变工作区。有效邀请可以在登录前预览，接受时保留已有成员的权限。最后一位管理员不能降权。Rust 在管理写入事务内验证原会话、活动工作区和管理员权限，删除时要求名称完全匹配。命令见[账本 CLI](../../compose/README.md#账本-cli)。


创建、选择工作区或接受邀请后，客户端按当前会话进入收支页。链接指向无权访问的工作区时，Web 重新读取会话，返回可访问的当前工作区。请求发送失败时显示“网络异常”。工作区访问失效后清除已显示的流水并重新读取可访问工作区，令牌失效后返回登录页。

[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

本模块包含 **3 项页面级功能**：F-02 工作区选择与创建、F-06 邀请预览与接受、F-10 管理。F-10 中的分类任务归入 [现金账本 F-07](../cash-ledger/feature-map.md#f-07-收支分类管理)。

## F-02 工作区选择与创建

首次创建时，预填或修改名称后仍显示工作区名称标签。手机打开账号面板时先收起导航抽屉。

Compose 和 CLI 按同一份 [Rust 合同](../../rust/crates/ft-contracts/identity.json)创建和切换工作区。创建后，返回的新工作区与会话中的活动工作区一致时，客户端才进入新账本。

**入口：** 认证后的工作区入口，不是独立路由。

**业务路径：**

- 有可访问工作区：浏览列表 → 选择工作区 → 进入账本；也可创建另一个工作区。
- 没有工作区：显示按登录名和界面语言预填的首次创建表单 → 直接确认或修改名称 → 创建成功 → 进入新工作区账本。
- 切换工作区：选择目标工作区，切换期间在目标行显示进度，完成后更新当前工作区并保留子页面路径。

**失败与恢复：** 名称无效时在表单内修正；读取、切换或创建失败时保留可用内容并提供重试。

### 实现与验证证据

工作区选择、创建和恢复已实现。首次创建与已有工作区选择共用登录式容器、账户头部和居中卡片，保留列表选择、名称校验、请求错误及重试。

- [`App.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/App.kt)
- [`AccessScreens.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/AccessScreens.kt)
- [`app-shell-entry-presentation`](../../openspec/changes/archive/2026-10-12-app-shell-entry-presentation)

## F-06 邀请预览与接受

邀请信息和接受操作在同一居中栏内显示。

**入口：** 邀请链接 `?invite=<token>`；Native 也可从 `finance-tracker://invite/<token>` 进入。

**主路径：** 打开链接 → 查看工作区、权限和当前登录邮箱 → 接受邀请 → 加入并进入工作区。未登录时先登录或注册。更换登录账号后也会回到同一邀请。

**分支与恢复：** 取消后返回原页面或默认账本；预览请求失败可重试。无效、过期或已不能接受的邀请提示向邀请人索取新链接。

### 实现与验证证据

邀请预览和接受共用 [Rust 合同](../../rust/crates/ft-contracts/identity.json)。预览只发送邀请令牌，接受时使用当前登录身份。返回的会话包含活动工作区后才进入账本。支持取消及内部 URI 路由。未登录邀请沿用认证入口卡片，已登录邀请保留 Scaffold 标题与接受流程。Web／Native 既有 QA 见 [入口呈现任务](../../openspec/changes/archive/2026-10-12-app-shell-entry-presentation/tasks.md)。HTTPS Universal Links 仍需部署域名与签名配置。

- [`WorkspaceScreens.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/WorkspaceScreens.kt)
- [`AppRouting.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/core/AppRouting.kt)

## F-10 管理

创建邀请后，可在链接旁复制完整地址。删除工作区与改名分区显示。

改名成功后，管理页显示新名称和一次“已保存。”提示。刷新页面不会重复提示。改名、删除、调整角色、移除成员和创建邀请携带打开管理页时的工作区 ID。角色变更和移除结果须与选中的成员一致。创建邀请后，返回的角色与选择一致且链接信息完整时才能复制。切换工作区后，旧请求不能修改新的当前工作区。删除确认名称必须完全一致，包括前后空格。

**入口：** `/w/<workspaceId>/workspace-management`。

**页面分组：** 工作区资料 → 基本信息／危险操作；访问权限 → 成员与权限／邀请成员；收支账本 → 个人设置／收支分类。各分组在同一页面定位，不为投资增加占位分组。

**业务路径与权限：**

| 任务 | 操作与结果 |
|---|---|
| 工作区资料 | 管理员修改工作区名称，或复制固定 ID。保存成功与复制结果使用 Snackbar |
| 成员管理 | 成员显示完整邮箱和角色。窄屏将权限和移除操作排在邮箱下方，宽屏并排。管理员调整权限时可核对目标邮箱，移除成员和设为管理员前须确认对象及影响 |
| 邀请成员 | 管理员选择角色，一次生成一个链接，生成结果显示链接实际授予的权限，复制结果使用 Snackbar |
| 删除工作区 | 标题与输入框的浮动标签显示当前已保存的完整名称。管理员输入完全匹配的名称才能确认。删除成功后进入另一个可访问工作区，没有则进入工作区创建 |
| 个人设置 | [导入自动配对](../import/feature-map.md)默认开启。每位成员可为当前工作区单独设置，切换后自动保存 |
| 收支分类 | 从收支账本分组进入 F-07；`editor` 可维护，`viewer` 只读 |

`editor` 和 `viewer` 不能修改工作区资料、成员或邀请，也不能删除工作区。管理详情加载失败时在页面重试。删除结果待核实时，可从危险操作区域重新核对当前工作区。

### 实现与验证证据

手机从工具栏打开底部目录，平板和桌面在右侧显示目录。选择分组或具体设置后，正文滚到对应标题。取消选择会保留当前位置。非管理员可查看工作区名称、自己的角色和权限说明。

既有 Web E2E 与 Android 管理流程 QA 通过；iOS 已验证改名、成员角色和邀请，iPhone、iPad 11 regular、iPad 13 wide 复核过邮箱布局。新管理导航在 Android 390／768／1440 dp 已验证目录、分类模态保存和分类深链接定位；iOS 新布局仅完成共享编译，实际新布局及删除流程仍需设备验收。

- [`WorkspaceScreens.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/WorkspaceScreens.kt)
- [`ManagementLayout.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/ManagementLayout.kt)
- [`ManagementNavigation.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/ManagementNavigation.kt)
- [`tasks.md`](../../openspec/changes/archive/2026-10-21-unify-management-settings/tasks.md)

## 相关规格

- [工作区入口](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/AccessScreens.kt)
- [管理页面](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/WorkspaceScreens.kt)
- [工作区路由](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/core/AppRouting.kt)
- [工作区入口规格](../../openspec/specs/workspace/workspace-entry/spec.md)
- [工作区路由规格](../../openspec/specs/workspace/workspace-context-routing/spec.md)
- [工作区管理规格](../../openspec/specs/workspace/workspace-management/spec.md)
