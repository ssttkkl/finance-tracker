# 日常安装门禁预算迁移审查

旧数值取自 `c6f1acf3` 的 [budgets.json](../../../compose/client-operations/perf/budgets.json)。表内为映射行，同一操作的单份和跨来源分别计分。直接对应的旧安装项优先，共六项，含一个帮助工具和五项业务。其余普通项沿用同义共享目标原数，新窗从实际安装进程启动至退出，比较值仍需重新采 5+30，历史样本只作历史证据。所有 RSS 均为绝对峰值预算。

旧19专用准备、核对、确认的 15000、30000、60000 ms 只列出处，不作为千行预算。旧恢复控制 5000 ms / 256 MiB：独立工作区的一份3k导入、先启动真实确认，再从新进程恢复。普通 `import.resume` 的迁移仍为 3000 ms / 256 MiB。新版单份及同月跨源合计约千行的导入，使用独立的既有3k存量账本。

| 日常入口 | 旧 ID、窗口和阈值 | 迁移值 | 适用边界 |
|---|---|---|---|
| `--help` | `cli.help` · 安装整命令 5+30 · 300 ms / 96 MiB | 300 ms / 96 MiB | |
| `--version` | `cli.help` · 安装整命令 5+30 · 300 ms / 96 MiB | 300 ms / 96 MiB | 版本命令无旧项。用户批准借用旧帮助工具的整窗数值。 |
| `auth register` | `session.register` · 共享调用同进程 5+30 · 1500 ms / 128 MiB | 1500 ms / 128 MiB | |
| `auth login` | `session.login` · 共享调用同进程 5+30 · 1500 ms / 128 MiB | 1500 ms / 128 MiB | |
| `auth status` | `session.status` · 共享调用同进程 5+30 · 300 ms / 128 MiB | 300 ms / 128 MiB | |
| `auth logout` | `session.logout` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `workspace list` | `session.status` · 共享调用同进程 5+30 · 300 ms / 128 MiB | 300 ms / 128 MiB | |
| `workspace current` | `session.current` · 共享调用同进程 5+30 · 300 ms / 128 MiB | 300 ms / 128 MiB | |
| `workspace use ID` | `session.workspace-switch` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `workspace create` | `session.workspace-create` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `workspace rename` | `session.workspace-rename` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `workspace delete` | `session.workspace-delete` · 共享调用同进程 5+30 · 1500 ms / 128 MiB | 1500 ms / 128 MiB | |
| `workspace member list` | `session.members` · 共享调用同进程 5+30 · 300 ms / 128 MiB | 300 ms / 128 MiB | |
| `workspace member set-role USER_ID` | `session.member-role` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `workspace member remove USER_ID` | `session.member-remove` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `workspace invite create` | `session.invitation-create` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `workspace invite preview TOKEN` | `session.invitation-preview` · 共享调用同进程 5+30 · 300 ms / 128 MiB | 300 ms / 128 MiB | |
| `workspace invite accept TOKEN` | `session.invitation-accept` · 共享调用同进程 5+30 · 750 ms / 128 MiB | 750 ms / 128 MiB | |
| `account list` | `account.directory` · 共享调用同进程 5+30 · 250 ms / 128 MiB | 250 ms / 128 MiB | |
| `account show ACCOUNT_ID` | `account.detail` · 共享调用同进程 5+30 · 250 ms / 128 MiB | 250 ms / 128 MiB | |
| `account create` | `account.create` · 共享调用同进程 5+30 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | |
| `cash list` | `cli.cash-list` · 安装整命令 5+30 · 1000 ms / 192 MiB | 1000 ms / 192 MiB | 并列 `large.cash-first` · 旧组合单次 · 3000 ms / 256 MiB |
| `cash summary` | `cli.cash-summary` · 安装整命令 5+30 · 1000 ms / 192 MiB | 1000 ms / 192 MiB | 并列 `cash.summary` · 共享调用同进程 5+30 · 500 ms / 192 MiB |
| `cash show PROJECTION_ID` | `cash.evidence` · 共享调用同进程 5+30 · 150 ms / 192 MiB | 150 ms / 192 MiB | |
| `cash record TRANSACTION_ID` | `cash.detail` · 共享调用同进程 5+30 · 150 ms / 192 MiB | 150 ms / 192 MiB | |
| `cash add` | `cash.add` · 共享调用同进程 5+30 · 1500 ms / 192 MiB | 1500 ms / 192 MiB | |
| `cash transfer` | `cash.transfer` · 共享调用同进程 5+30 · 1500 ms / 192 MiB | 1500 ms / 192 MiB | |
| `cash pending` | `cash.pending` · 共享调用同进程 5+30 · 500 ms / 192 MiB | 500 ms / 192 MiB | |
| `cash resume OPERATION_ID` | `cash.resume` · 共享调用同进程 5+30 · 1500 ms / 192 MiB | 1500 ms / 192 MiB | 并列 `cash.maintenance-resume` · 共享调用同进程 5+30 · 1500 ms / 192 MiB |
| `cash commit PLAN` | `cash.maintenance-confirm` · 共享调用同进程 5+30 · 1500 ms / 192 MiB | 1500 ms / 192 MiB | |
| `cash edit --input FILE` | `cash.maintenance-preview` · 共享调用同进程 5+30 · 1500 ms / 192 MiB | 1500 ms / 192 MiB | |
| `cash plan PLAN` | `cash.maintenance-plan` · 共享调用同进程 5+30 · 500 ms / 192 MiB | 500 ms / 192 MiB | |
| `cash candidates TRANSACTION_ID` | `cash.association-candidates` · 共享调用同进程 5+30 · 500 ms / 192 MiB | 500 ms / 192 MiB | |
| `cash delete ID...` | `category.cash-delete-impact` · 共享调用同进程 5+30 · 1500 ms / 128 MiB | 1500 ms / 128 MiB | |
| `cash delete ID... --confirm` | `category.batch-delete` · 共享调用同进程 5+30 · 2000 ms / 128 MiB | 2000 ms / 128 MiB | |
| `cash categorize ID...` | `category.batch-classify` · 共享调用同进程 5+30 · 2000 ms / 128 MiB | 2000 ms / 128 MiB | |
| `category list` | `category.directory` · 共享调用同进程 5+30 · 300 ms / 128 MiB | 300 ms / 128 MiB | |
| `category create` | `category.create` · 共享调用同进程 5+30 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | |
| `category edit ID` | `category.edit` · 共享调用同进程 5+30 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | |
| `category reorder ID` | `category.reorder` · 共享调用同进程 5+30 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | |
| `category impact ID` | `category.delete-impact` · 共享调用同进程 5+30 · 1500 ms / 128 MiB | 1500 ms / 128 MiB | |
| `category delete ID` | `category.delete` · 共享调用同进程 5+30 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | |
| `import batches` | `import.batches` · 共享调用同进程 5+30 · 300 ms / 128 MiB | 300 ms / 128 MiB | |
| `import prepare FILE...（单份和跨来源）` | `import.prepare` · 共享调用同进程 5+30 · 5000 ms / 256 MiB | 5000 ms / 256 MiB | 并列 `large.prepare` · 旧组合单次 · 15000 ms / 256 MiB |
| `import file add BATCH FILE...` | `import.add-file` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | |
| `import file replace BATCH FILE_REF FILE` | `import.replace-file` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | |
| `import file remove BATCH FILE_REF` | `import.remove-file` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | |
| `import map BATCH` | `import.map-accounts` · 共享调用同进程 5+30 · 1000 ms / 256 MiB | 1000 ms / 256 MiB | |
| `import review BATCH（单份和跨来源）` | `import.review` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | 并列 `large.review` · 旧组合单次 · 30000 ms / 512 MiB |
| `import review BATCH --choices FILE`（跨源歧义改选） | `import.review` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | 使用第一次核对实际展示的引用，核选中和未选来源、金额、币种、预览及明细。 |
| `import items BATCH` | `cli.import-items` · 安装整命令 5+30 · 1000 ms / 192 MiB | 1000 ms / 192 MiB | 并列 `import.items` · 共享调用同进程 5+30 · 250 ms / 128 MiB |
| `import item BATCH --id ID` | `cli.import-item` · 安装整命令 5+30 · 1000 ms / 192 MiB | 1000 ms / 192 MiB | 并列 `import.item` · 共享调用同进程 5+30 · 250 ms / 128 MiB |
| `import processing BATCH` | `cli.import-processing` · 安装整命令 5+30 · 1000 ms / 192 MiB | 1000 ms / 192 MiB | 并列 `import.processing` · 共享调用同进程 5+30 · 250 ms / 128 MiB |
| `import confirm BATCH（单份和跨来源）` | `import.confirm` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | 并列 `large.confirm` · 旧组合单次 · 60000 ms / 512 MiB |
| `import status BATCH` | `large.confirmation-status` · 旧组合单次 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | 旧场景为独立 3k 后台受理控制，量单次状态命令。迁移到日常 5+30 p95。 |
| `import cancel-confirmation BATCH` | `large.cancel-confirmation` · 旧组合单次 · 3000 ms / 128 MiB | 3000 ms / 128 MiB | 原场景计至取消终态。本场景计实际安装命令至收到持久取消请求的回执。另断言最终取消、无原键收据、账本版本不变。 |
| `import result BATCH` | `import.result` · 共享调用同进程 5+30 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | 并列 `large.result` · 旧组合单次 · 1000 ms / 128 MiB |
| `import resume BATCH` | `import.resume` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | 并列 `large.resume` · 旧组合单次 · 5000 ms / 256 MiB |
| `import account create BATCH` | `import.create-account` · 共享调用同进程 5+30 · 2000 ms / 256 MiB | 2000 ms / 256 MiB | |
| `import account currencies BATCH` | `import.extend-account` · 共享调用同进程 5+30 · 2000 ms / 256 MiB | 2000 ms / 256 MiB | 并列 `account.currencies-noop` · 共享调用同进程 5+30 · 100 ms / 128 MiB |
| `import account undo BATCH` | `import.undo-account` · 共享调用同进程 5+30 · 2000 ms / 256 MiB | 2000 ms / 256 MiB | |
| `import cancel BATCH` | `import.cancel` · 共享调用同进程 5+30 · 2000 ms / 256 MiB | 2000 ms / 256 MiB | |
| `cash list（无本地缓存首开）` | `large.cash-first` · 旧组合单次 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | 旧组合是已导入19后的账本首次安装命令，日常负载改3k。 |
| `cash list（换版刷新）` | `large.cash-refresh` · 旧组合单次 · 3000 ms / 256 MiB | 3000 ms / 256 MiB | 旧组合是已导入19后的账本新增一个账户，日常负载改3k。 |
| `cash list（同版在线）` | `large.cash-online` · 旧组合单次 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | 旧组合已同步大账本 1000 ms / 128 MiB，与普通已安装 1000 ms / 192 MiB 并列。 |
| `cash list（断网）` | `large.cash-offline` · 旧组合单次 · 1000 ms / 128 MiB | 1000 ms / 128 MiB | 旧组合是已同步大账本的离线读。 |
| `import confirm --no-wait` | `large.confirm-no-wait` · 旧组合单次 · 8000 ms / 256 MiB | 8000 ms / 256 MiB | 旧 3k 独立控制计至持久受理，迁移到日常 5+30 p95。 |
| `cash list --cursor` | `cash.next-page` · 共享调用同进程 5+30 · 150 ms / 192 MiB | 150 ms / 192 MiB |  需按真实 CLI 完整入口重测。 |
| `cash list --start-index --ledger-seq` | `cash.locate` · 共享调用同进程 5+30 · 300 ms / 192 MiB | 300 ms / 192 MiB |  需按真实 CLI 完整入口重测。 |
| `cash list（带筛选）` | `cash.filter` · 共享调用同进程 5+30 · 500 ms / 192 MiB | 500 ms / 192 MiB |  需按真实 CLI 完整入口重测。 |
| `import confirm（同结论冲突重算）` | `import.rebase` · 共享调用同进程 5+30 · 3000 ms / 256 MiB | 3000 ms / 256 MiB |  需按真实 CLI 完整入口重测。 |
| `import cancel（保留已用账户）` | `import.cancel-keep-accounts` · 共享调用同进程 5+30 · 2000 ms / 256 MiB | 2000 ms / 256 MiB |  需按真实 CLI 完整入口重测。 |
| `import account currencies（已支持币种）` | `account.currencies-noop` · 共享调用同进程 5+30 · 100 ms / 128 MiB | 待核 |  旧值来自共享普通账户操作，需核实际导入分支。 |

