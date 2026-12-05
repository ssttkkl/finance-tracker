## Why

Compose 核对账单时已经生成可提交正文，确认时又重新编码。普通同步和导入恢复读取整份快照或收据，大账本的单次响应随数据量增长。

## What Changes

- 三端复用本次核对的请求正文，在用户确认时冻结。
- 在当前会话支持分页时，日常同步与导入共用分页快照，原键收据按页核实。
- 优化 Web 结果明细的校验与归档。
- 性能接入完成后调整等待页。主标题固定，次要文字跟随阶段；取消按钮和左上角关闭入口采用同一资格与确认弹窗。

## Capabilities

### Modified Capabilities

- `shared/ledger-snapshot-sync`：Compose 共享快照读取协商分页。
- `import/local-import-pipeline`：核对正文复用、按原键分页恢复和确认导入后的等待与取消。

## Impact

涉及 Compose Web、Android、iOS 与共享客户端。服务端沿用既有协议，缓存沿用既有格式，可回退客户端。
