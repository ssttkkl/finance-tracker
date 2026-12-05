## Why

Compose 在等待服务器完成账单导入时每 500 毫秒检查一次状态。每次检查之间等待 1 秒即可满足进度反馈需要，并减少待处理操作的请求量。

## What Changes

- Compose Web、Android、iOS 在服务器返回非终态后等待 1 秒，再查询同一条导入操作。
- 首次状态查询、显式取消、已入账后的收据读取及账本刷新依旧由各自的业务事件触发。

## Capabilities

### Modified Capabilities

- `import/local-import-pipeline`：调整 Compose 自动查询导入状态的间隔。

## Impact

只改 Compose 共享导入宿主。CLI、后端接口、等待总时限、写集和恢复材料沿原合同运行。回滚只需撤回 Compose 的轮询间隔修改。
