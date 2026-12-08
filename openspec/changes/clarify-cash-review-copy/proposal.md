## Why

「核对」在账本、导入和助手中被用于不同动作。界面需要用更具体的名称说明用户能查看、补充、预览或确认什么。

## What Changes

- 导入的第三步称为「预览」，更新预览失效、重新生成和待处理提示。
- 收支详情使用「补充信息」「查看建议」及「关联预览」，账本用「账单有变动」「疑似重复」及「待处理」描述具体状态。
- 账本助手的记账卡标题采用「支出确认」「收入确认」「转账确认」及备用标题「收支确认」。
- 保留助手输入区「AI 可能会出错，请核对重要账目信息。」和已定稿的保存结果未知提示。现有步骤、动作、权限和业务结果沿用。

## Capabilities

### Modified Capabilities

- `import/cash-import-session` · 导入步骤及预览列表用语。
- `cash-ledger/cash-ledger-browser` · 待处理状态和原因标题。
- `cash-ledger/transaction-relations` · 关联建议入口用语。
- `shared/ledger-assistant` · 记账确认卡标题及现有提示文案。

## Impact

涉及默认中文、简体中文 Compose 资源，以及共享业务与服务端提供的中文错误提示。Web、Android 和 iOS 使用同一套文案；HTTP 状态码、错误码及字段结构保持兼容。
