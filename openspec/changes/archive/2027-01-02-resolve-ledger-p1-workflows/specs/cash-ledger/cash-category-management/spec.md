## ADDED Requirements

### Requirement: 分类名称错误和树序

分类名错误 MUST 紧靠名称，子分类 MUST 跟随父级。

#### Scenario: 在演示中移动分类后搜索上级路径

- **WHEN** 在演示中移动分类后搜索上级路径
- **THEN** MUST 按当前上级显示子项并保留同级顺序
