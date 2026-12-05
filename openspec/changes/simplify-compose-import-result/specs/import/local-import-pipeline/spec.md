## ADDED Requirements

### Requirement: Compose 导入结果优先展示常见计数

Compose 展示本次已核实的导入统计时 MUST 显示新增收支记录、更新收支记录和已存在且未重复导入的数量。保存为草稿、补全并保存草稿及未导入记录，应在主计数下方按各自实际发生情况提示。

#### Scenario: 一般结果与零计数

- **WHEN** Compose 显示一次导入的统计
- **THEN** 新增、更新、已存在的计数 MUST 按固定顺序使用相同的主数字样式
- **AND** 任一主计数为零时 MUST 显示短横线

#### Scenario: 导入含其他结果

- **WHEN** 本次导入统计中，保存为草稿、补全并保存草稿或未导入的记录数量大于零
- **THEN** Compose MUST 在主计数下方显示相应提示卡和数量
- **AND** 数量为零的类别 MUST 省略
