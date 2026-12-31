## MODIFIED Requirements

### Requirement: 现金账户详情与转账

ft account list 和 ft account show ACCOUNT_ID MUST 沿用原命令及业务 JSON，接受 --workspace。list 返回 accounts，show 返回 account 和按币种排序的 balances。账户 ID 与修订为十进制字符串。ft cash transfer MUST 保留 --from-account、--to-account、--amount、--from-currency、--to-currency、--date、--time、--to-amount、--note 和 --workspace，返回 operation_id 和 receipt。结果不明时沿用单笔记账的进程内收据查询。

#### Scenario: 查询已入账的支付项

- **WHEN** 同一账户有已入账的分摊项、尚待分摊的草稿和已删除的流水
- **THEN** 仅按当前工作区内正式有效的支付项分账户、分币种精确汇总。没有支付项时使用原单笔流水。手工记账和手工转账计入对应账户。无发生额时不虚构余额

#### Scenario: 同一笔支付有多份记录

- **WHEN** 多个支付项经活动且已确认的 [同笔支付关系](../../../../../../specs/cash-ledger/transaction-relations/spec.md) 表明同一账户、币种、方向和金额的同一次资金变动
- **THEN** 账户余额 MUST 只计一次直接或间接关联的同一支付项。消费和实际退款分别按方向计算。未关联的其他分项仍各自计算，不能再加一次父流水金额
- **AND** 不因金额相同、收支相同、存在待确认或已忽略的建议而少算。解除后只按剩余确认关系计算。退款抵扣和两端转账关系本身不得去掉实际资金变动
- **AND** SQLite 和 PostgreSQL 的金额和币种口径一致。仅读取当前账本，不改变流水、来源、关联或账本版本

#### Scenario: 导入明确的账户间转账

- **WHEN** 正式导入流水为 `transfer_in` 或 `transfer_out`，子类型为 `internal_account_transfer`
- **THEN** 该账户余额 MUST 按实际金额和方向增减，独立一端不推算另一端。外部收支统计遵守[收支账本规则](../../../../../../specs/cash-ledger/cash-ledger-browser/spec.md)
- **AND** 其他导入的 `transfer_in` 和 `transfer_out` 仍按来源策略排除

#### Scenario: 仅通过转账命令记转账

- **WHEN** 查看终端帮助或尝试运行 ft sync run
- **THEN** 帮助 MUST 不列出 sync，调用该命令 MUST 在本地返回非零退出码且不提交操作。ft cash transfer 保留独立的操作键和收据

#### Scenario: 手工转账

- **WHEN** 使用账户 ID 和时分或时分秒发起转账
- **THEN** 同币种只能传 --amount，提供 --to-amount 一律拒绝，跨币种必须提供 --to-amount。失败不得写入，成功后按各自币种查询余额
