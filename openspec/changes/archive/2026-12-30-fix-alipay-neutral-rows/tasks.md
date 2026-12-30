## 1. 思考
- [x] 查明迁移后支付宝中性行缺少业务类型和转出方向，范围及 B 类依据见设计。
## 2. 计划
- [x] 确认两类规则与指定草稿转正式，组合支付不变。
## 3. 任务拆分
- [x] 先验证来源行及反例，再验证服务端导入和正式流水。
## 4. 构建
- [x] 在隔离工作树运行 `cargo test --locked -p ft-import --test alipay_neutral`，先复现转出为正和免押类型为空，再修正来源分类和符号。补充错列、状态、方向及明确类型优先测试。
## 5. 审查
- [x] 5a 独立复核分类器、测试、规格与功能地图。按产品编码规范检查原文保留、金额精度、默认范围及未命中行为。无阻断项，已采纳增加明确还款优先反例的建议。
- [x] 5b 独立执行 codebase-degradation-review。只调整内部来源分类，复用既有合法类型，无模型结构、数据库、接口或 UI 变化，两项专项均不适用。评审未访问线上。
## 6. 测试与 QA
- [x] 2026-12-30 19:18 +08:00，验证 HEAD 和比较基线均为 25c1685cd，含当前工作树。在 rust 下执行 `cargo fmt -p ft-import --check`、`cargo test --locked -p ft-import`（78 项通过）、`cargo build --locked -p ft-server -p ft-cli`。通过 csv_source::parse_bytes 在本地只读核对四份原件，重叠订单结果一致。
- [x] 使用 scripts/verify/smoke.sh 隔离环境，SQLite 和显式 FT_TEST_POSTGRES_URL 指定的本机 PostgreSQL alipay_test 分别运行两次 `ft-cli import run`。合成样本断言转出负值、免押零值均正式入账，未知行保留草稿，重导无新增。Web、Native 及共享客户端沿用已有类型，无界面、交互或客户端代码变化，无需前端构建和设备验证。
- [x] `openspec validate fix-alipay-neutral-rows --strict` 与 `git diff --check` 通过。用户授权的指定草稿经 CLI 逐条预览、提交和读回，核对来源、账户、时间、组成金额及其余草稿。
## 7. 发布
- [x] 更新导入规格和两级功能地图。用户决策仅适用于支付宝来源，沿用现有词表，无需新增通用规范。无配置、迁移、命令或接口变化，README、技能及参考文档无需调整。按 OpenSpec 归档，未部署。回退分类器只影响后续解析，已有正式流水需单独核对后处理。
