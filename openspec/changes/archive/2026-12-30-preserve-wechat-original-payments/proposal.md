## Why

微信原消费和原转账在发生退款后仍是支出。账单状态被当成独立回款，导致原支出被错分，直接改类型又会破坏转账退回的原交易核对。

## What Changes

后续导入区分原支出和独立退款、退回。保留退款来源信息与原单抵扣，兼容历史合法关联。不批改已保存流水，不降低自动确认的证据门槛。

## Capabilities

### Modified Capabilities

- `cash-ledger/cash-record-classification`。详见本变更的验收场景。
- `cash-ledger/transaction-relations`。转账原支出与退回角色。

## Impact

涉及微信分类、结构化订单核对和共享角色校验。数据库结构、客户端交互、账户映射及其他渠道分类不变。
