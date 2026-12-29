# 现金账单导入接口与恢复

Compose 与 `ft` 都把原文件交给当前工作区的 Rust 服务。CSV、XLSX、PDF、旧 XLS 均需上传。服务端暂存解析结果、逐行原文、摘要和继续处理所需的选择及版本，默认 30 分钟，不在暂存中保留上传文件或密码。已保存流水的来源原文和收据不随暂存过期。

以下路径相对 `/api/v1/cash-import/`。实际操作使用应用或 [ft](../../../../skills/finance-tracker/SKILL.md#导入现金账单)，不要手工组装财务写入请求。

| 操作 | Compose | CLI |
|---|---|---|
| 上传和选择来源 | `files`、`context` | `ft import prepare FILE...` |
| 按组选择账户 | 使用本次来源分组 | `ft import preview --preparation-id ID --map s1=12 --map s2=34` |
| 预览、查看逐行结果 | `plans`、`plans/items`、`plans/processing` | `ft import review BATCH_ID`、`ft import processing BATCH_ID` |
| 返回改选账户 | 重新生成预览 | `ft import preview --batch-id BATCH_ID --map s2=56` |
| 确认 | `plans/confirm` | `ft import confirm BATCH_ID --idempotency-key KEY` |
| 查询结果 | `plans/resolve`、`receipt`、`results` | `ft import status BATCH_ID` |

预览排队时等待服务端执行，CLI 自动等待。确认使用本次预览，不接受新的账户或版本。账本版本发生变化时重新预览。账户创建和补币种单独生效，确认前退出时按实际资格处理撤销。

确认后若连接中断，Compose 使用保存的原操作查询结果。仅在服务端允许时重试原请求。CLI 必须保留批次 ID 和操作键，在有效期内使用同一批次及原键恢复。缺少原参数或批次过期时先查证入账结果，不能再次执行 `import run`。成功后按收据和实际明细报告，翻页不会产生新入账。更多说明见[导入流程](../../../../docs/import/cash-import-flow.md)。
