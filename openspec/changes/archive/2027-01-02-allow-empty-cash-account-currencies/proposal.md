## Why
账单可能没有可识别的币种。建户时填入猜测的币种会误导后续记账。
## What Changes
允许普通账户用空列表创建。保留名称、类型、权限、重复提交和已有币种校验。不改投资和 CLI 默认值。
## Capabilities
### Modified Capabilities
- `accounts/multi-currency-accounts` 普通账户初始币种可以为空
## Impact
普通账户创建接口和验证。空列表不授权任意币种记账。
