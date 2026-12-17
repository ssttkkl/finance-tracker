## Why

`Compose Web E2E` 这条流水线长期偶发单点失败：同一次运行里只有一个用例倒，换一次运行倒的又是另一个。最近两次分别是 `compose-offline` 的 FAB 点击（`Element is not visible`）和 `compose-local-first-cash` 的面板位置断言（`boundingBox()` 为 null），本地单独跑都通过，重跑 CI 也恢复。用「重跑一下」收尾会掩盖真实风险：读的人无法区分是一次偶发还是新引入的回归。

## What Changes

- 统一 Compose canvas 目标的读取与点击方式：先在目标可见并稳定后取坐标，再用鼠标坐标点击，不再对语义节点做 `click({ force: true })` 或直接 `boundingBox()!`。
- 输入辅助函数在写入后校验值，发现按键丢失时重新聚焦并按完整期望值补写一次再断言。
- 覆盖范围是 `compose/qa/web` 全部浏览器用例，包括本次改动之前就存在的同类写法。

## Capabilities

无行为变化：只调整浏览器测试的等待与定位方式，产品代码不变。

## Impact

- `compose/qa/web/tests/compose-fixtures.ts` 新增 `composeTargetBounds`、`clickComposeTarget`，并为 `typeIntoComposeInput` 增加写入校验与补写。
- 7 个用例文件把 25 处 `boundingBox()!` 与 22 处 `click({ force: true })` 改为调用上述辅助函数。