## Compose 代表性



| 用户任务 | 确认共用 | CLI 场景能代表什么 | 仍缺的最小诊断 |
|---|---|---|---|
| 收支默认首页和月汇总 | 相同权威事实及端侧投影规则、排序、金额、月汇总合同 | 默认 ft 列表走 NodeHost 的已认证派生页和增量发布。其冷、同代在线、刷新、断网是安装包真实体验 | Compose 的 LedgerSessionCacheOwner.page 走 LocalCashLedgerOwner 并持有同代 LocalCashLedgerReader，Web 则走同会话 Worker。需要同一 3k 权威版本测冷页→同代重复→换版，测宿主持有峰及保留状态 |
| 收支筛选及翻页 | CLI 非默认筛选、游标及位置分支经过 CashLedgerOperations 和 LocalCashLedgerQuery；共享端 Reader 同样使用同一个 CashLedgerOperations 和 LocalCashLedgerQuery，沿权威快照、筛选、页序和精确月汇总 | 用真实混合筛选、同一版本的游标和位置参数验证共同计算与排序，覆盖默认 Node 快捷路径绕过的工作 | Compose 同一 owner 连续两个游标和一次筛选变化，复用同一索引。另测 Web worker 编解码、缓存和换版失效。CLI 每命令新进程只代表索引重建及共享规则 |
| 冷核对与翻项 | 两端都用相同规则从捕获和账本计算计划、选择及分录 | CLI ImportCommands.reviewForOutput 调 ClientCashImportOperations.reviewWithinWorkspace 的 captureDisplay=true，渲染时取 workspaceId、plan、baseLedgerSeq，产出后关闭工作区。现有 CashImportRecoveryEntryParityTest 比较完整客户端核对和 output 入口的 plan，并验证关闭失败回滚、后续 items 等价 | Native openLocalCashImportPreview 保留核对对象供多次详情、改选择和确认调用；Wasm openCachedPreview 有跨 Worker 捕获/快照输入并保留句柄。用同一 3k 加同一千行批次，比较完整核对→查询详情→改选择→重新核对→确认准备；分别计保留前后窗口 |
| 导入选择账户 | 稳定账户 ID、资格、币种及 revision 为共用业务语义 | ft import map/review 用已选账户核查修订并重算核对。ft account list 代表目录结果。ft account show 是账户余额详情 | Compose ImportAccountViewModel 的 selectionAccount 经 LedgerSessionImports 到已有 owner 的 LocalCashLedgerOwner.importSelectionAccount，再结合会话角色。单次点选不执行全批重算；CLI 没有同义独立命令。最小诊断为同一个预热 owner 的多账户点选、失权／账户换版，再提交相同映射比对结果 |
| 身份、工作区和写入 | 服务端鉴权、写入、幂等与回滚合同共用 | 安装命令能检验完整网络与持久结果 | 活动页面跨请求会话 fence、旧请求晚回、资源关闭后拒绝、线程/Worker 交接维持宿主功能及诊断覆盖 |

结论：共享财务工作可由真实 CLI 的非默认查询及全核对覆盖一部分。单用安装门禁不能证明 Compose 的持续持有、增量 UI 调度、浏览器 Worker 或独立账户选择性能。补测建议作为共享诊断，尚无新增正式数值。规约中的正式计分仅描述安装命令证据。


安装场景必须用 3,000 笔账本中有结果的非默认筛选，使用真实返回 cursor 连续翻页。跨源核对须实际调整一项歧义并再次核对，验证候选与选择结果。共享对照用同一权威版本及导入材料，单列首次调用和同一 owner 后续调用、工作量及结果。共享入口或 Worker 数字不作为整机 Compose UI 样本。

同一套真实 3,000 笔快照中，原生共享 owner 在 JVM 的首个筛选与同 owner 游标续页已核对完整等价。实测窗口、构建限制和余项见 [任务证据](tasks.md#当前日常安装门禁)。
