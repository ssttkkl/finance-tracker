## 1. 思考

- [x] 1.1 经 `grill-me → grilling` 和 `openspec-explore` 核实现行账户详情、关系和收支合同、产品编码规范、术语与用户决定。复现 28 元确认同笔支付使账户扣 56 元，明确网商银行转出 12.34 元却无账户发生额。B 级，现有读取的金额口径修复，不改写入和客户端。

## 2. 计划

- [x] 2.1 `openspec-propose` 定义余额读取的边界。明确的账户间转账沿用用户已确认的余额口径，保留其他普通导入转账的排除规则。已确认同笔支付按实际分项计一次。新关系类型不在本步。

## 3. 任务拆分

- [x] 3.1 先写双库 CLI 失败回归，再改同笔支付分组与转账读取。核对重复分项、金额、币种、权限、旧记录及回退。

## 4. 构建

- [x] 4.1 先复现 28 元消费双扣与明确转出漏算，再验证镜像链、失效中间端点、分项币种大小写及精度。工作区和账户范围内按确认关系汇总，验证既有流水、建议和收支边界。新库 PostgreSQL 读取 1,015 条流水时两次在 15 秒期限内未完成。独立查询计划显示先组合两边的流水和分项，耗时 66.26 秒。改为只生成一次本账户的有效分项集合，保留原测试时限。

## 5. 审查

- [x] 5.1 独立产品和工程复核发现，通过已删除或草稿中间凭证可以把两份独立付款错误连接，且币种大小写会影响汇总。已先用合成回归复现，再限定两端为有效正式流水的分项，并与关系校验统一币种大小写。复核精确小数、重复等额付款、同笔链、工作区、读取事务与最终差异，无阻断。
- [x] 5.2 独立 `codebase-degradation-review` 与契约检查确认原有字段、权限、读取与回滚边界。对 PostgreSQL 查询优化重新检查两库主次端的复合外键和 SQLite 连接设置。内存对照含失效中间端、跨账户、未确认和其他关系，结果正确，有效分项只取一次。复审未独立运行 PostgreSQL。CLI 沿用现有返回结构。共享层仅声明详情返回类型，Web、Android、iOS 没有调用或显示此余额的界面，无 UI 复用、设备或演示要求。

## 6. 测试与 QA

2026-12-31 15:56 +0800。HEAD `29276d412d67b8a3bfaf91d6651c2817e4d121de`，目标 `origin/main` 为 `25c1685cd134a6be35378194b4753cd071f67ff3`。基于 `c6716b296` 的联合验证已含该 HEAD 的查询及测试改动，提交拆分没有改变验证代码。拆分后重跑构建、Rust 工作区、Clippy、解析和两库的关联及详情回归。

- [x] 6.1 在 `rust/` 执行 `cargo fmt --all -- --check`、`cargo build --locked -p ft-server -p ft-cli`、`cargo test --locked --workspace --no-fail-fast`、`cargo clippy --locked --workspace --all-targets -- -D warnings`。295 项通过，单独在专用 PostgreSQL 18 测试库执行 `cargo test --locked -p ft-store --test investment postgres -- --ignored --exact`，1 项通过。运行 `python3 scripts/gen-identity.py --check`、`python3 scripts/gen-routes.py --check`、`python3 scripts/verify/parse-worker.py target/debug/ft-server`、`scripts/verify/run-all.sh --pg`。生成检查、解析隔离、双库 30 组验证通过。另以隔离服务和 `ft-cli` 在两库运行 `scripts/verify/associations.py` 与 `scripts/verify/cash-page.py`，覆盖工作区、权限、重试、失败回滚、未决和已确认关系、日志脱敏。
- [x] 6.2 SQLite 先复现 28 元确认后仍扣两次及明确的转出 12.34 元没有扣款。两库修复后均验证消费和退款、同父的等额分项、待确认及忽略、解除、草稿、删除与币种、18 位小数和无关转账。两库均保留原 CLI 的 15 秒时限。PostgreSQL 使用空统计的临时副本复核先前的慢路径，原查询先展开两边流水，新查询在没有匹配关系时不读取分项集合。
- [x] 6.3 本地 CLI 先导平台再补银行，共 19 份账单，按卡片证据将 23 个来源映射到 13 个合成账户。基于分项与活动关系独立计算精确金额，逐账户核对 `ft account show ACCOUNT_ID --json`。19 个账户与币种组合全部相同，6 笔明确的账户间转账有金额，568 份重复付款不重计。接受 10 组四笔关系和 22 笔后到的消费建议后，610 份重复凭证只计一次，重导无新增或更新。两次查询均未改变账本版本，单次命令中位数分别为 52.1 和 33.0 毫秒。实单只在本地 SQLite 使用，不以测试映射代替用户决定。

## 7. 发布

- [x] 7.1 业务取舍只适用于本次账户余额的既有来源策略，已写入 CLI 规格与词表，不扩展为所有转账的通用规则。更新账户及总功能地图、Compose 说明、CLI 操作与导入评审。复核主 README、命令示例、接口、配置与迁移，无其他变动。执行 `openspec archive` 并核对主规格、`openspec validate --all --strict`、`openspec doctor`、链接、脱敏和 `git diff --check`。回退仅恢复旧余额读法，可能重新重复扣款或漏算转出，不删除关系或改写账本。未合并或上线。
