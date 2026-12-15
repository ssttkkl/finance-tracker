## MODIFIED Requirements

### Requirement: 服务端是唯一导入链路

服务端 MUST 提供完整的导入链路：原文接收、解析、规范化、来源身份派生、账户映射、关系匹配、计划构造、写集组装与结论生成，并对已有批次按页提供预览。该链路 MUST 是全部客户端（Rust CLI、Compose 及其后续形态）的目标链路；客户端 MUST NOT 实现导入解析、映射、匹配或计划计算。

既有「端侧计算 + 提交写集」入口（`POST /api/v1/cash-import/write-set`）MUST 标记为弃用，并在 Compose 迁移到批次链路前保持可用：提交与收据 MUST 按同一套校验与事务规则处理，`MUST NOT` 新增字段、新增能力或改变校验强度；调用量 MUST 可观测（按调用方与时间窗统计）。该入口的下线是计划内动作：Compose 迁移完成后 MUST 删除其路由、校验入口、DTO、语料与测试（D12）。

迁移验收以同一输入经两条链路的结果比对作为**语义 oracle**（D10），它不构成对外兼容合同，也不要求响应逐字节相同（有意偏离登记在 `design.md` 偏离清单）：

- 交易、组成项、分录、关系、来源绑定与账户映射的数量与内容 MUST 一致；
- 写集正文与结论规范文本 MUST 逐字节一致（含键顺序、非 ASCII 转义与 SHA-256 结果）；
- 收据语义与幂等行为 MUST 一致。

批次、解析结果、选择集与计划由服务端持有时，服务端 MUST 以批次版本号裁决并发修改；计划不可提交 MUST 返回 `plan_changed`，不得静默重算后提交。

#### Scenario: 预览后账本发生变化

- **WHEN** 用户确认导入时，账本版本与预览版本不同
- **THEN** 服务端 MUST 返回 409 `ledger_version_mismatch`，不得写入流水、映射、收据或推进版本，客户端 MUST 提示“账本已发生变化，请重新预览后再导入”
- **AND** 服务端 MUST 从 `batch_id` 对应的预览取得账本版本，不得要求调用方另传版本号。已成功的原请求重放 MUST 返回原收据

#### Scenario: 两个终端预览的导入内容不同

- **WHEN** 第一个终端预览支出 28 元，第二个终端更新文件后预览支出 55 元，期间账本未变化
- **THEN** 新预览 MUST 返回不同的 `batch_id`，使用旧 ID 确认 MUST 返回 409 `plan_changed`，不得写入任何流水或收据
- **AND** 更改目标账户或影响入账结果的选择 MUST 同样使原 ID 失效，翻页 MUST 保持同一预览 ID

#### Scenario: 单来源没有可靠的预选账户

- **WHEN** 未指定账户且来源身份不能可靠匹配唯一可用账户
- **THEN** CLI 的 preview 和 run MUST 停止并提示使用 `--account-id`，不得生成预览、写入流水或收据，不得按 ID 顺序选账户

#### Scenario: CLI 先选账户再预览

- **WHEN** 用户执行 `ft import preview FILE [--account-id ID]`
- **THEN** 服务端 MUST 在生成预览前确定工作区内的有效账户，返回 `batch_id`、`account_id`、`total`、`items`、`next`，不得修改账本或生成入账收据
- **AND** `ft import confirm BATCH_ID` MUST 只使用预览中已选的账户，不接受账户或版本参数。`ft import run` MUST 保留一步导入

#### Scenario: Rust CLI 发起整批导入

- **WHEN** CLI 创建批次并上传原文
- **THEN** 服务端 MUST 完成解析、规范化与身份派生，并返回源账户分组与行数
- **AND** CLI MUST 按页读取预览，不下载整批行数据自行计算

#### Scenario: 弃用入口在迁移窗口内被调用

- **WHEN** 尚未切换的 Compose 客户端完成端侧计算并提交写集
- **THEN** 服务端 MUST 按同等规则校验并应用，返回与迁移前一致的收据
- **AND** 该请求 MUST NOT 返回弃用错误，也 MUST NOT 降级校验
- **AND** 该调用 MUST 计入弃用观测，供判定移除时机

#### Scenario: 要求扩展弃用入口

- **WHEN** 需要在写集提交入口增加字段、能力或新的导入规则
- **THEN** 该变更 MUST 被拒绝，MUST 改为在批次链路实现
- **AND** 弃用入口只接受缺陷修复

#### Scenario: Compose 迁移完成后下线旧入口

- **WHEN** Compose 已迁移到批次链路
- **THEN** 旧入口的路由、校验入口、DTO、语料与测试 MUST 被删除，并在删除时同步本主规格
- **AND** 删除前只需确认观测记录中该入口已停止被调用，不设额外保留期
- **AND** 删除前 MUST NOT 以「已收口」为由提前拒绝该入口

#### Scenario: 两条链路对同一账单的结果比对

- **WHEN** 验收期同一份账单分别经端侧链路与服务端链路计算
- **THEN** 写集内容与结论摘要 MUST 一致，计数与引用 MUST 全等
- **AND** 出现差异 MUST 先判定是缺陷还是已登记的接口偏离，不得默认以任一侧为准

### Requirement: 服务端计算并可校验

服务端 MUST 由同一份领域实现产出计划与写集，并在应用前完成引用、币种、账户资格、修订与覆盖证据的校验。校验失败 MUST 整笔拒绝，不得写入部分事实。

服务端 MUST 在弃用窗口内以同等规则校验客户端已产出的写集（`POST /api/v1/cash-import/write-set`），该入口 MUST NOT 获得新能力；其下线与 Compose 迁移同批执行（D12）。

#### Scenario: 服务端产出的写集被应用

- **WHEN** 服务端确认一个可提交计划
- **THEN** 事务内 MUST 写入流水、组成项、分录、关系、来源绑定与账户映射，并递增账本版本与写入收据
- **AND** 任一写入失败 MUST 整笔回滚，`ledger_seq` 不前进

#### Scenario: 旧客户端提交自算写集

- **WHEN** 尚未切换的客户端提交完整写集
- **THEN** 服务端 MUST 以同一校验规则处理并返回等价收据
- **AND** 该校验 MUST NOT 因入口弃用而放宽

### Requirement: 全部来源在服务端可解析

新链路中 CSV、XLSX、旧 XLS 与 PDF 账单 MUST 均在服务端解析。服务端 MUST 对上传施加行数上限、单文件字节上限、解压比上限与解析超时，超限 MUST 拒绝并可识别。

端侧解析（CSV/XLSX）在 Compose 客户端上 MUST 在迁移窗口内保持可用，但 MUST 冻结：不得新增来源格式、不得新增或修改解析规则、不得放宽体积与内容限制。

#### Scenario: 新链路上传 CSV 账单

- **WHEN** CLI 上传 CSV 账单原文
- **THEN** 服务端 MUST 按来源适配完成解析并返回识别行数，客户端不参与解析

#### Scenario: 上传异常压缩包

- **WHEN** 上传的表格文件解压后超过上限或解析超时
- **THEN** 服务端 MUST 拒绝该文件并返回可识别错误，不得部分导入

#### Scenario: 端侧被要求新增来源格式

- **WHEN** 需要在 Compose 端侧新增一种账单来源或修改端侧解析规则
- **THEN** 该需求 MUST 在服务端链路实现，端侧实现 MUST NOT 扩展
