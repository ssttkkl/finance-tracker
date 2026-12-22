## MODIFIED Requirements

### Requirement: 服务端是唯一导入链路

服务端 MUST 提供完整的导入链路：原文接收、解析、规范化、来源身份派生、账户映射、关系匹配、计划构造、写集组装与结论生成，并对已有批次按页提供预览。该链路 MUST 是全部客户端（Rust CLI、Compose 及其后续形态）的目标链路；客户端 MUST NOT 实现导入解析、映射、匹配或计划计算。

Rust CLI、Compose Web、Android、iOS MUST 使用服务端生成的预览和确认结果。服务端 MUST NOT 接受客户端生成的写集。客户端可以收集账户选择、分摊、草稿决定和表单输入，不能用本地账本快照替代当前预览。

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
- **AND** CLI 的 preview 和 review MUST 为每笔将保存的流水返回字符串金额 `amount` 和对应的币种代码 `currency`，例如 `USD`。
- **AND** `ft import confirm BATCH_ID` MUST 只使用预览中已选的账户，不接受账户或版本参数。`ft import run` MUST 保留一步导入

#### Scenario: 账单更新后两端的手填值冲突

- **WHEN** 当前预览中的关联两端已有不同的手填公共值
- **THEN** CLI 和批次 HTTP 预览 MUST 保留待确认建议，`relation.conflict_fields` 只列出冲突字段名。请求接受该建议 MUST 返回 `common_field_conflict`，不发布替代预览
- **AND** 原预览仍可确认，其他合法流水照常导入。冲突双方仍独立，使用者可在流水详情选择公共值

#### Scenario: CLI 调整当前预览的关联建议

- **WHEN** 调用方使用 `ft import preview --batch-id BATCH_ID --decide SUGGESTION_ID=accept`，或改用 `defer`、`ignore`
- **THEN** 服务端 MUST 只处理当前工作区、用户及最新计划里的合法建议，返回新预览 ID 和实际选择，接受时给出预计合并结果。旧 ID 立即失效
- **AND** `--decide` 可重复指定不同建议，重复、未知、过期的建议或同时改选账户 MUST 整批拒绝。确认前不改动账本
- **AND** 最终确认 MUST 在同一事务中应用预览已确定的自动抵扣和用户明确接受的关系、保留延后建议、关闭被忽略的建议。只有符合[交易关联规则](../../../../../specs/cash-ledger/transaction-relations/spec.md)的唯一原订单全额退款或微信原路全额退回可以默认抵扣。未选择的普通转账和其他退款建议仍待确认

#### Scenario: Rust CLI 发起整批导入

- **WHEN** CLI 创建批次并上传原文
- **THEN** 服务端 MUST 完成解析、规范化与身份派生，并返回源账户分组与行数
- **AND** CLI MUST 按页读取预览，不下载整批行数据自行计算

#### Scenario: 两端使用相同的账户选择

- **WHEN** CLI 和 Compose 在同一账本版本下用相同文件、映射和行决定生成预览
- **THEN** 即将保存的流水、草稿、重复与跳过的行 MUST 一致
- **AND** 账户未选等阻止 CLI 生成预览的情形按各入口的选择合同处理

#### Scenario: 网络中断

- **WHEN** 客户端无法发出请求
- **THEN** MUST 显示“网络异常”，不得切换到离线计算或预先探测网络状态

#### Scenario: 确认前退出与确认后等待

- **WHEN** 用户尚未确认导入
- **THEN** Compose MUST 允许按现有退出流程放弃导入，并单独处理已保存的账户改动
- **WHEN** 用户确认后正在等待入账结果
- **THEN** 服务端 MUST 在一次事务中完成确认。Compose MUST 展示“正在导入”和当前阶段，不显示取消导入操作，关闭或返回不得中断提交

#### Scenario: 原操作可能已提交

- **WHEN** 确认后未收到结果
- **THEN** Compose MUST 使用原操作查询结果，只有服务明确允许才可重试原请求
- **AND** 已提交时 MUST 显示实际收据，不得重新写入

### Requirement: 服务端计算并可校验

服务端 MUST 由同一份领域实现产出计划与写集，并在应用前完成引用、币种、账户资格、修订与覆盖证据的校验。校验失败 MUST 整笔拒绝，不得写入部分事实。

服务端 MUST 在事务内重新验证当前用户、工作区、写入权限和账本版本。确认请求不能改变已预览的文件或账户选择。

#### Scenario: 服务端产出的写集被应用

- **WHEN** 服务端确认一份包含实际新增流水及已确认关系的有效计划
- **THEN** 事务内 MUST 写入计划涉及的流水、组成项、分录、关系、来源绑定与账户映射，账本版本只推进一次，并保存收据
- **AND** 任一写入失败 MUST 整笔回滚，`ledger_seq` 不前进

#### Scenario: 客户端直接提交计算结果

- **WHEN** 请求到达已移除的本地写集路径
- **THEN** 服务端 MUST 拒绝请求，不产生业务写入、收据或账本版本变化

### Requirement: 已接入的来源由服务端解析

Rust 现金导入接入支付宝、微信、建行借记卡、工行信用卡和工行借记卡，渠道标识依次为 `alipay`、`wechat`、`ccb_debit`、`icbc_credit` 和 `icbc_debit`。各渠道按各自格式识别。CSV、XLSX、旧 XLS 与 PDF 账单 MUST 均在服务端解析。服务端 MUST 对上传施加行数上限、单文件字节上限、解压比上限与解析超时，超限 MUST 拒绝并可识别。

Compose 和 CLI MUST 向服务端上传账单进行解析，不在客户端保留另一套格式识别和归一化逻辑。

#### Scenario: 新链路上传 CSV 账单

- **WHEN** CLI 上传 CSV 账单原文
- **THEN** 服务端 MUST 按来源适配完成解析并返回识别行数，客户端不参与解析

#### Scenario: 上传异常压缩包

- **WHEN** 上传的表格文件解压后超过上限或解析超时
- **THEN** 服务端 MUST 拒绝该文件并返回可识别错误，不得部分导入

#### Scenario: 端侧被要求新增来源格式

- **WHEN** 需要在 Compose 端侧新增一种账单来源或修改端侧解析规则
- **THEN** 该需求 MUST 在服务端链路实现，端侧实现 MUST NOT 扩展
