# 导入、关系与同步流程

## 现金账单导入

上传账单 → 选择账户 → 预览即将保存的流水 → 确认 → 查看收据和待处理收支。

Compose 和 CLI 都把 CSV、XLSX、PDF 和旧 XLS 交给 Rust 服务解析。暂存只保留解析结果、逐行原文、摘要和处理所需的选择及版本，不保留原文件和密码。确认前可以退出，确认后等待结果。若连接中断，按原操作查询。账户创建和币种变更独立生效。

[现金账单导入流程](cash-import-flow.md)说明预览、确认、失败恢复和数据存储。[功能地图](feature-map.md)列出各端覆盖和限制。

## 投资账单导入

投资账单使用独立的 [`import/investment-statement-import`](../../openspec/specs/import/investment-statement-import/spec.md) 能力和证券事件模型。它与现金账单的解析结果、账户映射和提交语义分开处理，不进入现金账单批次。

## 连接器同步

连接器同步由受权限控制的后端操作触发。交易所和 Polymarket 凭据从后端受控配置读取，不交给客户端。同步将数据映射为正式投资事件；事件写入与增量游标更新保持同一事务语义。provider 范围和失败处理见 [`import/investment-connector-sync`](../../openspec/specs/import/investment-connector-sync/spec.md)。

## 来源内容与运行配置

`source_payload` 保存单条业务行的原始字段和值，不以整份账单或来源路径代替；金额、数量与成本在账务边界使用精确十进制。现金账单、证券账单和连接器同步各自遵循所属领域合同，不将一类来源的兼容行为推及其他来源。

临时存储、TTL、清扫、权限和发布限制见 [现金导入临时存储配置](cash-import-r2-staging.md)。
