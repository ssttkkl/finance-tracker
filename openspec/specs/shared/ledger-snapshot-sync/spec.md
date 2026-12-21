# shared/ledger-snapshot-sync Specification

## Purpose

定义工作区版本及在线分区分页读取，保证每次读取都能识别版本变化、错误的游标范围和超出预算的响应。当前服务不提供整份离线快照或离线增量流。

## Requirements
### Requirement: 工作区账本版本单调递增

服务端 MUST 为每个工作区维护单调递增的账本版本，每个包含规范事实写入的业务事务 MUST 对该工作区仅推进一次，且 MUST 与事实写入在同一事务内推进；同事务中的多行、多表写入 MUST 共用版本。仅查询、会话或收据写入 MUST NOT 推进账本版本。

#### Scenario: 提交成功后版本推进

- **WHEN** 一次写集提交成功
- **THEN** 该工作区账本版本 MUST 严格大于提交前的值

#### Scenario: 提交失败不推进版本

- **WHEN** 一次写集提交因校验失败而整体回滚
- **THEN** 工作区账本版本 MUST 保持不变

#### Scenario: 批量事实写入共用一次版本推进

- **WHEN** 一次业务事务修改同一工作区的多条流水及关系
- **THEN** 该工作区账本版本 MUST 仅加一
- **AND** 事务或保存点回滚 MUST NOT 遗留额外版本推进

### Requirement: 轻量版本查询

服务端 MUST 提供只返回当前工作区账本版本的轻量查询接口，且 MUST 只对当前已登录成员的选定工作区返回。

#### Scenario: 查询当前版本

- **WHEN** 端侧查询账本版本
- **THEN** 服务端 MUST 只返回账本版本 `ledger_seq` 和规则版本 `rules_version`，不得返回账本事实
- **AND** 非成员或未选定工作区 MUST 被拒绝

### Requirement: 账本分区按版本分页读取

`GET /api/v1/ledger/pages` MUST 在同一工作区读事务中检查版本并读取指定分区，响应前再次检查访问权限。游标绑定工作区、账本版本、分区及末行标识。两种数据库对相同事实的金额、时间和顺序必须等价，数字标识按数值比较，文本标识按文本比较。

#### Scenario: 版本或分区不匹配

- **WHEN** 客户端提供的账本版本已过期，或游标来自其他工作区、版本或分区
- **THEN** 服务端 MUST 拒绝读取。显式版本不匹配返回 `ledger_version_mismatch`，游标范围不符返回 `ledger_cursor_invalid`

#### Scenario: 满页时继续读取

- **WHEN** 请求未传数量或指定了数量
- **THEN** 服务端 MUST 使用配置默认值或指定值，再限制到 1 至 1,000 项。`FT_PAGE_LIMIT` 默认 500，允许 1 至 5,000
- **AND** 满页且有末行标识时返回下一页游标，即使下一页为空

#### Scenario: 整页超过响应预算

- **WHEN** 整页 JSON 序列化后超过 `FT_PAGE_MAX_BYTES`，默认 256 KiB，可设 4 KiB 至 4 MiB
- **THEN** 服务端 MUST 返回 413 和 `page_too_large`，提供实际字节数和上限，不截断结果
