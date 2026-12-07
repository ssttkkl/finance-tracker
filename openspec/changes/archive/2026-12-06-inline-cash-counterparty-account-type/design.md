## 展示

在现有对方账户的标签值行内，将记录类型作为值的括注。删除当前流水与关联流水原有的独立“账号信息”行。复用既有标签和值的排版与主题文字角色，窄屏允许括注随值自然换行。已有记录类型沿同一套本地化词条显示。

## 边界与跨端

Web、Android 和 iOS 共用 Compose 详情、表单及资源。共享呈现从既有账户值与类型生成括注，账号表示不做剪裁、脱敏或恢复。缺少账号时无对方账户行；账号存在而无已知类型时只显示账号。确认页的独立差异标签同表单改名。导入预计详情原有摘要及账单原文保留现有结构。无需迁移及额外依赖，回退对应代码与资源即可恢复原呈现。

## 记一笔的类型选择

表单顶部用一组必选的 Material 3 Connected button group 替代“普通记账／转账”和“支出／收入”两组筛选式选项。按支出、收入、内部转账在同一行等宽铺满表单，沿用 Connected button group 的默认间距与首、中、末按钮形状。Compose Material 3 1.12.0-alpha03 复用官方示例的 `ButtonGroupDefaults` 与 ToggleButton 组合，以等权重 Row 分配宽度。采用单选组语义和主题色，文案需要换行时整组随内容增高，三项仍保持同高。Web 的现有无障碍桥同步三项的单选角色、选中和禁用状态。方向键在组内移动焦点，空格或回车选中；左右方向跟随界面布局方向。

选中状态从原草稿模式及普通流水类型派生。支出与收入继续共用普通草稿，内部转账使用原双端草稿；切换类型只更新现有草稿状态。恢复保存时保持原选项和锁定条件。无新增数据字段、依赖或接口。

Material 3 阅读依据为 [Button groups 概览](https://m3.material.io/components/button-groups/overview)、[规格](https://m3.material.io/components/button-groups/specs)、[无障碍](https://m3.material.io/components/button-groups/accessibility)、[AndroidX Compose 单选示例](https://developer.android.com/reference/kotlin/androidx/compose/material3/ButtonGroup.composable)、[Typography](https://m3.material.io/styles/typography/overview)、[Style guide](https://m3.material.io/foundations/content-design/style-guide/ux-writing-best-practices) 与 [Start building with Material 3 Expressive](https://m3.material.io/blog/building-with-m3-expressive)。

## 可选字段

支出和收入沿用同一表单，在收支分类、备注、交易对方和对方账户的标题后附本地化“（可选）”。账号记录类型随对方账户填写，属于条件必填。内部转账的备注标题带“（可选）”；转入金额只在两端币种不同时出现，出现时必须填写。标记只在新建表单的既有字段标签中显示，验证与写入继续复用现有规则。

## 账本面板与工具栏

记账、流水详情及编辑面板从应用根层呈现。Compact 面板覆盖整窗，Regular／Wide 继续使用分离式右侧面板，背景遮罩覆盖账本顶部工具栏。Web 复用应用已有根弹层宿主，使面板不受账本正文布局约束；Android 和 iOS 沿用原生 Dialog。关闭、放弃确认与返回账本继续使用原流程。

面板层级沿用 [Material 3 Full-screen dialog](https://m3.material.io/components/dialogs/specs) 与 [Modal side sheet](https://m3.material.io/components/side-sheets/specs) 的容器和遮罩。仅调整页面层级，保留既有面板留白、滚动和操作区。

## 金额、币种及发生时间

“记一笔”各币种字段使用 112 dp 列宽，取自原窄屏金额行的币种宽度。金额使用剩余宽度，同币种转账的转入币种与转出币种对齐。

发生时间显示为一个输入字段，保留选择入口。选择器左下角的“现在”将本次选择更新为点击时的本地日期和时间；取消及确定沿用同一流程。打开后同一选择器包含 Material 3 DatePicker 与 24 小时 TimeInput，日期与时间在确定时一起应用，取消保留已有值。按 DatePicker 的 360 dp 日历尺寸在极窄视口使用日期输入模式，其他视口显示日历。继续以本地日期时间校验及保存。此改动作用于新建支出、收入及内部转账。

设计依据为 [Material 3 日期选择器](https://m3.material.io/components/date-pickers/specs) 和 [时间选择器](https://m3.material.io/components/time-pickers/specs)。
