# 任务：面板补上管理页的分组目录

## 1. 思考

- [x] 读 `presentation/ManagementLayout.kt`、`ManagementNavigation.kt`、`AdminSystemConfigScreen.kt`、`app/AppShell.kt`（顶栏目录按钮）、`docs/shared/ui-design-rules.md` §2.10、`openspec/specs/shared/system-configuration/spec.md`、`openspec/specs/workspace/workspace-management/spec.md`。
- [x] 确认缺口：面板是单列长页，宽屏没有工作区管理页的右侧目录；归档 change `2026-12-09-system-config-admin-llm` 已把它登记为 U5/L-9 遗留。
- [x] 影响面：`ManagementLayout` 内含约 120 行滚动/目录/抽屉逻辑，工作区管理与面板都需要，直接复制会形成第二份实现。决定抽成共享 `SettingsDirectoryLayout`，工作区管理改为委托。
- [x] **规范冲突与用户裁决**：§2.10 规定「字段分组不是分类：同一二级分类内的分块不进目录、不单独成项」，且「只有一个二级分类时应省略目录」。原层级（一级账本助手 → 二级 LLM 模型配置 → 分块连接/高级）使面板目录不成立。已向用户说明冲突与三个选项，用户选择**把「连接」「高级」提升为真正的二级分类**（一级账本助手 → 二级连接/高级），「LLM 模型配置」不再作为页面分类名。归档 change 是历史记录，按要求不改写；层级变化记录在本 change 的 delta 与文档里。
- [x] 分级：B 类。行为变化限于面板呈现与层级，风险集中在共享骨架被工作区管理复用；接口、存储、权限不变；字符串资源删掉一条已无引用的 `admin_llm_section`。

## 2. 计划

- [x] `proposal.md` 记录价值、范围、非目标与影响。
- [x] delta：`shared/system-configuration` 新增「面板按一级业务对象与二级配置主题组织」，含宽屏、跳转、紧凑屏三个场景，并把「不再引入第三层」写进要求。
- [x] 实现选择：`SettingsEntry<T>`（key/标题/一级 key/一级标题/业务值）+ `currentSettingsEntry`（滚动高亮纯函数）+ `SettingsDirectoryLayout<T>`（滚动区、目录、抽屉、Snackbar、`tailAlignment` 开关）；`ManagementLayout` 保留原签名并委托，测试标记仍为 `management.*` 与 `workspace-management.*`。
- [x] 非目标：紧凑屏面板不加目录抽屉与顶栏目录按钮；不改配置读写与协议。

## 3. 任务拆分

1. [x] 新增 `SettingsDirectoryLayout.kt`：`SettingsEntry<T>`、`currentSettingsEntry`、`SettingsDirectoryLayout<T>`、内部目录列。
2. [x] `ManagementLayout.kt` 改为委托，新增 `ManagementSection.directoryEntry()`；删除已无生产调用者的 `currentManagementSection`（高亮判定收敛为一处）。
3. [x] `AdminSystemConfigScreen.kt`：新增 `AdminConfigSection` 枚举（连接/高级），接入共享骨架；去掉「LLM 模型配置」中间层，二级标题改为 `titleMedium`，块间不再画分隔线。
4. [x] `SettingsDirectoryTest.kt`：目录条目与枚举对应、滚动高亮边界（含超过末项、过期 offset、未测量回退）、工作区目录映射与高亮。

## 4. 构建

- [x] `SettingsDirectoryTest` 8 项、`ManagementNavigationTest` 4 项通过（`:shared:wasmJsBrowserTest`，2026-12-09）；`AdminSystemRoutingTest` 8 项此前同批通过。
- [x] `:shared:compileKotlinWasmJs`、`:shared:compileAndroidMain`、`:webApp:wasmJsBrowserDistribution` 通过；无新增编译警告。

## 5. 审查

5a（范围与代码）+ 5b（代码库防劣化，含 `ui-reuse-review` 关注点）由独立只读上下文执行。结论与处置：

### 采纳并已改

