## MODIFIED Requirements

### Requirement: 转账退回分类与退款冲销关系可以并存
微信账单中，商户消费、个人转账、红包和群收款等原支出 MUST 保留其原消费或普通转账类型。当前状态出现退款、退回或退还不得改变原交易类型。独立消费退款按退款处理，独立的个人转账、红包或群收款退回保存为 `transfer_reversal`，关系扫描 MUST NOT 将其改写为 `refund`；当来源同时提供唯一原交易标识、账户、币种、精确金额和有效时间顺序时，自动发现可生成 `refund_offset`，通过共同硬约束后以 `p2p_out/p2p_in` 角色抵扣其对应出账；人工确认不要求这些发现条件，合法性由 [交易关系](../transaction-relations/spec.md) 统一定义。

#### Scenario: 微信消费退款后原支出保留消费类型
- **WHEN** 商户消费支出显示已全额退款或已退款及金额，账单另有独立的消费退款
- **THEN** 原支出保持消费，独立退款记为退款。两项分别保留原始方向、状态及订单证据，按既有关联规则核对

#### Scenario: 微信红包退回被冲销
- **WHEN** 微信红包退回为 `transfer_reversal`，对应红包出账为 `transfer_out/ordinary_transfer` 或历史 `transfer_reversal`，并且两条流水的来源交易标识、账户、币种、金额和时间顺序一致
- **THEN** 两条流水 MUST 各自保留原类型，同时可以建立带 `p2p_out/p2p_in` 角色的 `refund_offset`，不得把退回显示为消费退款记录类型

#### Scenario: 缺少原交易标识的转账退回
- **WHEN** 转账退回只有自由文本或金额方向证据，缺少唯一原交易标识
- **THEN** 系统 MUST 保持 `transfer_reversal` 且不得通过平台原生退回发现规则自动建立关系；不限制通过共同硬约束的人工确认
