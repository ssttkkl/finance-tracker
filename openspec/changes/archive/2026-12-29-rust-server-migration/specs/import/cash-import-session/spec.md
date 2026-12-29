## MODIFIED Requirements

### Requirement: 服务端解析账单且不写业务账本

Compose 和 CLI MUST 把 CSV、XLSX、PDF 与旧 XLS 上传到当前工作区的 Rust 服务。文件解析、账户建议和预览 MUST NOT 写入流水、映射、关联、余额或收支。独立的账户创建和补币种按各自命令生效。

#### Scenario: 账单进入预览

- **WHEN** 使用者上传支持的账单并预览
- **THEN** 服务端 MUST 解析文件、计算结果并暂存继续操作所需的数据，不保留原文件、文件名和密码
- **AND** MUST NOT 仅因收到文件就改变业务账本

#### Scenario: 独立解析请求

- **WHEN** 单独调用 PDF、XLS 或 XLSX 解析接口
- **THEN** 服务端 MUST 只返回解析文档，不建立导入会话、不读取账本且不写入业务数据
- **AND** 有效行数 MUST 与返回的有效行一致。异常行 MUST 跳过，提示只说明错误代码和行号，不返回异常行原文。

#### Scenario: 确认前离开导入

- **WHEN** 使用者在确认前退出
- **THEN** MUST NOT 留下本次导入的流水或默认映射。已经完成的独立账户命令按退出选择与当前修订处理

### Requirement: 新链路的批次与预览由服务端暂存

服务端 MUST 按批次暂存解析结果、逐行原文、文件摘要、选择和预览，按配置的保留期回收。临时状态丢失后通过重新上传恢复，不影响已提交的事实和收据。

该链路中客户端 MUST 只按页读取预览项与详情，不得要求一次性下发整批预览正文。

Compose MUST 使用服务端会话和预览。客户端可以保存当前任务及未决操作的恢复引用，不得在本地重建可执行的导入计划。

#### Scenario: 服务端批次暂存过期

- **WHEN** 新链路批次超过存活期后被访问
- **THEN** 服务端 MUST 返回可识别的过期状态，客户端 MUST 提示重新上传
- **AND** 已提交事实与收据 MUST 不受影响

#### Scenario: 读取预览分页

- **WHEN** 客户端读取预览列表某一页
- **THEN** 服务端 MUST 只返回该页项目与下一页游标，不返回整批正文

### Requirement: 服务端批次容量有界且拒绝后保留当前版本

服务端 MUST 对单批次行数、单文件字节数、并发重算数与单批次峰值内存设上限，超出 MUST 以可识别错误拒绝，且拒绝 MUST 不破坏该批次的既有版本与选择集。

#### Scenario: 超出单批次行数上限

- **WHEN** 一次导入的行数超过上限
- **THEN** 服务端 MUST 拒绝该批次并说明上限，既有批次状态保持不变

#### Scenario: 并发重算排队

- **WHEN** 同时进行的重算数量超过并发上限
- **THEN** 每个服务进程最多同时执行 4 个预览。后续请求 MUST 排队并收到 HTTP 202 和任务 ID。Compose 在等待时显示处理中，CLI 自动等待，只输出最终结果。查询必须属于原登录会话和工作区，权限失效后不得读取结果。排队失败不得改变已有预览。

### Requirement: 导入账户选择按当前资金资格重验

导入预览和提交 MUST 按稳定账户 ID、当前工作区、存在、启用、允许类型及最终父流水和全部支付组成项实际需要的币种重验。导入选择携带的账户修订 MUST NOT 单独作为拒绝条件；名称、纯修订及无关币种变化不使有效选择失效。确认前 MUST 比较当前账本版本与生成预览时的版本。只要版本变化，CLI 和 Compose 均 MUST 重新预览，不得按旧预览写入。已提交的同一操作仍可按原操作键查询收据。来源映射或显式行补丁的账户失去所需资格时，MUST 拒绝整次提交；尚未写入时返回确定未提交，已开始事务的业务写入全部回滚。普通账户命令的严格修订约束不变，既有正式流水普通可变字段更新不新增账户启用要求。

#### Scenario: 保留有效账户选择

