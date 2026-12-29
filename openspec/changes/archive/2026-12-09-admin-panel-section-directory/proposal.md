## Why

系统配置面板 `/admin` 目前是单列长页：宽屏下没有工作区管理页那套右侧分组目录，用户想跳到「高级」只能滚动。两块内容、每块五个以上字段，滚动定位成本已经能感知。

## What Changes

- 面板在非紧凑屏提供右侧分组目录：一级「账本助手」，二级「连接」「高级」；点击跳转到对应分块，滚动时目录高亮当前分块。
- 为实现这一点，把工作区管理页的滚动区与目录抽屉抽成共享的 `SettingsDirectoryLayout`，两处共用一份实现；工作区管理的行为、测试标记与外观保持不变。
- 面板不再在「连接」与「高级」之间画分隔线：分隔线改为只出现在一级分类之间，与工作区管理一致。
- 非目标：紧凑屏下不为面板增加目录抽屉与顶栏目录按钮（两块内容滚动成本低），不改配置读写、协议与接口。

## Capabilities

### Modified Capabilities

- `shared/system-configuration` 增加「面板沿用管理页骨架与分组目录」的要求。

## Impact

- 前端共享层：新增 `presentation/SettingsDirectoryLayout.kt`；`presentation/ManagementLayout.kt` 改为委托；`presentation/AdminSystemConfigScreen.kt` 接入。
- Web、Android、iOS 共用同一实现；仅 Web 有该入口。
