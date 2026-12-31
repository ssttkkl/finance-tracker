# shared/ledger-cli Specification

## Purpose

`ft` 是在线账本客户端。用户通过终端管理工作区与收支，也可按服务端批次继续核对现金账单。服务地址、登录身份和工作区共同限定访问范围。
## Requirements
### Requirement: 人与自动化程序使用同一套命令

账本命令 MUST 调用 `shared/client-operations` 定义的共享操作。Rust CLI MUST 提供 `ft`、分层帮助和版本查询。每个业务动作 MUST 支持无交互调用、稳定 ID、明确退出状态和机器可读输出。财务金额 MUST 保留十进制精度和币种。

#### Scenario: 自动化脚本查询和处理缺项

- **WHEN** 脚本指定 JSON 模式查询账本或在无终端环境中遗漏必需的选择
- **THEN** 标准输出 MUST 只包含结构化结果或错误，成功返回零，缺项返回非零并标明待补参数；进程不得等待交互输入

### Requirement: 按命令恢复原范围并判断连接

CLI MUST 按本次请求判断可达性，显式指定的服务地址优先于 `FT_SERVER_URL`，其次使用状态文件，最后使用 `http://127.0.0.1:8080`。正式写入必须在线鉴权。

#### Scenario: 断网后新进程查看收支

- **WHEN** 新进程读取工作区账本时无法连接服务端
- **THEN** CLI MUST 报告请求失败，不得从旧的离线账本生成成功结果

### Requirement: 身份、工作区与记账所需账户

CLI MUST 支持注册、登录、查询会话、退出，列出、查看、创建、选择、改名和删除工作区，管理成员与角色、创建邀请、预览及接受邀请。财务账户 MUST 可按 ID 选择、查看支持币种和余额，并在记账或导入准备时创建或按需补币种。权限、删除影响与确认条件沿用对应业务合同。

#### Scenario: 两个进程选择不同工作区

- **WHEN** 一条命令显式选择新工作区，另一条命令仍以原工作区为预期范围
- **THEN** 后一条命令 MUST 只在原范围执行或报告冲突；不得隐式切换工作区或尝试其他账户

#### Scenario: 只读成员与邀请

- **WHEN** 尚未加入该工作区的用户预览有效的只读邀请，登录后接受邀请
- **THEN** CLI MUST 显示实际工作区与授予角色，可浏览账本，服务端拒绝越权修改

### Requirement: 收支查询、记账与维护对齐客户端

CLI MUST 覆盖现行收支列表、详情与记账、收支分类管理任务。对相同事实、版本、筛选和时区，CLI MUST 返回与图形客户端一致的稳定 ID、顺序、准确计数、分币种月度汇总、来源证据和待处理原因。

#### Scenario: 退款与转账参与同一查询

- **WHEN** 在同一工作区按日期、币种、金额、分类、账户、类型、确认状态、草稿状态、流水组成或关键词筛选并分页
- **THEN** CLI MUST 支持同条件的序号定位和汇总，遵守零元过滤、退款抵扣与内部转账口径，并拒绝跨版本或跨筛选复用游标

#### Scenario: 编辑收支并处理关联

- **WHEN** 有权限的使用者创建普通收支或跨币转账，编辑手工或导入记录，分摊草稿、转正式、核对来源差异或处理关联与身份候选
- **THEN** CLI MUST 提供与客户端相同的字段资格、候选搜索和取舍、影响核对及提交结果；完整转账一次保存两端，草稿普通保存仍为草稿

#### Scenario: 批量维护与分类目录

- **WHEN** 使用者对选中的收支批量分类、删除，或创建、移动、改名、排序、删除收支分类
- **THEN** CLI MUST 核对相应影响、权限和修订，按原业务事务提交，并报告实际结果

### Requirement: 写入中断后恢复同一次操作

CLI MUST 在发送可恢复写入前固定原身份、工作区、操作身份和正文。独立发起的两笔相同收支仍是两笔业务。cash add、cash transfer 和 cash commit 结果未知时 MUST 在原进程按操作 ID 查询原收据，查不到确定结果时返回非零退出码及原操作 ID，MUST NOT 自动重发或提供跨进程恢复命令。其他可恢复操作仍按各自合同接续。

#### Scenario: 普通账户创建或补币种后没有收到有效结果

- **WHEN** account create 创建普通账户或 account add-currency 提交后连接中断，或响应无法证明结果
- **THEN** CLI MUST 在原进程用同一身份、工作区和操作键查一次收据，禁止重发。收据与命令类型、账户及提交内容一致时返回正常结果，仍无法确定时以非零状态退出并返回 result_unknown 和原 operation_id
- **AND** 请求发送前失败或服务端明确拒绝时保留原错误，不查询收据

