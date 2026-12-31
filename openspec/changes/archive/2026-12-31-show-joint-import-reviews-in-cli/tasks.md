## 1. 思考

- [x] 1.1 用 `grill-me → grilling` 按用户确认的整组只读、已有抵扣和各端一致规则核对词表、主规格、active change、CLI 与在线读取。实单按标识比较发现 10 组共 20 条只读合并未输出。B 级，范围是 CLI 响应合同和两个读取点，无新匹配、投影、写入或图形界面语义。

## 2. 计划

- [x] 2.1 明确复用核对结果、分批旧成员引用、独立原订单抵扣、只读标志、非法决定、回退和文档范围。

## 3. 任务拆分

- [x] 3.1 对照四笔同批和分批用例，先补失败回归，再合并读取、检查旧脚本、独立审查和双库核对，最后同步主规格。

## 4. 构建

- [x] 4.1 用本机 CLI 先复现四笔组合缺两条只读合并。预览、翻页和在线详情都从 `review_links` 取关联。可单独决定的建议保留原顺序与计划位置。只读合并沿用两端引用和建议标识，标明 `review_together=true` 与 `action=defer`，不提供可提交的单边决定或预计金额。单独或混合传入无效决定不会替换原计划。
- [x] 4.2 复现并修复分批时普通退款多出另一渠道旧抵扣的响应偏差。补充先有银行全退、先有平台全退、部分退款和两端退款已入账只补一笔消费的用例。更新 CLI 帮助、两个操作指引、Compose README、导入和总览功能地图、脱敏评审。

## 5. 审查

- [x] 5.1 独立产品、工程检查面、DX、安全和最终差异复核。对照用户确认的完整四笔、独立原订单、跨批端点、权限和精确金额。中风险为 `merged_refund` 从同笔支付误扩展到已接受的普通退款。分批部分退款先失败，再限于 `payment_mirror`，保留在线详情原行为。低风险为命令帮助没有标注只读边界，已对齐 `--decide` 和操作说明。重审无阻断。
- [x] 5.2 独立执行 `codebase-degradation-review` 与 `contract-design-review`。核对计划版本、同批及已有成员、字段可选性、非法决定、分页、终端脚本和回退。无新增查询、敏感字段、写入或额外配对逻辑。脚本应跳过只读标识。Web、Android 和 iOS 仍通过在线详情使用同一份核对结果，接口结构和 UI 均未改动。终端输出不由 Compose 解析，不触发 UI 复用或设计改动。上述中低风险已独立复审关闭。

## 6. 测试与 QA

2026-12-31 14:25 +0800。HEAD 及本步基线为 `5466579a863d6789eb372f0eec2581fc2c856000`，目标 `origin/main` 为 `25c1685cd134a6be35378194b4753cd071f67ff3`。以下覆盖本步工作树。

- [x] 6.1 `rust/` 执行 `cargo fmt --all -- --check`、`cargo build --locked -p ft-server -p ft-cli`、`cargo clippy --locked --workspace --all-targets -- -D warnings`、`cargo test --locked --workspace --no-fail-fast`，295 项通过。默认忽略的 PostgreSQL 测试另在空白专用库运行 `cargo test --locked -p ft-store --test investment postgres -- --ignored --exact` 通过。身份、路由生成检查，`python3 scripts/verify/parse-worker.py target/debug/ft-server`、`scripts/verify/run-all.sh --pg` 双库 30 组，另跑 SQLite 和真实 PostgreSQL 18 的 `scripts/verify/associations.py`、`scripts/verify/cash-page.py` 通过。500 笔同商户同方向在并行验证时 SQLite 266 ms，PostgreSQL 1,204 ms，不作为性能预算基线。核对 `target/debug/ft-cli import preview --help` 及混传拒绝后的原页重读。
- [x] 6.2 用隔离 SQLite、测试账号和 19 份实单跑 `ft import prepare`、`preview`、`review`、`processing`、`confirm`。整批按标识逐条比对 12,722 笔流水、3,436 条关联的端点与状态。各建议在两端引用一致，按标识去重后零差异，10 组共 20 条合并全为只读。另逐批核对银行优先和平台优先的本批关联、成员和已有抵扣。平台先导时有 22 项独立和 3 项整组关联列明原抵扣。六种导入顺序和独立账户对照均符合 `docs/reviews/cash-import.md`，单独重跑四份原始支付宝 CSV，保存 3,190 笔，1 笔消费、4 笔还款缺分摊。另有 121 条已确定和 29 条待确认的退款抵扣。没有向仓库写入真实账单或账号。
- [x] 6.3 在 Chromium 151、`http://127.0.0.1:64796/` 复跑 `qa/web/tests/compose-local-import.e2e.ts` 的五个“导入核对”用例。覆盖 1440 × 1180 同批混合建议、分批已有抵扣、四笔组合、先消费后补三笔和 412 × 860 账号更正。未见非预期控制台、网络与页面错误。随后仅修正 CLI 的旧抵扣字段与帮助，未改变在线读取和客户端。无原生或共享客户端修改，不重复编译和设备交互。

## 7. 发布

- [x] 7.1 用户要求整组核对、不得重复抵扣，属于已有交易关系规格。同步 CLI 场景，无新增通用规则。复核 README、功能地图、词表、指引、真实 CLI 帮助、报告、链接及锚点。用 `openspec validate --all --strict`、`openspec doctor`、完整 requirement 比对和 `git diff --check` 核查归档。无新命令、配置和数据库迁移。回退服务端后原计划与收据保留，CLI 会少显示整组提示。未合并、发布或修改线上账本。
