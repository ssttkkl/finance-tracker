## Why

PR #126 的非性能必需检查失败两处：

- Backend (Kotlin)：`CashImportWriteSetHttpTest.staleBaselineAndRulesRejectWholeNewCommandButOriginalKeyStillReplays[sqlite]` 在 15 秒等待内没有收到终态。异步导入工作线程用 `busy_timeout=0` 记录 `rejected` 终态；SQLite 瞬时争锁会让这次很小的终态写入失败，操作继续占着 30 秒执行租约，状态查询只能等租约自然过期。
- Compose Web E2E：`新建账户重试沿用原保存，返回时刷新账户列表` 点击 `cash.import.to-accounts` 后仍停在文件步骤。Compose Web 偶发丢失文件步骤收尾期间的首次画布点击；上一轮 CI 中 `导入补币种后按原修订撤销账户改动` 也在同一跳转失败。

用户明确只修 performance 以外的失败；`client-operations-performance`、Installed CLI 的 p95／RSS 预算失败不在本次范围。

## What Changes

- 终态记录改为有界重试；重试仍失败时立即释放执行租约，让下一次 worker tick 接续，而不是等 30 秒。
- 后端测试等待窗口从 15 秒放宽到 45 秒，覆盖租约过期后的恢复路径；不改变业务断言。
- Web E2E 在进入账户步骤时验证步骤已真实渲染，必要时重试点击；不改产品 UI。

范围仅限上述两处失败的直接根因与受影响测试。非目标：不调整任何性能预算、测量方法、安装 CLI 场景，不改变产品语义、API、存储、财务计算或用户可见文案。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

无。主规格已要求受理记录可查询、终态可恢复；本次只修正终态写入的瞬时争锁恢复和测试跳转等待。

## Impact

影响后端异步导入终态的落库路径和 Compose Web E2E 跳转辅助；无数据迁移、API 或 UI 变化。回滚为反转本次提交。PR 其余性能失败按用户决定不处理。
