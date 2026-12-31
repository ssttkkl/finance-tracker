## ADDED Requirements

### Requirement: 输入校验只在对应字段处出现一次

表单校验错误 MUST 只在导致错误的输入框下方显示。MUST NOT 在表单顶部重复同一句字段级错误，也 MUST NOT 追加汇总全部字段错误的额外行。只有无法归属到任何输入框的提交错误才使用表单级提示。缺少必填金额 MUST 提示需要输入金额，MUST NOT 用格式错误描述空值。

#### Scenario: 空金额提交

- **WHEN** 使用者在记一笔中未填写金额即保存
- **THEN** 金额输入框下方 MUST 显示一次「请输入金额」
- **AND** 表单顶部 MUST NOT 出现同一句错误或聚合错误行

### Requirement: 控件形状与强调色沿用 Material 3 主题

按钮、悬浮按钮、分段控件与开关 MUST 使用 `FinanceTheme` 提供的 Material 3 形状与颜色角色，调用点 MUST NOT 为追求统一外观写死圆角或另起强调色。同一操作在不同状态下 MUST 保持相同强调等级。

#### Scenario: 登录主操作与其余页面一致

- **WHEN** 使用者打开登录页查看主按钮
- **THEN** 主按钮 MUST 使用与保存、下一步等主操作相同的 Material 3 形状
- **AND** 分段控件选中态 MUST 使用与品牌强调色同族的角色色
