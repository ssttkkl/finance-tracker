## Why
账本 P1 清单中，填写错误、相似流水、导入去向和管理目录都可能使用户在提交前无法核对结果。

## What Changes
逐项处理 6–33 的可发现性、输入和定位问题。保留分类列表末行唯一新建入口，手机管理目录改用底部弹层。仅展示可核实的渠道和金额。

## Capabilities
### New Capabilities
无。
### Modified Capabilities
- `cash-ledger/transaction-relations` 详情建议、查找和关联确认
- `workspace/workspace-management` 管理目录和角色提示
- `cash-ledger/cash-category-management` 名称纠错及树序
- `cash-ledger/cash-ledger-browser` 记账、筛选、关联、导入
- `authentication/user-workspace-access` 键盘及错误反馈

- `import/statement-import` 来源币种与计划分组查询
- `import/cash-import-session` 核对列表与合计

## Impact
共享 Compose、演示仓库、浏览器回归和功能地图。A 类，涉及跨端弹层、键盘与多个提交流程。保留持久化、计账、导入范围及权限合同。

记账与转账的金额和币种默认同行，空间不足时币种换行。
