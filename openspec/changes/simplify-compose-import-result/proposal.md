## Why

导入结果同时放大六类计数，常见结果容易被不适用的零值淹没。用户需要先看到新增、更新和已存在的数量，再了解本批实际发生的其他情况。

## What Changes

- 固定用现有大数字样式展示新增收支记录、更新收支记录和已存在的记录。零显示为短横线。
- 保存为草稿、补全并保存草稿和未导入的账单记录在计数大于零时，于下方使用与流水详情一致的提示卡。

## Capabilities

### Modified Capabilities

- `import/local-import-pipeline`：定义 Compose 导入结果的计数层级和空值显示。

## Impact

Compose Web、Android、iOS 使用同一布局。收据、结果统计、异常状态和后续操作沿用现有合同。回退共享结果面板即可恢复原排列。
