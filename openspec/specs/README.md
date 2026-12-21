# 业务能力规格导航

这里是当前行为的唯一规格事实源。先按用户任务选择业务模块，再进入子能力；本索引只负责定位，不重复定义需求。

[当前实现边界与待定差异](baseline.md)列出尚未接入、仅在工作树中出现及需决定的行为。调整产品前，先核对相关模块的适用范围。

## 按业务模块查找

| 业务模块 | 当前主规格 | 常见需求入口 |
|----------|------------|--------------|
| [现金账本](cash-ledger/README.md) | 5 | 收支浏览、流水类型、分类、转账与退款关系 |
| [导入](import/README.md) | 6 | 账单解析、账户映射、导入预览、确认与连接器同步 |
| [投资](investment/README.md) | 3 | 投资事件、持仓估值、银证转账 |
| [账户](accounts/README.md) | 1 | 账户生命周期、支持币种、分币种余额 |
| [工作区](workspace/README.md) | 3 | 工作区进入、切换、成员与邀请管理、删除 |
| [认证](authentication/README.md) | 1 | 登录、认证会话、访问角色、成员邀请 |
| [共享规则](shared/README.md) | 15 | 账本记录、共享客户端操作、账本 CLI、时间、数据库、跨端合同、设计系统、Compose 演示模式与部署 |

## 定位与维护约定

- 主规格路径为 `openspec/specs/<module>/<capability>/spec.md`，完整能力 ID 是 `<module>/<capability>`。目录使用英文，导航使用中文。
- 未完成变更的 delta 使用相同相对路径：`openspec/changes/<change>/specs/<module>/<capability>/spec.md`；proposal 中的能力 ID 也必须一致。
- 查询示例：`openspec show cash-ledger/cash-ledger-browser`。校验使用 `openspec validate --all --strict`。
- 新需求先检查对应模块及相关能力；只有缺少独立能力时才新增子目录，并更新本索引与模块导航。
- 跨模块合同只有一个主归属，其他模块使用链接；投资账单导入和连接器同步归入导入，银证转账归入投资，认证与工作区访问的现有混合规格整份归入认证。
- 目录调整不改变规格语义，也不代表未完成变更已实现。主规格继续只描述当前行为。
- 历史归档与 `legacy/` 保持原样；旧路径通过 [迁移对照](../MIGRATION.md) 查找。

## 设计资源

页面结构与样式以 Compose 实现为准，业务行为与验收写入对应规格；`design/` 下的 `.pen` 仅保留为历史参考，不是当前设计产物或事实源。[共享 token 资源](shared/design-system/README.md) 保留现有代码生成输入，不计作新增主规格。
