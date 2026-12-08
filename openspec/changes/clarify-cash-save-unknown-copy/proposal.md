## Why

手工记账或转账无法确认保存结果时，提示应说明哪笔收支需要确认，以及为什么要返回收支账本。

## What Changes

- 将无法安全继续原保存时的简体中文提示替换为用户确认的文案。
- 范围为现有状态提示。继续原保存的文案、写入行为和其他「核对」文案沿用现状。

## Capabilities

### Modified Capabilities

- `cash-ledger/cash-ledger-browser` 的记账结果未知提示采用已确认的中文文案。

## Impact

Web、Android 和 iOS 共用的 Compose 字符串资源。
