# Finance Tracker

多账户、多币种个人财务工具：把消费、储蓄与投资放进同一套可审计账本，并提供投资组合估值与周期表现。

Rust 服务端 `ft-server` 和命令行工具 `ft-cli` 位于 [rust](rust/)。Compose Multiplatform 为 Web、Android 和 iOS 提供界面。服务端保存账本，负责权限、来源、金额、关系、审计与收支汇总。各端接入范围见[功能地图](docs/feature-map.md)。

## 仓库目录

| 任务 | 入口 |
|---|---|
| 构建服务端与 CLI，查看数据库结构 | [Rust 工作区](rust/)、[数据库脚本](rust/schema/) |
| 开发 Web、Android 和 iOS | [Compose 工程](compose/)、[工程测试](compose/tests/) |
| 运行浏览器测试，查看历史验收材料 | [Web QA](qa/web/)、[演示截图](qa/evidence/) |
| 部署 API 与 Web | [Rust 镜像](rust/Dockerfile)、[Web 镜像与代理](deploy/)、[本地服务](compose.yaml)、[Render](render.yaml) |
| 维护仓库级脚本和设计稿 | [脚本](scripts/)、[设计工具](scripts/pen/) |

Gradle 编译前会用 [合同生成器](rust/scripts/gen-identity.py) 检查客户端代码。请在同一份检出目录中保留 `rust/` 和 `compose/`。

## 运行边界

服务端从 `FT_DATABASE_URL` 读取唯一的数据库地址。SQLite 使用文件和 WAL，PostgreSQL 连接使用 UTC 会话。空库初始化为版本 9。已有库按 [Rust 启动规则](rust/crates/ft-store/src/migrate.rs)校验。仅 Render 的 PostgreSQL 可从 Rust 版本 7 或 8 自动升级。首次从 Kotlin 切换时使用独立空库，保留原库。

## 环境准备

后端与 CLI 需要 Rust 和 Cargo。Compose 开发需要 JDK 21，Web 预览与测试还需要 Node.js 20.19 以上版本。构建和平台依赖见 [Compose 说明](compose/README.md)。PDF 解析和就绪检查需要随服务端分发的 PDFium。

## 启动后端与 Compose

从仓库根目录执行以下命令，使用仓库外的临时 SQLite 库。首次安装 PDFium 需要联网。要保留测试数据，请记下输出的目录。

```bash
cd rust
cargo build --locked -p ft-server -p ft-cli
scripts/install-pdfium.sh target/debug
data_dir="$(mktemp -d)"
echo "$data_dir"
FT_DATABASE_URL="sqlite://$data_dir/ledger.db?mode=rwc" \
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_BIND=127.0.0.1:18240 ./target/debug/ft-server
```

在另一个终端从仓库根目录检查服务。存活检查使用 `/healthz`，就绪检查还会访问数据库和解析进程。

```bash
curl -fsS http://127.0.0.1:18240/healthz
curl -fsS http://127.0.0.1:18240/readyz
export FT_SERVER_URL=http://127.0.0.1:18240
./rust/target/debug/ft-cli --help
```

改用 PostgreSQL 时，将上面的 `FT_DATABASE_URL` 换成专用空库连接串，例如 `postgresql://localhost/finance_tracker`。不要把凭据写入仓库。

### 部署限制

