## Why

账户间转账未配对时误计外部支出。有凭证的零元业务被当成余额调整永久隐藏。普通转账和独立退款在确认前后月度统计不同。

## What Changes

让导入预览与账本复用独立流水的经济类型判断。按本方实际金额保留内部转账，不改余额。明确导入的零元正式业务由零元开关控制。保留已确认关系、余额校准和缺证历史的处理，不改入账事实和配对门槛。

## Capabilities

### Modified Capabilities

- `cash-ledger/cash-ledger-browser`。详见本变更的验收场景。
- `import/cash-import-session`。预览汇总口径。
- `cash-ledger/transaction-relations`。区分生效关系与独立流水。

## Impact

影响服务端在线导入核对、收支列表、筛选、导入结果和月度统计。客户端继续使用原有字段与筛选，数据库和命令不变。