#### Scenario: 保存收支后客户端未收到响应

- **WHEN** cash add 已发送但未收到明确结果
- **THEN** 在原进程用相同身份、工作区与操作 ID 查询收据，有结果时显示实际结果，结果未知时报告原操作 ID，不能重复入账

#### Scenario: 收支命令的响应无法证明写入结果

- **WHEN** 响应中的错误或提交状态与收据矛盾，或报告超时、结果未知、收据不完整
- **THEN** CLI MUST 只查询一次原操作的收据。原收据必须与写入种类及对应计划一致，仍不明确时非零退出并返回 result_unknown 和原 operation_id
- **AND** 成功的收支命令只输出对应的业务结果，不合成旧账户汇总或账户修改字段

#### Scenario: 同一批次确认返回相同结果

- **WHEN** 按批次确认已成功，用户用同一操作键再次确认，或终端在响应丢失后查回原收据
- **THEN** 服务端和终端 MUST 返回与首次确认完全相同的 `receipt_id`、`batch_id`、`inserted`、`updated`、`drafts` 和 `ledger_seq`，不嵌套内部摘要或追加重放标记
- **AND** 暂存已过期也可查回原收据。重复请求不得再次改变账本版本、流水、关联或映射

#### Scenario: 确认导入没有收到有效收据

- **WHEN** import run 或 import confirm 发出确认后连接中断、提交状态未知或没有收到完整收据
- **THEN** CLI MUST 按原操作键查询该批次的收据，不得自动重发确认。查到后返回正常结果，仍不确定时 MUST 非零退出，输出 result_unknown、batch_id 和 operation_id
- **AND** 未显式传键时，相同批次在不同进程的默认确认键 MUST 一致

#### Scenario: 现金导入确认被中断

- **WHEN** 确认现金导入后进程被终止，用户再次接续该操作
- **THEN** CLI MUST 查询原收据或按安全重放合同接续同一请求，无法确证时保留未决状态，不生成新键重复入账

### Requirement: 现金账单整批核对由服务端持有并可跨进程接续

CLI MUST 通过服务端批次完成整批现金导入核对。批次、解析结果、选择集与计划 MUST 由服务端持有，CLI MAY 在本地保存批次标识与只读缓存以支持跨进程接续，但不得在本地计算计划或写集。

CLI MUST 只按页读取核对列表与详情，并 MUST 在服务端返回 `plan_changed` 时重新读取而不是本地重算。

#### Scenario: 跨进程继续核对

- **WHEN** 用户中断核对后在新进程继续
- **THEN** CLI MUST 以批次标识恢复服务端状态，续读仍需在线
- **AND** 结果 MUST 与单进程内连续核对一致

#### Scenario: 离线执行核对

- **WHEN** 用户在离线状态下执行导入核对
- **THEN** CLI MUST 明确拒绝并说明需要连接，不得使用本地推算结果

### Requirement: 核对计算与反馈的职责分离

核对计算 MUST 由服务端执行，CLI MUST 只负责提交选择集与呈现结果（含进度、错误与收据）。CLI 的墙钟与内存验收 MUST 按在线客户端口径重标定，不得沿用端侧计算的旧预算。

Rust CLI MUST 使用当前命令参数与业务 JSON，不提供旧参数别名或旧账本缓存的兼容读取。

#### Scenario: 服务端计算超时或拒绝

- **WHEN** 服务端因容量或版本冲突拒绝核对
- **THEN** CLI MUST 输出可识别的错误码与下一步动作，不重试为本地计算

### Requirement: 服务地址与凭据隔离

服务地址 MUST 使用 HTTPS。仅 `localhost` 或回环 IP 可用 HTTP。地址不得包含非空用户名、密码、查询或片段。注册、登录和邀请预览可指定新服务地址。

#### Scenario: 切换服务后读取账本

- **WHEN** 已有登录令牌，用户运行收支查询，指定了另一个格式合法的 HTTPS 服务地址
- **THEN** CLI MUST 返回 `authentication_required`，不向新服务发送原令牌

### Requirement: 收支和分类维护结果与本次请求一致

终端 MUST 检查分类目录维护、收支分类和删除结果的对象、版本和计数。收支删除还 MUST 收到明确的删除成功标记。重复设置相同分类且没有实际变更时允许账本版本不变。

#### Scenario: 响应内容与选择不符

- **WHEN** 分类或删除的影响、结果与本次选择不符，或成功响应同时表示操作失败或结果未知
- **THEN** 查询 MUST 返回 protocol_error，写入 MUST 返回 result_unknown 和 commit_state=unknown，不显示已完成，也不自动重发

