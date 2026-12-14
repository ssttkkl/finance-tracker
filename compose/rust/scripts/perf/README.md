# Rust CLI 性能预算

`cli-bench.py --server URL --cli <ft-cli> --work <目录> [--warmups 5] [--samples 30] [--out report.json]`

准备阶段全部走被测 CLI 本身：注册 → 建工作区 → 建账户 → `import run` 3 个文件（3,000 行 / 12 个月），再留一个只上传不确认的批次给 `import status/mapping/review` 用。之后每个场景起一个新进程，5 次 warmup + 30 次采样取 p95，RSS 取 `/usr/bin/time` 的高水位（macOS `-l`、Linux `-v`）。

场景与预算在 `cli-scenarios.json`；写回 `compose/client-operations/perf/budgets.json` 用 `recalibrate.py`。

## 重标定口径

```
budgetMs     = max(20,    ceil((p95 × 1.5 + 15ms) / 5)   × 5)
maxRssBytes  = max(24MB,  ceil(p95Rss × 1.5 / 4MB)       × 4MB)
```

`p95 × 1.5` 是回归余量，`+15ms` 是给 CI 机器冷启动差异的地板，两个后端取较大的一侧。

## 新旧对照（Apple M4 / 10 核 / 16GB，本地 loopback）

| 场景 | Rust p95 SQLite | Rust p95 PG | 新预算 | 旧 Kotlin CLI p95 | 旧内存 | 旧预算 |
|---|---|---|---|---|---|---|
| `cli.help` | 4.5ms | 5.7ms | 25ms / 24MB | 216.7ms | 79.9MB | 300ms / 96MB |
| `cli.ledger-version` | 5.8ms | 8.6ms | 30ms / 24MB | 211.8ms（`version`） | 79.9MB | 300ms / 96MB |
| `cli.auth-session` | 6.3ms | 8.9ms | 30ms / 24MB | 294.8ms（`auth.status`） | 90.4MB | 300ms / 128MB |
| `cli.workspace-list` | 5.5ms | 8.5ms | 30ms / 24MB | 287.6ms | 89.9MB | 300ms / 128MB |
| `cli.account-list` | 5.7ms | 8.2ms | 30ms / 24MB | 264.7ms | 108.7MB | 250ms / 128MB |
| `cli.ledger-pages` | 9.2ms | 8.9ms | 30ms / 24MB | 436.9ms（`cash.list`） | 121.4MB | 1000ms / 192MB |
| `cli.import-status` | 5.5ms | 8.6ms | 30ms / 24MB | 281.8ms（`import.status`） | 99.7MB | 1000ms / 128MB |
| `cli.import-mapping` | 36.5ms | 41.1ms | 80ms / 24MB | 3969.0ms（`import.map`） | 502.4MB | 1000ms / 256MB |
| `cli.import-review` | 9.0ms | 16.8ms | 45ms / 24MB | 334.4ms（`import.items`） | 129.8MB | 1000ms / 192MB |

`import-mapping` 是唯一还带几十毫秒的冷命令：它要读暂存行、派生身份、算建议映射，3,000 行摊在服务端 `mapping` 端点里；客户端本身只有 13.7MB。

## 旧 Kotlin CLI 场景的处置

`budgets.json` 里 6 个 `cli.*` 场景已标 `client: "kotlin"`、`status: "retired"`，并把最近一次 installed-cli 门禁（PR run 48242494411）的实测写进 `history`。其中：

- `cli.help` → `cli.help`、`cli.cash-list` → `cli.ledger-pages`、`cli.import-items` → `cli.import-review` 有直接替代。
- `cli.cash-summary` / `cli.import-item` / `cli.import-processing` 暂无对应命令：在线优先后汇总与单条读取都走 `ledger pages` 分页投影，没有独立冷命令。删除 Kotlin CLI 时这三条一并从预算表移除。

## CI

`.github/workflows/client-operations-performance.yml` 的 `rust-cli` 作业起一个 SQLite 服务端，用 `cli-bench.py` 跑完 9 个冷进程场景，`gate` 作业要求全部落在预算内。场景与预算来自 `cli-scenarios.json`，历史 Kotlin CLI 数值留在 `budgets.json` 的 `history`。