[Render 配置](render.yaml)引用 [Rust 镜像](rust/Dockerfile)。已有服务的构建目录、启动参数、数据库和切换检查见 [Render 部署](compose/README.md#render-部署)。[导入暂存](compose/README.md#导入账单)可显式选择本地内存或 R2。内存模式重启后需重新上传。Rust 的 R2 读写和重启恢复已用本地模拟服务验证，真实存储桶和生产环境尚未联调。

本机 Docker + PostgreSQL 部署使用根目录 `compose.yaml`，通过 Caddy 内部 CA 从固定局域网 HTTPS 地址访问，数据和凭据留在仓库外；根证书安装、备份和回滚见[本地 Docker + PostgreSQL](docs/deployment/local-docker-postgres.md)。该部署不适用于公网。

数据库连接由 [ft-store](rust/crates/ft-store/src/lib.rs) 创建。PostgreSQL 支持 TLS。部署前用目标连接串验证证书与连接策略，不能沿用旧后端的验证结果。

### 构建与预览客户端

以下命令从仓库根目录运行。两种 Web 预览按需选择。

```bash
python3 scripts/generate_ui_tokens.py
(cd compose && ./gradlew :shared:wasmJsTest --no-configuration-cache)
(cd compose && ./gradlew :webApp:wasmJsBrowserDistribution --no-configuration-cache)
(cd compose && ./gradlew :androidApp:assembleDebug --no-configuration-cache)
(cd compose && ./gradlew :shared:iosSimulatorArm64Test :shared:linkDebugFrameworkIosSimulatorArm64 --no-configuration-cache)
node qa/web/scripts/start-compose-demo.mjs
node qa/web/scripts/start-compose-offline-demo.mjs
```

Compose Web 后端连接预览使用 `node qa/web/scripts/start-compose-demo.mjs`；无 API 后端演示使用 `node qa/web/scripts/start-compose-offline-demo.mjs`。Compose Web QA 工具位于 `qa/web/`。Android/iOS 演示方式见 [`compose/README.md`](compose/README.md)，历史 UI 设计资料见 [`design/README.md`](design/README.md)。

本地 Compose 调试通过 `FT_API_PROXY_ORIGIN` 配置 API 代理；生产目标只接受 HTTPS。具体 target 和运行参数见 [`compose/README.md`](compose/README.md)。

Rust 命令行程序名为 `ft-cli`。构建、会话、在线查询、现金导入和操作结果查询见 [账本 CLI](compose/README.md#账本-cli)。后端运维、业务测试和通过 AI 操作账本时，优先使用 [finance-tracker CLI 技能](skills/finance-tracker/SKILL.md)。

## API 能力

登录后使用 `Authorization: Bearer <session-token>`。工作区请求使用当前会话及对应工作区标识，服务端验证权限。下表列出常用路径，前缀为 `/api/v1`，具体路由见 [ft-server](rust/crates/ft-server/src/main.rs)。

| 操作 | 入口 |
|---|---|
| 注册、登录、工作区和成员管理 | `/auth/*` |
| 管理账户和收支分类 | `/accounts`、`/accounts/by-id/{account_id}`、`/cash-categories` |
| 读取收支目录、列表、流水详情和来源 | `/cash-ledger/catalog`、`/cash-ledger/page`、`/cash-ledger/record`、`/cash-ledger/sources` |
| 记账、转账 | `/cash-records/commands`、`/cashflow/transfer/commands` |
| 上传、选择账户、预览、确认和查询结果 | `/cash-import/*` |
| 编辑收支、处理草稿与关联 | `/cash-mutations/*`、`/cash-records/{transaction_id}/draft` |
| 批量分类、查看删除影响和删除 | `/cash-projections/categories`、`/cash-projections/delete-impact`、`/cash-projections` |
| 投资查询与事件 | `/investment-events`、`/investment-portfolio` |
| 投资同步 | `/operations/sync` 仅用于投资，普通转账使用 `ft cash transfer` |

金额、数量、汇率和成本按对应接口传递十进制字符串。写请求遵守各自的版本与操作键要求。提交后断开连接时，先查询原操作结果，避免重复记账。

## 账单导入

向 Rust 上传账单后，按来源选择账户，查看预计保存的流水，再确认整份导入。处理明细单独说明重复、冲突和跳过原因。微信普通转账缺少收支方向时只跳过该行。账本版本变化后要重新预览。CLI 的分步操作和一步导入见[导入账单](compose/README.md#导入账单)，三端任务和待处理筛选见[导入功能地图](docs/import/feature-map.md)。

支持的来源包括：`alipay`、`wechat`、`icbc`、`icbc-debit`、`ccb-debit`、`icbc-asia`、`dfzq`、`ibkr`、`schwab`、`usmart-hk` / `usmart_hk`。交易所和 Polymarket 使用受控后端同步，不由客户端接触密钥。

新导入的流水保存账单原文。来源账户和组合支付的处理规则见[账单导入规格](openspec/specs/import/statement-import/spec.md)。独立账户变更立即生效。

## 安全与权限

- `FT_DATABASE_URL` 必须显式配置；不会回退到其他数据库或写第二份账本。
- `FT_WEB_ORIGIN` 列出允许跨域访问的来源，多个来源用逗号分隔。生产环境使用 HTTPS。
- 连接器凭据只从后端受控配置加载；不会出现在请求体、客户端 bundle 或错误响应中。
- 账单密码不写入日志、TokenStore、缓存或数据库。
- 账户有正式事实后只能停用，不能硬删；关系确认、事实删除和投影重建都保留审计语义。

## 开发与验证

```bash
python3 scripts/generate_ui_tokens.py
(cd compose && ./gradlew :shared:wasmJsTest --no-configuration-cache)
(cd compose && ./gradlew :webApp:wasmJsBrowserDistribution --no-configuration-cache)
(cd rust && cargo test --workspace --locked)
(cd rust && scripts/verify/run-all.sh)
git diff --check
```

Compose Android：

```bash
(cd compose && ./gradlew :androidApp:assembleDebug --no-configuration-cache)
```

Compose Web、Android、iOS 使用 `compose/` 下的 Compose Multiplatform 工程；浏览器自动化入口位于 `qa/web/`。仓库没有根级 npm workspace。

`run-all.sh` 默认只验证 SQLite。按 [Rust 验证说明](rust/scripts/verify/README.md) 准备本机专用 PostgreSQL 控制库，设置 `FT_TEST_POSTGRES_URL` 后运行 `scripts/verify/run-all.sh --pg`，每组使用独立临时库。另跑 `cash-page.py` 等单项脚本时，将服务端 `FT_DATABASE_URL` 和测试进程 `FT_TEST_POSTGRES_URL` 指向同一个专用空库，库名以 `_test` 结尾。

不要把测试指向业务库或非 `_test` 库名。项目规则、变更记录和当前行为事实源见 [`AGENTS.md`](AGENTS.md)、[`openspec/project-context.md`](openspec/project-context.md) 和 [业务能力规格导航](openspec/specs/README.md)。

现金导入的自包含实际格式样本、身份脱敏边界、独立金额期望及后端／真实浏览器回归命令见[导入回归夹具](docs/import/cash-import-fixtures.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [Compose 功能地图](docs/feature-map.md) | 产品总览、各模块页面与业务路径、实现证据和跨端待办 |
| [文档索引](docs/README.md) | 当前文档与 OpenSpec 导航 |
| [导入、关系与同步流程](docs/import/import-flow.md) | 现金/投资账单导入和连接器同步概览 |
| [现金流水：存储、展示与操作](docs/cash-ledger/cash-ledger.md) | 从业务对象到列表与统计、详情维护、分类／关联／删除及当前后端入口 |
| [现金账单导入](docs/import/cash-import-flow.md) | 从业务到后端执行、接口与数据、一致性机制的主阅读入口；内含详细参考导航 |
| [UI 设计约束](docs/shared/ui-design-rules.md) | Compose UI 实现与审查约定 |
| [OpenSpec](openspec/) | 行为规格、active changes 与归档 |
| [解析与行情参考](references/) | 账单格式、解析器与行情适配细节 |

账单源 onboarding、投资对账单和账单导出流程优先使用仓库内对应 skill；它们只负责领域工作流，不绕过 API 和客户端边界。
