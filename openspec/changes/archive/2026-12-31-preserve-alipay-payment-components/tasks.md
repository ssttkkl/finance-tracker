## 1. 思考

- [x] 核对总额范围、单项、组合、分期、优惠、授权、草稿维护、暂存和双库合同，B 类范围见设计。

## 2. 计划

- [x] 先确定错误归属，复用现有跳行和草稿流程。

## 3. 任务拆分

- [x] 按付款方式、金额格式、精度、失败行隔离、来源引用、合计、入账与重试拆解测试。

## 4. 构建

- [x] 以 `alipay_funding`、CLI 和 `check_alipay_components` 的失败样例约束单账户异常和真实组合支付。明确金额损坏、合计不符及单笔超范围各自只跳过异常行。合并同一来源的分项时保留未知值，未知来源项无引用，禁止反推分摊。解析层核对 Money 和 Amount 的共同范围。
- [x] 修改现有导入快照版本、组件引用和读取校验。`python3 rust/scripts/gen-identity.py` 生成 `CashLedgerViews.kt`。新客户端能读取旧数据，只允许有已知账户的支付宝组合支付缺少部分来源引用。没有新增持久字段。

## 5. 审查

- [x] 5a 独立复核支付宝扫描边界、单条异常隔离、组引用、暂存、确认、重放及命令输出。修复高风险的部分金额误算全额、吞掉裸卡尾和损坏标记前缀被当作账户。补齐元、卡号、分期边界和超限金额夹在正常流水之间的用例。按产品编码规范核对来源保真、精确计算、失败范围与复杂度，复审无阻断。
- [x] 5b 独立执行 `codebase-degradation-review`，按 `contract-design-review` 核对空引用的生产、读取、快照与两种数据库的写入。`ui-reuse-review` 与同批导入界面合查，使用现有处理明细、预览及分摊编辑器。未发现仍需阻断的契约或组件问题。不从缺失引用推断账户身份。

## 6. 测试与 QA

- [x] 2026-12-31 00:37 +0800，HEAD 与比较基线均为 156d0e4278b8d83010b2ac7b2e1b0f52b1b2ffc4，覆盖本步工作树。Rust 命令在 rust 目录执行。
- [x] `cargo test --locked -p ft-core -p ft-import -p ft-server --no-fail-fast` 214 项通过。`cargo build --locked -p ft-cli -p ft-server`、`cargo clippy --locked -p ft-core -p ft-import -p ft-server -p ft-contracts --all-targets -- -D warnings`、`python3 scripts/verify/parse-worker.py target/debug/ft-server` 通过。CLI 验证超过账本精度的整数与等价指数只影响本行。
- [x] `bash scripts/verify/cli-e2e.sh` 在隔离 SQLite、显式配置 `FT_TEST_POSTGRES_URL` 的本机 PostgreSQL 18 专用 `_test` 库各通过 167 条断言。两库 `python3 scripts/verify/cash-page.py`、`python3 scripts/verify/associations.py` 的契约、权限、重复请求和性能验证通过。组合支付核对预览、保存、无来源引用的分项、补齐账户转正式及重放，原文不变。
- [x] 本地 SQLite 用 `ft-cli import prepare/preview/processing/review/confirm/status` 重放 19 份实单。共保存 12,722 笔，仍有 37 笔草稿。重导新增、更新均为零，版本未变。实单没有单账户标注金额损坏样本，该分支用合成账单覆盖。
- [x] 跨端影响检查。Web、Android 和 iOS 共用生成类型与客户端读取校验，未增加平台特例。`cd compose` 后运行 `./gradlew :client-operations:jvmTest :shared:testAndroidHostTest` 通过，主机端导入双库合成响应，过滤暂停的投资服务集成。三端编译、iOS 单测、真实浏览器及演示与 `simplify-cash-import-review` 在最终工作树共同复验。Chromium 151 在 `http://127.0.0.1:52397` 的 1440×1050 预览中显示第 3、4 条记录及各自原因，其余一行正常保存。用户已确认演示。未执行原生设备交互。
- [x] OpenSpec 严格校验与 `git diff --check` 通过。

## 7. 发布

- [x] 核对词表、功能地图、导入说明、CLI 用法及协议生成入口，更新导入模块及总览。没有新命令、配置、表结构或外部接口示例需要迁移。单账户标注错误只跳过本行，组合不猜分摊，按用户决定写入导入规格，无需新增全局规则。先更新读取端再上线服务，旧预览需重新准备。回退顺序相反，保留已保存的流水和草稿。归档和同分支推送不包含部署。