### Requirement: 导入失败的机器可读结果

使用 `--json` 时，导入失败 MUST 非零退出，标准输出只包含一个 JSON 对象。普通拒绝提供 `error.code`，缺少参数时指出所需输入。错误不得包含文件路径、密码、原文或服务端原始异常。确认结果未知时仍按原操作查询，不得因错误输出而再次提交。

#### Scenario: 映射或账户币种不足

- **WHEN** 脚本请求生成预览，来源账户未选齐或已选目标账户缺少币种
- **THEN** 没有选择账户时 MUST 返回草稿预览。已选目标账户缺少必需币种时 CLI MUST 返回对应错误码，顶层保留服务端给出的准备或预览 ID 及缺少的币种，方便继续同一批次

#### Scenario: 无法确认预览有效

- **WHEN** 服务端返回错误、预览批次标识无效、预览或改选结果与 `--account-id` 或任一 `--map` 指定的账户不一致，或一步导入得到的映射与本次准备 ID、预览账户不一致
- **THEN** CLI MUST 停止，不能据此发起确认。容量或版本冲突时提示下一步操作

### Requirement: 编辑收支和处理关联

CLI MUST 恢复 cash edit --input FILE、cash plan PLAN、cash candidates TRANSACTION_ID 和 cash commit PLAN --review N，均接受 --workspace，并返回 Kotlin 命令的业务 JSON。编辑和查询不得提交财务变动。提交 MUST 绑定预览 ID 和版本，结果不明时仅在当前进程查询原收据，不自动重发。

#### Scenario: 从修改预览查看关联建议

- **WHEN** 用户调用 ft cash plan PLAN --item ID --json，ID 取自预览中的 preview_item_id
- **THEN** 终端 MUST 返回该项目的成员、字段变化、问题、关联影响与可选建议。建议标识和备选标识可用于下一次预览。项目不属于计划、工作区不匹配或计划失效时查询失败。查询不提交决定或改变账本，不带 --item 时仍返回计划摘要

#### Scenario: 查看关联候选

- **WHEN** 用户按关键词、时区、类型、账户、起止日期、金额或游标查找可关联流水
- **THEN** Rust 返回候选流水、可选支付项和续页游标，CLI 保留原标识和版本精度

#### Scenario: 提交修改

- **WHEN** 用户查看修改预览后提交
- **THEN** 内容或版本变化时拒绝旧计划。成功返回 operation_id 和 receipt。无效文件和缺少版本的修改不得写入账本

### Requirement: 现金账户详情与转账

ft account list 和 ft account show ACCOUNT_ID MUST 沿用原命令及业务 JSON，接受 --workspace。list 返回 accounts，show 返回 account 和按币种排序的 balances。账户 ID 与修订为十进制字符串。ft cash transfer MUST 保留 --from-account、--to-account、--amount、--from-currency、--to-currency、--date、--time、--to-amount、--note 和 --workspace，返回 operation_id 和 receipt。结果不明时沿用单笔记账的进程内收据查询。

#### Scenario: 查询已入账的支付项

- **WHEN** 同一账户有已入账的分摊项、尚待分摊的草稿和已删除的流水
- **THEN** 仅按当前工作区内正式有效的支付项分账户、分币种精确汇总。没有支付项时使用原单笔流水。手工记账和手工转账计入对应账户。无发生额时不虚构余额

#### Scenario: 同一笔支付有多份记录

- **WHEN** 多个支付项经活动且已确认的 [同笔支付关系](../../cash-ledger/transaction-relations/spec.md) 表明同一账户、币种、方向和金额的同一次资金变动
- **THEN** 账户余额 MUST 只计一次直接或间接关联的同一支付项。消费和实际退款分别按方向计算。未关联的其他分项仍各自计算，不能再加一次父流水金额
- **AND** 不因金额相同、收支相同、存在待确认或已忽略的建议而少算。解除后只按剩余确认关系计算。退款抵扣和两端转账关系本身不得去掉实际资金变动
- **AND** SQLite 和 PostgreSQL 的金额和币种口径一致。仅读取当前账本，不改变流水、来源、关联或账本版本

#### Scenario: 导入明确的账户间转账

- **WHEN** 正式导入流水为 `transfer_in` 或 `transfer_out`，子类型为 `internal_account_transfer`
- **THEN** 该账户余额 MUST 按实际金额和方向增减，独立一端不推算另一端。外部收支统计遵守[收支账本规则](../../cash-ledger/cash-ledger-browser/spec.md)
- **AND** 其他导入的 `transfer_in` 和 `transfer_out` 仍按来源策略排除

