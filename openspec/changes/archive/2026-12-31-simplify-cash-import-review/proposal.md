## Why

核对页的重复入口与泛化提示让用户不知道要补哪一项。分摊、退款净额、文件重选和故障恢复在不同视图的行为也有差异。

## What Changes

让用户在只读预览看到实际缺项和一致金额，打开已保存的草稿直接补录，唯一合法子类型随选择预填。已保存的草稿随输入更新缺项，补齐时标明尚未保存。按同名账户开关处理多渠道选择。取消导入保留已生效的独立账户改动，移除撤销选项和相关反向写入。文件重选使用新内容，服务故障停止并保留安全原因，复用已有分页和恢复入口。处理明细中仅在原文件位置有依据时标出第几条 CSV 记录或 Excel 工作表的行号。仅为 Web 导入账户与草稿表单修复选择器收起后的键盘焦点和读屏问题。

## Capabilities

### Modified Capabilities

- `import/cash-import-session`。详见本变更的验收场景。
- `cash-ledger/cash-ledger-browser`。详见本变更的验收场景。
- `import/statement-import`。详见本变更的验收场景。
- `accounts/multi-currency-accounts`。统一导入退出与独立账户命令的边界。
- `shared/cross-platform-presentation`。统一导入退出与独立账户命令的边界。
- `import/local-import-pipeline`。统一导入退出与独立账户命令的边界。

## Impact

影响现金账单共享展示、在线调用和导入问题定位。不会主动修改已保存流水、放松转正式校验、改变关联条件或引入新的必经步骤。
