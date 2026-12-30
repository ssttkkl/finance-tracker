## MODIFIED Requirements

### Requirement: 关系种类具有明确业务影响

系统 MUST 支持 `payment_mirror`、`transfer_pair` 和 `refund_offset`。已确认的内部转账和信用账户还款关系不改变既有来源策略计算的账户余额，且不计入外部收支。独立流水按[收支账本](../cash-ledger-browser/spec.md)统计。退款确认抵扣后冲销原消费，不改写原消费金额。三类关系 MUST 不保存或接受业务子类型；转账按两端币种派生同币种／跨币种形态。`refund_offset` 通过 `p2p_out/p2p_in` 角色表达个人转账、红包或群收款退回，两端保留各自的记录类型。自动和人工的共同硬约束见“关系写入只受共同硬约束控制”；业务标签与发现规则分别派生和管理。

#### Scenario: 内部转账
- **WHEN** 两条方向相反的现金流水被确认为 `transfer_pair`
- **THEN** 两端余额 MUST 保持既有来源策略的计算结果，收支账本必须显示内部转账且不得计入收入或支出

#### Scenario: 部分退款
- **WHEN** 一笔退款只冲销原消费的部分金额，或一笔原始支出对应多笔退款
- **THEN** 每笔退款 MUST 保留为独立现金流水并分别建立 `refund_offset`，所有冲销金额的精确十进制合计不得超过原始支出的绝对金额，投影 MUST 只显示剩余净消费

#### Scenario: 转账或红包精确退回
- **WHEN** 自动发现的转账或红包退回与原出账具有相同账户、币种、精确金额、明确原交易标识和有效时间顺序，并通过共同硬约束
- **THEN** 系统 MUST 建立 `refund_offset` 并保存 `p2p_out/p2p_in` 角色，收支投影不得把退回展示为独立收入，且原支出和退回 MUST 分别保留来源类型。退回为 `transfer_reversal`，原支出为普通转账转出或历史 `transfer_reversal`