- **blocking｜与 §2.10 冲突**：原实现把「连接/高级」当分块塞进目录，且仅有一个二级分类时不该有目录。处置：按用户裁决把二者提升为二级分类（`AdminConfigSection`），删除「LLM 模型配置」中间层与对应字符串资源，delta 与 `docs/shared/feature-map.md`、`compose/README.md`、`DOMAIN_GLOSSARY.md` 同步。
- **major｜滚动范围被放大一屏空白**：骨架的「末段顶到工具栏」补白对面板过冲（实测底部约 480 dp 空白）。处置：布局新增 `tailAlignment`（默认 `true`，工作区管理语义不变），面板传 `false`；实测底部空白消失（`dir-06-admin-bottom.png`）。
- **major｜裸 String key 与 `else` 兜底**：面板 `when(key)` 会把未知 key 静默渲染成「高级」，工作区管理 `first { it.key == key }` 找不到就抛异常。处置：条目改为 `SettingsEntry<T>` 带业务值，渲染走 `content(value)`，面板改为枚举穷尽 `when`（无 `else`），工作区管理直接传枚举。
- **major｜高亮实现两套并存**：`currentManagementSection` 已无调用者。处置：删除，其断言迁入 `SettingsDirectoryTest`；`currentSettingsEntry` 成为唯一权威。
- **minor｜点击目录后选中项不跟随**：面板末段无法顶到顶部时，滚动高亮仍停在上一项。处置：点击后锁定该项，用户滚动或按键即释放（`pinnedKey`）。
- **minor｜分组标题出现条件语义漂移**：改为按相邻分组比较，并在 `SettingsEntry` 注明「同一 groupKey 必须连续」。
- **minor｜通用布局 API 噪音**：`groupBy` 改为按 `groupKey` 分组；`heights` 可空键改为安全调用。
- **nit｜`remember(entries)` 依赖**：`ManagementLayout` 改为 `remember(isAdmin)` 生成条目，避免每次重组重建 `FocusRequester`。

### 记录为遗留（不在本 change 范围）

- **面板无 UI 自动化**：新增的「点目录 → 跳转 → 高亮」目前只有仓库外冒烟证据，未接入 `compose/qa/web` 的 Playwright 套件；工作区管理侧仍有 device/e2e 覆盖。
- **分块容器无可见焦点框**：点击目录后焦点落在分块容器上（与工作区管理同一行为，无新增视觉语言）；面板因此新增两个 Tab 停靠点，未加焦点指示。
- **面板 Snackbar 由「占位」变为「浮于底部」**：与工作区管理一致，属有意对齐；`ready` 参数对面板不生效，保留给工作区管理的初始锚定。

### 复核后确认无回归

- 工作区管理的测试标记（`management.section.*`、`management.directory*`、`workspace-management.*`）、分隔线规则、初始锚定、焦点转移、紧凑屏抽屉均逐条比对一致；`dir-03-management-wide.png` 与改动前截图字节相同。

## 6. 测试与 QA

- [x] 真实浏览器冒烟（Chromium headless，生产 wasm 构建 + 同源反代 `http://127.0.0.1:8080`，1440×900 与 390×844）：
  - 管理员 `/admin` 宽屏：一级「Ledger assistant」，二级「Connection」「Advanced」，右侧目录同层级并高亮当前项（`dir-01-admin-wide.png`）。
  - 点目录「Advanced」：滚到该分类并聚焦，选中条移到「Advanced」（`dir-02-admin-advanced.png`）；点回「Connection」可回跳（`dir-05-admin-back-to-connection.png`）。
  - 滚到底：无多余空白（`dir-06-admin-bottom.png`）。
  - 对照工作区管理：外观与改动前一致（`dir-03-management-wide.png`）。
  - 紧凑屏 390×844：单列、无目录，两个分类均可滚动到达（`dir-04-admin-compact.png`）。
  - 脚本 `/tmp/ft-smoke/directory-smoke.mjs`、`dir-jump.mjs`、`tail-check.mjs`，截图在 `/tmp/ft-smoke/`（仓库外，不入库）。
- [x] 跨端影响：共享层布局，Web／Android／iOS 同源；原生端只做相称编译（`:shared:compileAndroidMain`），未跑设备交互。

## 7. 发布

- [x] 文档：`docs/shared/feature-map.md`、`compose/README.md`、`DOMAIN_GLOSSARY.md` 与两级结构同步。
- [x] `openspec archive admin-panel-section-directory --yes` → `openspec/changes/archive/2026-12-09-admin-panel-section-directory`；主规格 `shared/system-configuration` 同步新增该要求（+1 新增，其余不变）。
- [x] 归档后 `openspec validate --all --strict` 通过：`Totals: 42 passed, 0 failed (42 items)`。
- [x] 复用既有 token、字号与目录样式，未新增视觉体系；删除一条不再使用的字符串资源。
