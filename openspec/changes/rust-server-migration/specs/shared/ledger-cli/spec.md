## ADDED Requirements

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

## MODIFIED Requirements

### Requirement: 写入中断后恢复同一次操作

CLI MUST 在发送可恢复写入前固定原身份、工作区、操作身份和正文。独立发起的两笔相同收支仍是两笔业务。cash add 结果未知时 MUST 在原进程按操作 ID 查询原收据，查不到确定结果时返回非零退出码及原操作 ID，MUST NOT 自动重发或提供跨进程恢复命令。其他可恢复操作仍按各自合同接续。

#### Scenario: 保存收支后客户端未收到响应

- **WHEN** cash add 已发送但未收到明确结果
- **THEN** 在原进程用相同身份、工作区与操作 ID 查询收据，有结果时显示实际结果，结果未知时报告原操作 ID，不能重复入账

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

CLI 命令面由 Rust 侧重新定义：不保留旧参数别名、旧输出格式与旧本地缓存格式的兼容层（D13）；缓存失效即重建。

#### Scenario: 服务端计算超时或拒绝

- **WHEN** 服务端因容量或版本冲突拒绝核对
- **THEN** CLI MUST 输出可识别的错误码与下一步动作，不重试为本地计算

## REMOVED Requirements

### Requirement: 现金账单整批核对与跨进程接续

CLI 不再在本地解析 CSV/XLSX 或计算核对结果，该职责已收口到服务端；由「现金账单整批核对由服务端持有并可跨进程接续」取代。

### Requirement: CLI 整批核对的计算与反馈

CLI 不再复用端侧核对计算产物；由「核对计算与反馈的职责分离」取代。

### Requirement: 现金导入确认可选择等待最终收据或仅等待受理

Rust CLI 的导入确认是同步返回收据，没有 `--no-wait` 持久受理模式；异步状态机未移植（见 design.md §5.1）。