- **WHEN** 选择账户后，仅账户名称、纯修订或无关币种发生变化，当前所需资格仍满足
- **THEN** 系统 MUST 保留仍有效的账户选择。如账本版本未变，可按原预览提交

#### Scenario: 预览后账户改名导致账本版本变化

- **WHEN** 账户 ID、币种和金额未变，但改名使账本版本发生变化
- **THEN** 系统 MUST 拒绝旧预览，不写入流水、映射或收据，提示重新预览

#### Scenario: 账户缺少入账币种

- **WHEN** CLI 或 Compose 预览中最终分摊账户不支持所需币种
- **THEN** 服务端 MUST 列出缺少的币种和对应账户，整批停止，不发布新预览、不写草稿或流水。补齐后允许复用原文件生成预览

#### Scenario: 最终分摊账户失效

- **WHEN** 预览后，一条未显式修改资金字段的流水所映射账户被删除、停用或移除所需币种
- **THEN** 整次提交拒绝并提示重新核对，不发布部分成功收据或改变为另一种草稿结果

### Requirement: 服务端暂存沿用既有配置约束

服务端导入暂存的介质 MUST 由 `FT_IMPORT_STAGING_BACKEND` 显式选择 `memory` 或 `r2`，无默认值；`memory` MUST 要求 `FT_IMPORT_STAGING_ALLOW_MEMORY=1`。生产 MUST 使用 `r2`。

保留期 MUST 由 `FT_IMPORT_STAGING_TTL_SECONDS` 控制，默认 1800 秒，合法区间 1–1800 秒，越界 MUST 在启动期拒绝。清理 MUST 按 `FT_IMPORT_STAGING_SWEEP_SECONDS`（默认 30）与 `FT_IMPORT_STAGING_SWEEP_PAGE_SIZE`（默认 100）执行。

对象布局 MUST 保持 `{FT_R2_PREFIX:-cash-import}/parsed/{tokenDigest(id)}/session`，写入 MUST 使用条件写（`If-None-Match: *` 或 `If-Match`），不得无条件覆盖。暂存对象 MUST 不超过 128 MiB，单份解析结果 MUST 不超过 25 MiB，超限 MUST 以 `import_session_draft_too_large` 或存储不可用拒绝。`FT_R2_ENDPOINT` MUST 为 https 且不含路径、查询或片段，否则 MUST 在启动期拒绝。

服务端 MUST 只暂存解析结果、逐行原文、文件摘要和继续导入所需的批次信息，MUST NOT 留存上传文件、密码或文件名。上述暂存内容 MUST 共用同一保留期。暂存内容是短寿临时状态，不承担跨版本兼容：格式变更时旧内容按过期处理，不写兼容读取分支。

#### Scenario: 未显式选择暂存介质

- **WHEN** 服务端启动时缺少 `FT_IMPORT_STAGING_BACKEND`，或以 `memory` 启动但缺少 `FT_IMPORT_STAGING_ALLOW_MEMORY=1`
- **THEN** 服务端 MUST 以 `import_session_storage_config_invalid` 拒绝启动，不得静默选择介质

#### Scenario: 保留期越界

- **WHEN** `FT_IMPORT_STAGING_TTL_SECONDS` 配置为 0 或大于 1800
- **THEN** 服务端 MUST 在启动期拒绝，不得截断为上限值继续运行

#### Scenario: 暂存对象被并发覆盖

- **WHEN** 两个请求同时写入同一批次暂存对象
- **THEN** 后写者 MUST 因条件写失败而得到可识别的冲突，不得覆盖已写入内容

#### Scenario: 超出体积上限

- **WHEN** 单份解析结果超过 25 MiB 或暂存对象超过 128 MiB
- **THEN** 服务端 MUST 拒绝并返回 `import_session_draft_too_large`，既有批次状态保持不变

## REMOVED Requirements

### Requirement: 旧导入收据迁入统一结果而不伪造证据

**Reason** 用户确认无旧数据，当前 Rust 服务使用新库。没有需要迁入的旧导入收据。
**Migration** 不迁移旧库，不保留历史账户计数或旧键特例。现行收据按原用户、工作区和操作键读取。
