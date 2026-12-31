## 1. 思考

- [x] 1.1 调阅当前交易关系、导入会话与本地导入规格，核对词表、项目上下文、产品编码规范、活动变更、真实账单和扫描至投影的测试。独立建议会互相阻挡，混合预览被三端拒绝。影响发现、确认、持久化和多端展示，定为 A 类。

## 2. 计划

- [x] 2.1 用户确认两种合法建议并存，证据不足时优先保留两边各自退款。微信与支付宝的工行信用卡前缀只在完整四笔中用于核对退款。保留原订单自动抵扣，单边同笔支付或四笔剩余部分待确认。有跨渠道合并候选时不借对侧商户改配，单笔已全退的对侧迟到时核对已有抵扣及零净额。三端沿用只读布局。已记录风险、验收、设计和回退。

## 3. 任务拆分

- [x] 3.1 核对交易关系和导入会话的 delta，按发现与确认、计划读取和展示、分批与冲突场景安排回归。用已脱敏的建行原列独立生成配对预期，校验消费、退货与取款、转入，不能依据服务端结果反填。故障测试先复现纯时间戳误报，再用同一合成金额检查载荷泄漏和文件替换。单侧退款分别覆盖平台、银行、明确订单，双侧覆盖完整与不唯一。

## 4. 构建

- [x] 4.1 失败回归复现单侧重叠、双方全退、同一消费重配、先全退后补银行、忽略合并后分次退款等缺口。分别验证待确认和确认两种状态，按原订单和剩余额度保留本渠道抵扣，投影和落库复用整组决定。历史更新先核实原修订，未处理的建议不影响净额。
- [x] 4.2 先复现线上合同拒绝混合关系、已确定一侧漏标和跨批单独退款的详情缺口。Web、Android 和 iOS 共用校验、详情转换与只读展示，补上折叠原文和分组提示。用户确认同批展示，分批演示后授权后续按建议处理。已在会话附上分批及整组实图与本机演示入口。

## 5. 审查

- [x] 5.1 独立产品、工程、DX、安全及最终差异复核覆盖配对准确性、手填值、写入原子性、失败恢复、性能、兼容和回退。按产品编码规范检查输入与来源保真、精确金额、版本和范围。高优先级的两边全退只合并消费、忽略后重复推荐、忽略误占退款额度、预览漏标联合决定、跨批单列退款漏标和中优先级的旧计划混读、跨月归属均纳入实现与失败回归，重审无阻断。确认过的 20 元、30 元分次退款最终净支出 16 元。建行基准的两项增量由原列独立推导，日志检查仍覆盖金额、交易对方和备注。
- [x] 5.2 独立执行 `codebase-degradation-review`、`contract-design-review`、`ui-reuse-review`，检查 CLI、三端、暂存、关系成员、字段默认值和原文归属。只读分组没有单边决定，服务端与三端读取同步。Hallmark audit 及设计复核实看 8 张合成截图，核对四套资源、术语、Material 3 层级、复用、金额对齐与可达性。无新增 critical、major 或 minor。未单独覆盖深色、跨月截图和原生设备。跨月有接口与客户端断言，未扩展到其他选择器或页面。

## 6. 测试与 QA

2026-12-31 12:49 +0800。HEAD 和本步比较基线为 `ed010dabb9ac704859864ecb206649af4b116862`，目标 `origin/main` 为 `25c1685cd134a6be35378194b4753cd071f67ff3`。以下覆盖本步工作树。

- [x] 6.1 在 `rust/` 运行 `cargo fmt --all -- --check`、`cargo build --locked -p ft-server -p ft-cli`、`cargo clippy --locked --workspace --all-targets -- -D warnings` 和 `cargo test --locked --workspace --no-fail-fast`，288 项通过。默认忽略的一项另建空白 PostgreSQL 测试库执行 `cargo test --locked -p ft-store --test investment postgres -- --ignored --exact` 通过。协议与路由生成检查、`python3 scripts/verify/parse-worker.py target/debug/ft-server`、`scripts/verify/run-all.sh --pg` 双库 30 组通过，包含语料隐私、权限、故障和重放。两库另跑 `scripts/verify/associations.py` 和 `cash-page.py`，使用实际 CLI、隔离工作区与本机专用 PostgreSQL 18 测试库。同商户同方向 500 笔 SQLite 252 ms、PostgreSQL 345 ms。脱敏基准重建原有 167 条、183 个候选逐一相等，再独立增加两条和对应候选。故障测试只含时间戳的误报已复现，替换合成值后分别验证三种泄漏能检出，双库日志零命中。
- [x] 6.2 用本地 SQLite、测试账号和真实账单执行 `ft import prepare`、`preview`、`confirm`。19 份文件、13 个测试账户的六种顺序，各 12,722 笔含 37 笔草稿，按来源逐笔比对事实、关系、角色、状态、抵扣金额和组成员一致。跨渠道支付自动合并 568 组，恢复 30 条退款建议、先全退后补银行的 22 组独立建议，另有 10 组整组核对。23 个独立账户的对照组无支付合并，退款和转账端点相同。明细仅保存在仓库外，结论见 `docs/reviews/cash-import.md`。
- [x] 6.3 `compose/` 在 JDK 21 使用同版本离线依赖和双库合成响应执行 `./gradlew --offline --no-configuration-cache --max-workers=4 :shared:compileAndroidMain :androidApp:compileDebugKotlin :shared:compileAndroidDeviceTest :shared:compileKotlinIosArm64 :shared:iosSimulatorArm64Test :shared:compileKotlinWasmJs :client-operations:jvmTest :shared:testAndroidHostTest :webApp:wasmJsBrowserDistribution`。Android 主机 959、iOS 模拟器 922、JVM 35 项通过。排除无关的 5 项外部投资集成，需另备投资合同和服务。按默认范围未做原生交互。
- [x] 6.4 `qa/web` 的 `npm run test:node` 45 项通过。Chromium 151 在 `http://127.0.0.1:61468/` 以 1440 × 1180 走通同批、后补银行、四笔、先消费后补三笔，核对待确认列表，打开详情和原文并提交。浏览器断言无未预期控制台、页面和 HTTP 错误。Playwright 复跑含上述场景的 24 项导入、恢复、重选及窄屏回归及 1 项注册、登录和恢复。已查看 `pending.png`、`refund_offset.png`、`payment_mirror.png`、两张原文、`later.png`、`group.png`、`later-refund.png`，合成图在本机 `http://127.0.0.1:61741/`，真实账单未用于演示。

## 7. 发布

- [x] 7.1 用户关于原订单优先、独立建议共存、前缀证据边界和整组确认的决定只适用于本业务，写入交易关系、导入会话、词表和功能地图。无新增跨业务规则。核对 README、CLI 使用说明、功能地图、基线、脱敏报告和文档链接。无新命令、配置、部署或数据库迁移。用 `openspec validate --all --strict`、`openspec doctor`、主规格逐段比对及 `git diff --check` 核查归档。
- [x] 7.2 交付先更新三端读取能力。观察计划失效、重复抵扣、跨月归属、建议冲突和扫描耗时。回退应用时保留已有关系、原文与收据，含新证明的未提交计划需重新预览。未合并、部署或重扫线上账本。
