## Why

支付宝将网商银行转出和芝麻免押都标为不计收支。导入时前者方向错误，两者均因缺类型成为草稿。

## What Changes

按用户确认的类型识别这两种交易。验收要求资金账户方向正确、免押零元正式入账、保留原文、无关行处理不变。已有指定草稿用现有编辑功能单独处理，无批量迁移或部署。

## Capabilities

### Modified Capabilities

- `import/statement-import` 支付宝不计收支流水识别。

## Impact

Rust 解析器及回归测试。CLI 和三端共享服务结果，不更改存储、接口或界面。