#### Scenario: 仅通过转账命令记转账

- **WHEN** 查看终端帮助或尝试运行 ft sync run
- **THEN** 帮助 MUST 不列出 sync，调用该命令 MUST 在本地返回非零退出码且不提交操作。ft cash transfer 保留独立的操作键和收据

#### Scenario: 手工转账

- **WHEN** 使用账户 ID 和时分或时分秒发起转账
- **THEN** 同币种只能传 --amount，提供 --to-amount 一律拒绝，跨币种必须提供 --to-amount。失败不得写入，成功后按各自币种查询余额

### Requirement: 终端在线身份与工作区操作

Rust CLI MUST 支持 auth register、login、status、logout。注册与登录 MUST 接受 --password-stdin 或 --password，不能同时使用。标准输入按 UTF-8 读取，最多 8192 字节，去掉末尾换行。会话状态 MUST 以当前用户私有权限原子保存，输出会话仅含用户、活动工作区 ID 与工作区列表，MUST NOT 打印登录令牌。

#### Scenario: 登录并选择工作区

- **WHEN** 用户通过标准输入登录，使用 workspace list、current、use 或 create 查看和选择工作区
- **THEN** list、use 和 create 返回会话，current 返回活动工作区。命令沿用原有 Kotlin 业务字段，未选工作区不得尝试操作其他工作区

#### Scenario: 工作区写入后收不到可靠结果

- **WHEN** 工作区、成员或邀请写入可能已送达，响应中断、服务异常或成功内容与提交不符
- **THEN** 命令非零退出，JSON 错误包含 result_unknown 和 commit_state=unknown。不得自动重发或用该响应切换工作区。用户可以用 workspace list 刷新会话，再查看成员。创建邀请时丢失的令牌无法补查

#### Scenario: 本地会话文件损坏

- **WHEN** 已有状态文件无法读取或格式损坏
- **THEN** 终端停止操作并保留文件，不把损坏状态当成首次登录，也不打印文件内容

#### Scenario: 并发登录和退出

- **WHEN** 一个终端请求尚未完成，另一个终端在同一状态文件登录新会话
- **THEN** 旧响应不得覆盖或清除新会话。退出时须清除原会话，远端退出失败须返回失败，未登录时不得宣称成功

#### Scenario: 管理工作区

- **WHEN** 用户执行 workspace rename、delete、member list、set-role、remove 或 invite create
- **THEN** CLI 绑定当前工作区并检查显式 --workspace，删除要求 --confirm-name，按原命令返回会话、成员列表、移除结果或邀请，冲突不改写其他工作区

#### Scenario: 受邀加入

- **WHEN** 用户先用 workspace invite preview TOKEN 查看邀请，再登录执行 workspace invite accept TOKEN
- **THEN** 预览无需登录，接受后返回新会话，后续操作绑定实际加入的工作区和授予的角色

### Requirement: CLI 管理账户币种

ft account create MUST 支持多次传 --currency，省略时只设置 CNY。ft account add-currency ID --currency CODE MUST 在当前工作区按账户修订追加币种并保留已有币种。预览和一步导入缺少币种时 MUST 非零退出，返回原准备 ID 和按账户汇总的缺少币种。改选账户失败 MUST 返回原 batch_id，允许用 --batch-id 重试。

#### Scenario: 追加后重新预览

- **WHEN** 仅支持 USD 的账户用于 CNY 流水
- **THEN** CLI MUST 返回该账户和 CNY，追加 CNY 后仍支持 USD，可用准备 ID 重新预览

### Requirement: 收支命令在线读取账本

Rust CLI MUST 按原参数提供 cash list 和 cash summary，在服务端按工作区、时区和筛选条件计算整组月度汇总与待处理笔数。列表支持游标和按位置翻页。JSON MUST 保留 workspace_id、字符串 ledger_seq 及原业务字段，省略 offline、synced_at。cash add 用于记账，cash record ID 用于查看流水，cash show ID 用于查看收支。三者沿用 Kotlin CLI 的业务 JSON 和参数，MUST NOT 接受临时的 cash record --account-id 写法。

#### Scenario: 按位置继续读取

- **WHEN** 用户用 --start-index 与 --ledger-seq 查询收支
- **THEN** 只返回指定版本的列表，版本已变时报告 read_snapshot_changed，不混用两次读取结果

#### Scenario: 按同一范围汇总

- **WHEN** 用户以相同工作区、时区和筛选条件执行 cash list 和 cash summary
- **THEN** 同一版本的汇总覆盖全部匹配收支，与列表第一页的月度汇总一致
