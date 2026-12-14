## MODIFIED Requirements

### Requirement: 新链路的批次与预览由服务端暂存

服务端导入链路的账单原文、解析结果与预览 MUST 按批次暂存，并按配置的存活期回收。暂存 MUST 可丢弃：丢失后 MUST 通过重新上传恢复，不得使已提交事实失效。

该链路中客户端 MUST 只按页读取预览项与详情，不得要求一次性下发整批预览正文。

Compose 客户端在本地持有会话与预览的既有行为 MUST 在迁移窗口内保持不变，但 MUST 冻结：不得新增会话能力或改动容量规则。新链路 MUST NOT 复用它，服务端批次是全部导入会话的目标载体。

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
- **THEN** 后续请求 MUST 排队而不是读取到中间状态，客户端 MUST 得到明确的处理中响应

## ADDED Requirements

### Requirement: 服务端暂存沿用既有配置约束

服务端导入暂存的介质 MUST 由 `FT_IMPORT_STAGING_BACKEND` 显式选择 `memory` 或 `r2`，无默认值；`memory` MUST 要求 `FT_IMPORT_STAGING_ALLOW_MEMORY=1`。生产 MUST 使用 `r2`。

保留期 MUST 由 `FT_IMPORT_STAGING_TTL_SECONDS` 控制，默认 1800 秒，合法区间 1–1800 秒，越界 MUST 在启动期拒绝。清理 MUST 按 `FT_IMPORT_STAGING_SWEEP_SECONDS`（默认 30）与 `FT_IMPORT_STAGING_SWEEP_PAGE_SIZE`（默认 100）执行。

对象布局 MUST 保持 `{FT_R2_PREFIX:-cash-import}/parsed/{tokenDigest(id)}/session`，写入 MUST 使用条件写（`If-None-Match: *` 或 `If-Match`），不得无条件覆盖。暂存对象 MUST 不超过 128 MB，单份解析结果 MUST 不超过 25 MB，超限 MUST 以 `import_session_draft_too_large` 或存储不可用拒绝。`FT_R2_ENDPOINT` MUST 为 https 且不含路径、查询或片段，否则 MUST 在启动期拒绝。

新链路新增的原始上传文件与批次元数据 MUST 与解析结果共用同一保留期，不得引入第二套过期规则。暂存内容是短寿临时状态，不承担跨版本兼容：格式变更时旧内容按过期处理，不写兼容读取分支。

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

- **WHEN** 单份解析结果超过 25 MB 或暂存对象超过 128 MB
- **THEN** 服务端 MUST 拒绝并返回 `import_session_draft_too_large`，既有批次状态保持不变
