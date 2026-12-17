# 任务：稳定 Compose Web 浏览器用例

## 1. 思考

- [x] 复现与取证：`Compose Web E2E` 三次运行各倒一个不同用例（`compose-offline:41` 的 FAB、`compose-local-first-cash:128` 的面板、更早的其他分支是 `compose-access:209`、`compose-app-shell:476`），本地单独跑均通过，重跑恢复。
- [x] 根因：这些用例对 Compose Web 的 canvas 语义节点做「先解析、再操作」——`locator(...).click({ force: true })` 与 `(await locator.boundingBox())!`。语义 DOM 由框架在重绘、换页、动画时替换，节点在解析与操作之间被换掉，就会出现 `Element is not visible`、`boundingBox()` 返回 null，或键入过程中丢按键。运行越慢越容易命中，因此只在 CI 上偶发。
- [x] 套件里已有 `stableComposeBounds`／`clickStableComposeTarget` 正是为此而写，但只有部分文件使用；其余仍保留旧写法。
- [x] 分级：C 类。只改测试工具与用例写法，产品代码、接口、存储与文案不变。

## 2. 计划

- [x] 在 `compose-fixtures.ts` 增加 `composeTargetBounds`（滚动到可见后连续三次采样一致才返回坐标，不要求完全在视口内，保留原先强制点击能容忍的边界）与 `clickComposeTarget`（按稳定坐标点击）。
- [x] `typeIntoComposeInput` 写入后轮询校验值；不一致时重新聚焦、全选删除、按完整期望值补写一次，仍未通过才断言失败，避免把丢键当成产品缺陷。
- [x] 用例侧统一替换旧写法，包括改动之前就存在的同类用法。

## 3. 任务拆分

1. [x] `compose-fixtures.ts`：新增两个辅助函数；`typeIntoComposeInput` 增加校验与一次补写。
2. [x] 7 个用例文件替换 25 处 `boundingBox()!` 与 22 处 `click({ force: true })`。
3. [x] 记录根因与验证方式（下方第 4、5 阶段）。

## 4. 构建

- [x] `npx playwright test --list` 解析通过：12 个文件、84 项用例。
- [x] 两个曾倒过的文件连跑三轮：`compose-local-first-cash.e2e.ts` + `compose-offline.e2e.ts` `--repeat-each=3` → 30/30 通过（首次跑时暴露 `typeIntoComposeInput` 丢键，补写后稳定）。

## 5. 审查与验证

- [x] 全量浏览器套件本地跑一遍：82 项通过；2 项需要 `FT_TEST_POSTGRES_URL` 的用例因本地未配置该环境变量报 `Invalid URL`（CI 提供 PostgreSQL 服务，之前也是在这些 job 里运行）。单独补跑 `compose-local-import.e2e.ts` 带 PG 环境后 4 项通过、8 项按用例自身条件跳过。
- [x] 改动只涉及测试工具与用例写法，未改产品代码；`git diff --stat` 为 7 文件 +101/−53。
- [x] 已知边界：语义节点的替换机制在框架侧，辅助函数是「等稳定后再操作」的收敛做法；若将来出现新类型的稳定性问题（例如滚动惯性），仍需要在辅助函数里补充等待条件，而不是在用例里加 `waitForTimeout`。

## 6. 收尾

- [x] 归档为 `openspec/changes/archive/2026-12-16-stabilize-compose-e2e-timing`，按纯测试工具改动标 `skip_specs: true`；`openspec validate --all --strict` 42 项通过。
