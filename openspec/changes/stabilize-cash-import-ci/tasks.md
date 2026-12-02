## 1. 思考

- [x] 1.1 读取异步导入确认主规格、`CashImportConfirmationService`／`CashImportConfirmationRepository`、`CashImportHttpTestSupport` 及失败的 Web E2E；按 C 类归为既有合同的 CI 时序修复，不改导入语义、API、存储或 UI。
- [x] 1.2 复现边界：目标后端用例在本机通过（`BUILD SUCCESSFUL in 3s`），CI 在 15 秒等待内未收到 `rejected` 终态；终态写入使用 `busy_timeout=0`，失败后仍占用 30 秒租约。E2E 在 CI 偶发停在文件步骤，本机 5 次重复通过；同文件上一轮 CI 的补币种用例也在同一跳转失败。

## 2. 计划

- [x] 2.1 建立轻量 change；修复边界限定为终态落库的瞬时争锁恢复、测试等待窗口和 E2E 步骤跳转辅助。性能预算、测量方法和安装 CLI 场景保持不动；不新增主规格或设计合同。

## 3. 任务拆分

- [x] 3.1 后端：终态记录有界重试，重试失败时释放租约；等待窗口覆盖 30 秒租约恢复；保留终态、收据和幂等断言。
- [x] 3.2 Web E2E：以账户步骤真实渲染作为跳转成功条件，最多重试三次点击；保留原账户、写集和恢复断言。

## 4. 构建

- [x] 4.1 `[sqlite]` 与参数化后端合同测试：终态统一走 `settle`，重试仍失败时 `backOff` 到当前时刻；测试等待窗口 15 秒改为 45 秒。
- [x] 4.2 `compose-local-import.e2e.ts` 新增 `openImportAccountStep`，用于新建账户重试与补币种撤销两个用例。

## 5. 审查

- [x] 5a 范围复核：改动仅涉 `CashImportConfirmationService.kt`、`CashImportHttpTestSupport.kt` 和 `compose-local-import.e2e.ts`；未改性能工作流、预算、产品 UI、API、数据模型或财务规则。终态重试不改变 `rejected`／`cancelled`／回执语义，非 `storage.busy` 失败仍原样抛出。
- [x] 5b 代码库防劣化：后端为内部终态落库时序，Web 改动为 E2E 辅助；不产生契约或 UI 变更，`$codebase-degradation-review` 不适用。

## 6. 测试与 QA

- [x] 6.1 后端：`./gradlew :backend:test --tests "*CashImportWriteSetHttpTest*" --no-configuration-cache`，`BUILD SUCCESSFUL in 30s`；完整 `./gradlew :backend:test --no-configuration-cache` 通过，`BUILD SUCCESSFUL in 2m16s`（包含 sqlite 参数化用例；未配置 PostgreSQL 时按现有约定跳过）。
- [x] 6.2 后端质量门禁：`./gradlew :backend:ktlintCheck :backend:detekt --no-configuration-cache`，`BUILD SUCCESSFUL in 5s`。
- [x] 6.3 Web E2E：本地真实后端与当前 Web 构建，`新建账户重试沿用原保存` 单跑 1 次及 `--repeat-each=5` 共 6 次通过；`导入补币种后按原修订撤销账户改动` `--repeat-each=3` 共 3 次通过；每轮约 7 秒，无控制台或失败请求断言回归。
- [x] 6.4 远端 PR #126 非性能必需检查在 `9f12481fb` 通过：Backend (Kotlin)、Compose Web E2E（70 passed／5 skipped，目标两用例分别 9.9s／8.5s 通过）、Compose client、Compose shared and native checks、Build and verify ft npm package、Validate the daily CLI inventory。性能检查按用户决定保持不处理；`Installed CLI` 当轮另有 Maven Central 429 与 p95／RSS 超限，均属性能门禁范围。
- [x] 6.5 `openspec validate --all --strict` 36/36 通过，`git diff --check` 通过。

## 7. 发布

- [x] 7.1 已提交并推送代码修复 `9f12481fb`；PR #126 非性能检查通过，未合并、未部署。本 tasks 记录更新为同范围文档收尾。
- [x] 7.2 用户决策反思：本次用户明确要求只修 performance 以外失败。该取舍是本次交付边界，不构成新的通用规则；无可沉淀的 spec 或规范修改。

当前基线：分支 `money-hedgehog`，已核验代码提交 `9f12481fb`，比较基线 `origin/main=5e847a7e15053ced533127bf4e317aea1d174729`。本机为 Darwin，后端目标用例、完整后端回归与 E2E 证据于 2026-12-02 记录；远端非性能检查结果取自同一提交的 GitHub Actions 运行。性能门禁的预算和测量方法未在本次改动范围内。
