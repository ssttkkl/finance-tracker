## Why
收据限定的待确认入口关闭后无法再次进入，且演示账本无法读取。用户希望所有核对都能从账本重新进入，并完成复评清单剩余的次要界面优化。

## What Changes
导入结果只返回账本，成功恢复默认列表，取消与失败保留现场。覆盖路线 34–39、41–51、59–62。仅切换新建类型不询问，离线助手允许尝试发送并保留输入。不改入账规则、权限、线上助手能力或投资功能。

## Capabilities
### Modified Capabilities
- `cash-ledger/cash-ledger-browser` 导入返回、筛选和详情表单
- `cash-ledger/cash-category-management` 分类菜单和编辑
- `workspace/workspace-management` 工作区与邀请
- `shared/ledger-assistant` 侧栏与离线反馈

## Impact
共享 Compose 和演示数据、浏览器回归及功能地图。收据查询仍用于结果计数和恢复。

补充验收：打开导入后完整覆盖左侧导航，改变窗口尺寸后保持当前步骤，关闭后恢复导航。
