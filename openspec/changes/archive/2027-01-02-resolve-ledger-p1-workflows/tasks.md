## 1. 思考
- [x] 1.1 基线 6dd6e16dd。核对清单、角色、导入与分类主规格，A 类跨端变更。
## 2. 计划
- [x] 2.1 保留末行新建，管理目录底部弹层，导入重名手选，建户自动使用同名来源所需币种并集，未识别时可为空。
## 3. 拆分
- [x] 3.1 按表单、关联、导入、管理分组，先写失败用例再实现。
## 4. 构建
- [x] 4.1 管理与分类（18、30–33）。手机目录底部展开，保持两级和草稿，宽屏随正文定位。名称就地纠错，演示树序跟随上级。非管理员显示名称和权限。按用户决定保留末行唯一新建入口。
- [x] 4.2 记账与认证（6–17）。转账同币种联动，草稿区分暂存与正式提交，筛选、登录和注册定位错误。日期先选，账户与币种标记当前值。编辑普通手记按方向处理绝对值。金额与币种按表单可用宽度和字号决定是否换行。
- [x] 4.3 账本与关联（19–24）。在「关联流水」下按关系类型提示对侧笔数，单套默认选中，导入与账本共用始终展开的布局，整行悬停与选中高亮，预览复用已有合并行，同一标题下列出本次新增对侧及关系标签，跨尺寸保留步骤，标签与标题同行，通用查找顶部使用单选标签，当前流水省去配对提示，简化拒绝确认，通用关联入口移至标题右侧加号，紧贴候选的替换入口锁定类型，零候选合并提示并复用整行手动选择入口，草稿顶部提示和分项橙色缺项引导、草稿操作同行，建议、查找和解除关联保留双方来源、时间、金额。不推断来源，不改配对，按用户决定保留手机导入入口。
- [x] 4.4 导入（25–29）。列明来源与格式，提供账户映射、重名恢复，建户自动使用同名来源所需币种并集，未识别时可为空。预览列整份计划和草稿缺项。
- 跨端影响：Web、Android、iOS 均使用共享 Compose。Web 在同画布渲染管理弹层，原生沿用 Material 3。投资、持久账本和后端权限不变。账本状态过滤和导入分页扩展只读查询及临时计划索引。
- 失败依据：Android 主机测试 demoSubcategoryFollowsItsParentAfterMoving 在旧演示仓库失败，Chromium 手机目录用例在旧全屏布局失败。另以合成账本复现筛选、转账、草稿错误定位和关联预览精度差异。
## 5. 审查
- [x] 导入预览的草稿缺项与标签共用主题前景色，缺项加粗，避免使用错误色。草稿和关系建议独立显示，保留左侧图标和无描边浅橙底。独立工程、组件复用检查未发现阻断。仅适用于本次导入预览。
- [x] 关联建议与查找复用紧凑账本行。独立工程与组件复用复核通过。候选复用 Material 3 单选 Surface 与 CashReviewHint。Hallmark 和独立设计复核发现悬停与选中仅靠颜色区分，复用账本左侧选中标记后已关闭。保留整组选中、预览和确认门禁。独立审查确认标题与行复用，已有成员未加载完整时不开放关联操作。灰色确认入账按钮仍能定位缺项。独立工程复核发现空格金额同时提示缺项和格式错误，修复后复核通过。5b 复用检查确认 CashReviewHint、CashDraftFieldHint、CashQuickFilter 和 FinanceAlertDialog 共用，未改契约。Hallmark 与独立截图复核未见阻断，拒绝按钮沿用普通确认样式。标题加号复用 Material 3 IconButton，保留无障碍名称、权限和忙碌态，独立工程、复用及设计审查通过。零候选仅合并普通建议的提示，复用既有整行按钮和锁定查找流程，工程、组件复用和设计独立复核均无阻断。
- [x] 5.1 独立工程核对用户边界、财务符号、暂存、提交、兼容和回退。修正切换类型丢失方向与分项缺失未定位，保留仅改备注的精度。复审未见阻断。浏览器专测首个分项金额，未单独断言缺分项账户与币种。
- [x] 5.2 防劣化及 UI 复用复审通过。提取共用弹层及金额布局，去掉目录多余关闭图标，复用 FinanceAmount。独立契约及工程审查发现旧版 27 计划缺失分组会导致切换时返回 409。旧快照回归先失败，恢复时校验下标并复用 ReviewGroups::new 补齐缺失分组后通过，两项复审均无阻断。
- [x] 5.3 Hallmark 与独立设计核对分类定位、表单、关联、导入和只读状态。处理同屏金额尾零、缺项标点和币种孤行。复核截图范围内无遗留严重或主要问题。
## 6. 测试与 QA
- [x] 2027-01-02 03:03 UTC+8，HEAD 5227c2e68。Chromium 本地合成账单 http://127.0.0.1:5368/ 运行 compose-local-import.e2e.ts 的“导入预览同时提示”通过，核对 1440×1180 与 390×844 下的双提示、上下位置、切换分组、直接展开关联区、单笔对侧提示、旧提示移除和控制台错误。演示 http://127.0.0.1:5296/w/demo-workspace/ 在 1280×844 核对城市书店缺少账户。截图见 qa/local-evidence/android-ui-audit/p1/compose-review/both-phone.png、store1280review.png、import-expanded.png。Web、Android、iOS 共用展示逻辑，不改变计数和提交范围。
- [x] 2027-01-02 03:28 UTC+8，HEAD 和比较基线 5227c2e68。Chromium 390×844 和 1100×844 在 http://127.0.0.1:5296/w/demo-workspace/ 打开云杉超市，核对提示、悬停、选中与账单 B 预览，未提交。山海咖啡单候选、关联其他流水、应用筛选与切换类型通过。截图见 qa/local-evidence/android-ui-audit/p1/compose-review/*-final.png。多类型分组与去重通过单测。390×844 检查无候选、未取得候选、单笔预选和青禾家居两类联合关联，单笔与联合预览未写入。截图为 nonedetail、pendingdetail、onedetail、jointdetail。查找与预览在 390、760、1100 宽度间保持打开，关闭后可重开，键盘 Escape 返回详情。锁定类型搜索标题及多行预览通过。演示中另用合成青禾家居保存同笔支付，再预览追加退款。当前显示原合并记录，仅退款列为新增，合并后为 0 CNY，未提交退款。截图见 oneother.png、jointreview.png、mergedfinal.png。通用查找类型标签在当前流水上方，当前合并行保留来源且无配对标记。候选行与替换按钮去除额外间距。拒绝弹窗取消、Escape、重开与确认保留原流水通过，文案按用户原句复核。街角餐厅及多缺项草稿在补选账户后提示消失。金额空格仅报格式错误，清空恢复提示，输入合法金额后消失。截图见 accountdetail、accountfilled、draftdetail、amountspace、mergedfind、onereject。Chromium 在线合成导入 compose-local-import.e2e.ts -g 未映射草稿显示所缺的字段 通过，覆盖类型、账户联动和切换宽度。同文件组合支付草稿用例通过，1440×1050 填写第一项金额后保留账户和第二项金额提示，见 split-hints.png。Chromium 访问 http://127.0.0.1:5369/ 隔离合成账本，退款冲销只有父流水时，旧版单条提示断言失败。390×844 与 1100×844 验证单条提示、手动选择、锁定搜索无额外说明、关闭返回，手机选择退款进入预览后关闭未提交。截图见 manual-compact、manual-wide、manual-compactsearch、manual-widesearch 和 manual-review。Chromium 390×844 与 1100×844 核对标题右侧加号，旧版按钮位置断言失败，新版「关联其他流水」无障碍入口唯一，打开通用查找后可切换三种类型，关闭后候选替换仍锁定原类型。截图见 plusonedetail、plusnonedetail、wideplusonedetail。共享展示影响三端。compose 下 ./gradlew :androidApp:assembleDebug :webApp:wasmJsBrowserDevelopmentWebpack :shared:testAndroidHostTest（CashRelation、CashDetailRelationsTest、CashDraft、ImportTaskResultTest、LedgerStatus、pendingCountMatchesCurrentTypeAndStatus 共 52 项）与 :shared:compileKotlinIosSimulatorArm64 通过。Android 模拟器已更新，iOS 未做设备交互。
- [x] 6.1 2027-01-02 03:36 UTC+8，HEAD 与比较基线 5227c2e68，检查当前工作树。openspec validate resolve-ledger-p1-workflows --strict、openspec validate --specs --strict（35 份）和 git diff --check 通过。
- [x] 6.2 compose 下 ./gradlew :shared:compileAndroidMain :webApp:wasmJsBrowserDevelopmentWebpack 和 ./gradlew -I /tmp/ft-p0.BxfQKWz2/final-unit.gradle :shared:testAndroidHostTest :shared:iosSimulatorArm64Test 通过。Android 963、iOS 948，排除 Android 外部 IntegrationTest。覆盖 312 dp 表单大字号分行和宽表单同行。未做 iOS 设备交互。未改数据库读写语义，无迁移，不运行双后端矩阵。Rust cargo test --offline --locked -p ft-server --bin ft-server 共 35 项通过，含旧计划恢复。cargo build --offline --locked -p ft-server 与 SQLite scripts/verify/cash-page.py 通过。
- [x] 6.3 qa/web 下 npm run test:node 45 项通过。TypeScript 5.9.3 tsc --noEmit --module esnext --moduleResolution bundler --target es2022 --skipLibCheck 检查四个变动测试文件通过。通过 qa/web/node_modules/.bin/playwright test 在 http://127.0.0.1:5368 连接隔离 Rust 服务。Chromium 分批通过 33 项，含 390×844、1440×1050。验证全部与草稿分组、四种跳过场景、暂存后关闭重开和确认入账。记录见本地 /tmp/ft-p0.BxfQKWz2/p1 下 suite29out、retry32out、retry34out，复跑取最后结果，覆盖认证、筛选、转账、导入、分类、权限和目录，含预期断网与并发重名 409。分类编辑关闭后 Web 有时暂留旧语义节点，测试在 1440×950 用画布坐标回退验证刷新。
- [x] 6.4 Chromium 演示 http://192.168.1.111:5296/w/demo-workspace/，390×844 检查转账联动、日期、缺项、分类、账户重名和整份预览，411×914 核对同笔支付、保存与解除。关联金额不拆行以演示最终构建复测，无异常请求或页面异常。截图在本地 qa/local-evidence/android-ui-audit/p1/preview。图集 12 张均加载，390 px 无横向溢出。
- [x] 6.5 用户确认保留标题右侧加号。本轮复核只读导入无入口，零候选保留锁定查找。
## 7. 发布
- [x] 7.1 已核对认证、账本、导入、工作区功能地图及总览。查询合同已同步，未新增领域对象、配置、命令或迁移，词表及 README 无需修改。手机目录、金额分行、支出编辑和重名恢复按已确认的业务范围维护，不推广到其他模块。已同步规格，先更新服务端，回退先恢复客户端，关注键盘可用空间与弹层焦点。
