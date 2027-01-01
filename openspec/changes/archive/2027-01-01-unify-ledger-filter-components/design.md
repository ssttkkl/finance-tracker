## 范围与决定

用户确认同尺寸跨平台一致。沿用既有标题、分组、控件、操作顺序和两种窗口形态。使用公共 ModalScaffold 分隔标题、可滚动正文和操作行，保留窄屏手柄与宽屏关闭入口。快捷项采用 FilterChip 的内边距和颜色参数，复用 FinanceAmount 的等宽数字及收支语义，不改变小数精度。仅恢复已有设计，不增加页面或流程。

## 平台差异

在 Compose UI 1.12.1 的浏览器语义监听器中，独立窗口关闭时当前语义所有者会被清空。390 像素宽试用 ModalBottomSheet 后保留了关闭前的语义，1280 像素宽原 Dialog 关闭后语义根为空。使用同一份内容与 Material 3 组件，Web 通过既有 WebRootOverlay 保持同一个语义树，菜单复用 WebFormMenu。原生交给系统模态容器。验证遮罩、键盘返回、滚动和重复打开。

## 依据与风险

已核对 Material 3 官方 Bottom sheets、Chips、Dialogs 的 Overview 和 Specs，使用模态遮罩、居中拖动条、可选中筛选项和按内容测量的居中容器。沿用 Applying M3 Expressive 的主要操作层级和 Color roles。核对 AndroidX Material 3 发布记录及项目 Compose Multiplatform Material 3 1.12.0-alpha03 源码，BottomSheet 和 ModalBottomSheet 共用底部弹层实现，实验 API 保持现有依赖。主要风险为 Web 关闭后焦点和短屏换行。无需数据库、事务或部署变更。

Web 端 Material 3 默认手柄附带独立提示窗口，鼠标进入手柄后拖动关闭会遗留旧语义。Web 保留标准 BottomSheet 拖动及 DragHandle 外观，使用同一画布内的关闭操作，验证手柄点击和下拉关闭后均能重开。
