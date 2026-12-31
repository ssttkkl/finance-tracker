This is a Kotlin Multiplatform project targeting Android, iOS, Web.

## 本地 Docker + PostgreSQL

仓库根目录的 `compose.yaml` 会构建 Rust 后端与 Compose Web，由 nginx 同源代理 `/api` 到后端，再由 Caddy 内部 CA 提供局域网 HTTPS。PostgreSQL 与 Caddy CA 数据保存在命名卷中。完整步骤、根证书安装、手工备份和回滚见[本地 Docker + PostgreSQL](../docs/deployment/local-docker-postgres.md)。

## Render 部署

```mermaid
flowchart LR
    A[确认目标服务和备份] --> B[在隔离环境验证数据库与暂存]
    B --> C[切换 API 镜像]
    C --> D{就绪检查}
    D -->|通过| E[发布同一提交的 Web 并验证登录与查账]
    D -->|失败| F[保留原服务与原库]
```

### 将已有 API 服务切换到 Rust

先在 Render 控制台按公开域名找到实际提供 API 的 Web Service，记录当前提交、服务设置和数据库备份。若服务由 Blueprint 管理，检查 [render.yaml](../render.yaml) 中的名称与现有服务一致，预览变更时确认更新的是目标服务。手工创建的服务按下表修改。保存配置可能触发部署，先在独立环境验证，安排停写后再切换。

| Render 设置 | Rust 服务使用的值 |
|---|---|
| 分支与运行环境 | 确认 `main` 已包含目标提交，选择 Docker |
| Root Directory | 留空，使用仓库根目录 |
| Dockerfile Path | `./rust/Dockerfile` |
| Docker Build Context | `./rust` |
| Docker Command | 留空，由镜像入口执行 `ft-server`。清除旧的 Kotlin 启动命令及迁移命令 |
| Health Check Path | `/healthz` |
| 监听地址 | `FT_BIND=0.0.0.0:8080` 和 [`PORT=8080`](https://render.com/docs/web-services#port-binding) |

[Blueprint 更新](https://render.com/docs/blueprint-spec)会忽略标为 `sync: false` 的变量。逐项检查现有服务的 Environment，密钥只能在受保护的配置中填写。

- `FT_DATABASE_URL` 指向专用 PostgreSQL，使用 `postgresql://` 或 `postgres://`。同区域部署优先使用 [Render 内网地址](https://render.com/docs/postgresql-creating-connecting)。首次从 Kotlin 切换时创建独立空库，原库不动。账号、账本和系统配置不会自动复制。新库需重新注册并配置管理员。内网连接可设置 `sslmode=require` 强制加密，Render 内网自签证书不支持 `verify-full`。
- `FT_WEB_ORIGIN` 填写实际 Web 站点的 HTTPS 来源。移除旧的 `FT_HOST` 与 `FT_ADMIN_EMAILS`，按[系统配置](#账本助手与系统配置)设置 `FT_ADMIN_USER_IDS` 和 `FT_CONFIG_SECRET`。
- 按[导入账单](#导入账单)配置暂存。生产使用 `FT_IMPORT_STAGING_BACKEND=r2` 和独立的 `FT_R2_PREFIX`。上线前另验真实桶的写入、读取、清理和到期行为。

### 数据库启动与恢复

Rust 只读取 `FT_DATABASE_URL`。PostgreSQL 连接固定使用 `public`，部署账号需要该 schema 的建表和版本记录读写权限，以及相应业务表的读写权限。平台[自动提供 RENDER](https://render.com/docs/environment-variables)，本地不要手动添加。

| 启动条件 | 结果 |
|---|---|
| 专用空库 | 在一个事务中建立版本 9 基线 |
| 当前版本 | 复用数据，不改写版本时间 |
| `RENDER=true` 的 PostgreSQL，已有 Rust 版本 7 或 8 | 版本 7 先新增 `system_settings`，再从版本 8 为 `workspace_memberships` 增加默认开启的导入自动配对和版本字段，升至 9。整个过程在同一事务锁内完成，部署账号需能修改成员表结构 |
| 其他环境的旧版 PostgreSQL、任意旧版 SQLite、Kotlin 库、未知版本或升级步骤不完整 | 停止启动，保留原库 |

`storage_schema_lock_failed` 表示启动锁获取失败，先检查并发部署或长事务。锁等待上限为 10 秒。`storage_schema_migration_failed` 表示结构升级失败，检查表结构和权限。`storage_schema_mismatch` 表示版本或库不符合启动条件。升级步骤失败会回滚，排查后重新启动。禁止直接修改 `ft_schema_version`。升级前保留可还原的独立备份。

切换后检查两个端点。将 `FT_API_ORIGIN` 设为目标 API 的公开 HTTPS 来源，末尾不带斜杠。

```sh
curl -fsS "${FT_API_ORIGIN}/healthz"
curl -fsS "${FT_API_ORIGIN}/readyz"
```

第一项应返回 `ok` 状态，第二项应返回 `ready` 和预期的数据库版本。只有旧的 `/health` 返回 `ok` 时，检查服务域名、构建目录、部署提交和启动日志。就绪检查还会验证数据库连接和解析进程，不覆盖 R2 或模型访问。

开放写入前，用同一提交的 Web 验证登录、工作区和预期收支。失败时保留现场，恢复配套的服务、Web 和原库连接。若新库已经接收写入，先停写并保存两边数据，查清增量后再决定如何恢复。

## Render Compose Web 部署

Gradle 编译前会读取 `rust/` 中的合同和生成器。Render Static Site 的 **Root Directory** 留空，**Build Command** 设为 `./compose/build-wasm-web.sh`，**Publish Directory** 设为 `compose/webApp/build/dist/wasmJs/productionExecutable`。构建脚本会下载并校验 Azul Zulu JDK 21 GA 版本，再执行 Compose Web 的 Wasm 浏览器分发任务；下载的 JDK 缓存到 Render 提供的 `$XDG_CACHE_HOME`。

在 Static Site 的 **Environment** 中设置 `FT_API_ORIGIN`，填写后端公开的 HTTPS 地址，例如 `https://finance-api.onrender.com`。共享模块通过 BuildKonfig 把它编译进客户端。不要填写 API 密钥或其他凭据。Web 部署脚本在变量未设置或留空时使用 `http://127.0.0.1:8000`，访问者的浏览器会请求自己设备上的服务。线上部署务必显式配置。

后端用 `FT_WEB_ORIGIN` 列出允许访问 API 的站点，例如 `https://finance-tracker.onrender.com`。多站点用逗号分隔。未设置或留空时关闭跨源访问。任一地址不合法会阻止后端启动并报告 `config_invalid_web_origin`。两项配置都只接受来源地址，不能含用户信息、路径、查询或片段。HTTP 仅限带显式端口的 `localhost`、`127.0.0.1` 或 RFC1918 私有 IPv4 地址。局域网 Web 仍需使用 HTTPS。

站点必须发送 `Cross-Origin-Opener-Policy: same-origin` 与 `Cross-Origin-Embedder-Policy: require-corp`，加密缓存才能在跨源隔离环境中使用 OPFS 与 `SharedArrayBuffer`；Render Blueprint 在 `render.yaml` 声明这两个响应头，本地预览也发送相同的头。缺少隔离头时缓存初始化失败，登录与浏览会报错，不能把该配置当作可选优化。修改环境变量或响应头后选择重新构建并部署。

## 部署后排查

1. 在浏览器开发者工具的 Console 搜索 `[Finance Tracker runtime]`。启动记录包含 Git 提交 SHA、安全上下文、跨源隔离、`SharedArrayBuffer`、Web Locks 和 OPFS 能力。也可在 DevTools 的 Local Storage 读取 `finance-tracker:runtime-diagnostics`。记录包含当前页的启动和最近事件，刷新时重新开始。
2. 找到 `auth_response`，检查 `operation`、`status` 和 `requestId`。也可以在 Network 的响应头查看 `X-Request-ID`。登录及会话返回 `200` 后若仍无法进入账本，先检查启动记录中的 `crossOriginIsolated` 和 `sharedArrayBuffer`，再查看 `[Finance Tracker diagnostic]` 中的应用错误码。
3. 在 Render API 服务的 Logs 搜索 `request_id=<X-Request-ID>`。`http_request` 包含路由模板、状态、耗时和后端版本，`http_failure` 包含响应前未处理的 panic 类型和脱敏 Rust 调用帧。Web 记录全局异常类别及可识别的脚本位置。
4. 如果浏览器没有收到响应，先在 Network 检查请求目的地、跨源响应和连接状态。如果响应来自托管平台或代理，可能没有应用生成的请求 ID。

Render 提供 Web 构建和后端运行所需的 `RENDER_GIT_COMMIT`。本地 Web 构建从 Git 读取提交 SHA，其他后端部署可在运行时设置 `FT_RELEASE` 为 40 位 Git SHA。默认在后端标准输出记录请求。自定义 `RUST_LOG` 时需启用 `ft_server::diagnostics=info`。诊断保存在浏览器或后端标准输出，无需第三方账号。Render 默认变量见 [Render 环境变量说明](https://render.com/docs/environment-variables)。

## Sentry 错误上报

建议为 API（Rust）和 Web（Browser JavaScript）各建一个 Sentry 项目。后端在 Render API 服务的运行环境设置 `FT_SENTRY_DSN`，Web 在 Render Static Site 的构建环境设置 `FT_WEB_SENTRY_DSN` 并重新构建。Web DSN 是公开的客户端密钥，可随静态产物发布。请使用项目的 DSN，API Token 用途不同。

| 来源 | 上报事件 | 可用定位信息 |
| --- | --- | --- |
| Rust API | 响应前未处理的 panic | Git SHA、请求 ID、路由模板、状态码、脱敏 Rust 调用帧 |
| Wasm Web | 启动能力缺失、脚本加载或全局运行错误、认证 5xx 及无 HTTP 状态的认证未知错误 | Git SHA、固定错误类别、可识别的脚本位置，以及认证响应中可读的请求 ID |

在 Sentry Issues 查看事件后，用 `request_id` 到 API 服务日志查找同一次请求。Web 启动或本地缓存故障可能没有请求 ID。已知认证 4xx 可在原本地诊断和服务端访问日志中查看。

API 使用 HTTPS 项目 DSN。本机测试可使用 127.0.0.1 的 HTTP 接收端。发送队列满时丢弃事件，不阻塞响应。配置留空时该端不上报。API 可撤掉变量并重启，Web 可撤掉变量并重新构建。接入停用用户信息和 IP 推断，也不采集请求内容、浏览器回放或性能追踪。网络接收方仍能看到连接来源 IP，可在 Sentry 项目隐私设置开启 **Prevent Storing of IP Addresses**。

Wasm 通过 Rust 服务上传账单、生成预览和确认导入。客户端不在 Worker 中解析账单或生成提交内容。发布时仍需保留 `cash-import-worker/`，投资展示和请求封装依赖此模块。带内容指纹的脚本和 Wasm 可长期缓存，`client.mjs` 每次加载时重新验证缓存。

## 本地 Compose demo

在仓库根目录运行：

```sh
node qa/web/scripts/start-compose-demo.mjs
```

命令会构建 Wasm production distribution，并启动本地 SPA 预览，默认地址为 <http://127.0.0.1:5186/>；按 `Ctrl+C` 停止。预览服务器把同源 `/api/*` 请求转发到 Rust 后端，默认目标为 `http://127.0.0.1:18240`，因此需要 API 流程时请另行启动后端。可用 `FT_API_PROXY_ORIGIN=http://127.0.0.1:<端口>` 指向本机其他 API 端口，或用 `FT_COMPOSE_PREVIEW_PORT=<端口>` 更改 demo 端口。构建依赖需要镜像时，可通过 `FT_GRADLE_INIT_SCRIPT=/本机路径/gradle-mirror.init.gradle` 提供仓库外 Gradle init script。

需要无需 API 服务器的 Compose 演示时，在仓库根目录运行 `node qa/web/scripts/start-compose-offline-demo.mjs`。它通过构建环境变量 `FT_COMPOSE_DEMO_MODE=true` 和空的 `FT_API_ORIGIN` 生成共享模块的 `ComposeBuildConfig`，并启动不提供 API 代理的静态服务，默认地址为 <http://127.0.0.1:5186/>；正式 API 预览仍使用上面的 `node qa/web/scripts/start-compose-demo.mjs` 命令。演示初始进入固定合成用户和工作区，收支、分类、投资、邀请和工作区数据均由进程内仓库提供，改动在进程结束后重置；导入流程提供内置合成账单。演示模式不会读取真实登录凭据或请求 API 服务器；字体等静态资源仍可从配置的 CDN 加载。Compose Web Playwright 与预览服务位于 `qa/web/`，可在该目录运行 `npm ci`，再执行 `npx playwright install chromium` 安装浏览器，随后运行 `npm run test:node` 和 `npm run test:e2e`。Node 工具集合包含真实 DOM 的平台语义生命周期回归，也需要 Chromium；PR 检查执行该完整集合。已有 Chrome 时也可设置 `PLAYWRIGHT_CHROME_PATH` 指向浏览器可执行文件。注册、收支详情和月度汇总等在线用例会注册合成用户并写入账本。运行前请通过 `FT_API_PROXY_ORIGIN` 指向使用临时测试库的本机 Rust 服务。

PR 的 `Compose Web E2E` check 运行完整浏览器套件，使用临时 SQLite 数据库和本机 Rust 后端，包含同源代理注册流程；沿用单 worker 和零自动重试。浏览器统一使用 `zh-CN` 和 `Asia/Shanghai`，使现有 `+08:00` 夹具及日历断言不依赖宿主时区；此套件不代表多时区或夏令时端到端验收。CI 先构建后端，并用 `node qa/web/scripts/start-compose-demo.mjs --build-only` 构建、校验 Web 产物并记录源码指纹，不启动预览服务；随后由 Playwright 再次校验指纹并管理自己的预览服务。本地也可使用 `--build-only` 预先完成冷构建。报告、失败 trace/截图及构建、后端和浏览器日志作为 `compose-web-e2e` artifact 保留 7 天，临时数据库不上传。完整 E2E 的首次 CI 耗时以实际运行结果为准。

本地 demo 启动器会对 Compose 源码、构建配置、相关环境值和实际服务产物计算指纹；输入或产物与上次构建不一致时会强制重新执行 Gradle 任务，并在启动服务前确认构建期间输入未变化。Playwright 每次通过独立端口启动预览服务，不复用已运行的 demo；设置 `FT_COMPOSE_PREVIEW_PORT` 时若端口被占用会显式失败，避免测试静默连到旧包。

Android、iOS 和 Web 都从共享模块的 BuildKonfig 读取 `FT_COMPOSE_DEMO_MODE` 与 `FT_API_ORIGIN`。演示模式默认关闭；API 地址默认为空。Android 可在仓库根目录运行 `cd compose && FT_COMPOSE_DEMO_MODE=true ./gradlew :androidApp:installDebug` 安装演示包。iOS Debug 构建也使用同一环境变量，Swift 入口仅在 `#if DEBUG` 下读取演示模式开关。可通过 `cd compose && FT_COMPOSE_DEMO_MODE=true xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug -destination 'generic/platform=iOS Simulator' build` 构建 iOS 演示包。Android、iOS Release 和仓库生产 Web 构建都会强制使用正式数据图。构建需连接 API 的原生包时，通过构建环境变量设置地址，例如 `FT_API_ORIGIN=http://localhost:18240 ./gradlew :androidApp:installDebug` 或 `FT_API_ORIGIN=http://localhost:18240 xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug -destination 'generic/platform=iOS Simulator' build`。Compose Web 本地预览在变量为空时使用预览站点 origin，再由本地代理转发 `/api/*` 请求。

UI 页面结构和样式以共享 Compose 实现为准；业务行为与验收位于 `openspec/specs/`，token 位于 `openspec/specs/shared/design-system/tokens/`。Compose Web 及其 QA 工具位于 `compose/webApp` 和 `qa/web/`。

iOS 的 SQLCipher 4.20.0 由 Kotlin SwiftPM 导入及 Xcode 的本地 `KotlinMultiplatformLinkedPackage` 链接；首次构建需下载官方 XCFramework。版本固定在 Gradle catalog、生成包和 `compose/.swiftpm-locks/`，不需要 CocoaPods。修改 Swift 包依赖后，在 `compose/` 执行 `XCODEPROJ_PATH="$PWD/iosApp/iosApp.xcodeproj" ./gradlew :shared:integrateLinkagePackage`，核对生成包、Xcode 工程及锁文件一并提交。当前 Kotlin 2.4.20 的 SwiftPM 集成仍为 Alpha，升级时须重跑真实驱动测试和最终 Xcode 构建。该依赖用于内部加密驱动。三端接入情况与构建验证见[在线客户端任务](../openspec/changes/archive/2026-12-29-compose-online-client/tasks.md)。
Compose Web 在应用脚本与 Wasm 加载期间先显示居中 Logo 呼吸动画，首个 Compose 内容帧绘制后自动撤下；减少动态效果时显示静止 Logo。Wasm 启动前按实际能力检查运行要求，不支持时显示浏览器升级提示、四种主流浏览器的最低版本和 iPhone/iPad 系统要求，不继续下载应用包；版本依据见 [Kotlin 官方兼容说明](https://kotlinlang.org/docs/wasm-configuration.html#browser-versions)。JS 开发目标不要求 WasmGC。启动层不提供下载百分比，也不改变应用内字体和会话恢复加载态。

* [/iosApp](./iosApp/iosApp) contains an iOS application. Even if you’re sharing your UI with Compose Multiplatform,
  you need this entry point for your iOS app. This is also where you should add SwiftUI code for your project.

* [/shared](./shared/src) is for code that will be shared across your Compose Multiplatform applications.
  It contains several subfolders:
  - [commonMain](./shared/src/commonMain/kotlin) is for code that’s common for all targets.
  - Other folders are for Kotlin code that will be compiled for only the platform indicated in the folder name.
    For example, if you want to use Apple’s CoreCrypto for the iOS part of your Kotlin app,
    the [iosMain](./shared/src/iosMain/kotlin) folder would be the right place for such calls.

### Running the apps

Use the run configurations provided by the run widget in your IDE's toolbar. You can also use these commands and options:

- Android app: `./gradlew :androidApp:assembleDebug`
- Web app:
  - Wasm target (faster, modern browsers): `./gradlew :webApp:wasmJsBrowserDevelopmentRun`
  - JS target (slower, supports older browsers): `./gradlew :webApp:jsBrowserDevelopmentRun`
- iOS app: open the [/iosApp](./iosApp) directory in Xcode and run it from there.

### 共享接口

注册、登录、读取会话和退出使用 [Rust 身份合同](../rust/crates/ft-contracts/identity.json)。Cargo 构建时生成 Rust 类型、服务端路由和 CLI 操作。修改合同后在仓库根目录执行 `python3 rust/scripts/gen-identity.py`，同时提交生成的 Kotlin 类型与调用文件。Gradle 会在编译前执行 `--check`，缺少或过期的文件会阻止编译。

登录与注册返回 `token`、用户和工作区列表。会话读取不返回令牌。Web、Android 和 iOS 共用同一套身份请求。[收支分页合同](../rust/crates/ft-contracts/cash-ledger.json) 使用同一生成命令。Rust 的 `POST /api/v1/cash-ledger/page` 按 `x-ft-workspace-id` 读取当前工作区。首次按序号定位返回 `snapshot`，后续定位用 `expected_snapshot` 传回。账本版本变化时重新请求首屏。同一工作区的 `GET /api/v1/cash-ledger/catalog` 返回收支账户、分类目录和交易及关联选项。正式 Compose 收支页使用这两个接口。`POST /api/v1/cash-ledger/members` 按 `projection_id` 返回当前条目的流水、行版本与确认状态。`POST /api/v1/cash-ledger/sources` 用相同参数读取这些流水已保存的来源字段、组成项和关联。`POST /api/v1/cash-ledger/record` 用 `transaction_id` 读取单笔流水、公共条目、问题和编辑权限。详情页通过这三个请求显示当前流水和账单原文。条目有变化时，点击重试会重新获取整笔详情。前台通过 `GET /api/v1/ledger/version` 读取整数版本，变更时刷新列表和目录。

记账时可先新建账户。Compose 使用 `POST /api/v1/accounts`，携带 `x-ft-workspace-id`、`Idempotency-Key` 和正文 `{"name":"零钱","type":"cash","currencies":["CNY"]}`。按原键重试只返回创建时的结果，当前账户从 `GET /api/v1/accounts/by-id/{id}?view=cash` 读取。重名时可改名后重新提交。

修改和删除使用 `PATCH` 或 `DELETE /api/v1/accounts/by-id/{id}`，沿用工作区与操作键请求头。正文传 `expected_revision`，修改时另传 `patch`，可包含 `name`、`active`、`currencies`。先停用并解除引用才能删除。

导入时用 `POST /api/v1/cash-import/accounts/currency-requirements` 补齐币种。通过导入上下文查看各来源所需币种。补币种请求必须带工作区请求头，查询参数只允许同一工作区的 `workspace_id`，不接受批次 ID。请求体至多 65,536 字节，`items` 包含 1 至 100 项，每项传独立的 `idempotency_key`、字符串 `account_id`、`expected_revision` 和 `currencies`。账户和操作键各自唯一。格式错误整批拒绝，修订过期只影响该账户。

普通记账用 `POST /api/v1/cash-records/commands`。工作区、账户和操作分别由 `x-ft-workspace-id`、`X-FT-Account-IDs` 和 `Idempotency-Key` 指定。账户需已启用并支持所选币种，建账户时可用 `currencies` 指定币种列表。响应中断后，按原键查询 `GET /api/v1/cash-mutations/receipts/by-key?key=...`。只传一次 `key`，按查询参数编码。操作键限 1 至 255 个可见 ASCII 字符，可含内部空格。收据的 `status` 为 `failed` 时没有入账，账户恢复后仍需重新发起保存。

`POST /api/v1/cash-records/commands` 只接收单笔记账。直接保存独立草稿用 `PATCH /api/v1/cash-records/{transaction_id}/draft`，携带 `x-ft-workspace-id` 和 `Idempotency-Key`，请求体可写为 `{"expected_revision":1,"patch":{"note":"午餐"}}`。使用相同操作键重试时保持流水、修订和补丁不变。收据表示原操作结果，`current_record_status` 表示当前详情可用、已删除或暂时无法获取。正式 Compose 通过维护计划保存草稿或转正式。直接保存不能更改草稿状态。

内部转账使用 `POST /api/v1/cashflow/transfer/commands`，账户头按转出、转入顺序列出两个 ID，以逗号分隔。同币种只填转出金额，换汇同时填写两端金额。列表将双端合成一笔，净额为零。查看时关闭“隐藏 0 元流水”。

### Running tests

Use the run button in your IDE's editor gutter, or run tests using Gradle tasks:

- Android 主机测试用 `./gradlew :shared:testAndroidHostTest`。先[准备 Rust 双库响应](../rust/scripts/verify/README.md#android-主机测试)，全量测试另需投资响应和服务。
- Web tests:
  - Wasm target: `./gradlew :shared:wasmJsTest`
  - JS target: `./gradlew :shared:jsTest`
- iOS tests: `./gradlew :shared:iosSimulatorArm64Test`

真实 Keychain 集成测试使用单独模式。先用 `xcrun simctl list devices available` 选定测试模拟器，并手动启动；在 `compose/` 运行 `./gradlew -PledgerKeychainTests=true :shared:iosSimulatorArm64Test --device <UDID> --rerun`。该模式只运行依赖系统 Keychain 的仓储、缓存工厂及独立清理用例，关闭 standalone 并使用仅测试二进制内的授权声明；不改变应用授权。普通模式保留纯 ID 校验，排除需要系统服务的 Keychain 类，因此普通单测通过不能写成 Keychain 验证通过。Kotlin 2.4.20 的 SwiftPM 仅为默认测试任务配置动态库路径，两个模式复用同一测试二进制；升级工具链须复跑两种模式。

Android 密钥仓储使用系统 Keystore 的不可导出 AES 密钥包装独立数据库密钥，包装记录留在 `noBackupFilesDir`。真实系统回归位于 `AndroidLedgerKeyVaultTest`：手动启动指定 QA 模拟器后，在 `compose/` 运行 `ANDROID_SERIAL=<serial> ./gradlew -Pandroid.testInstrumentationRunnerArguments.class=com.finance.tracker.AndroidLedgerKeyVaultTest :shared:connectedAndroidDeviceTest`。测试只使用合成范围；`testAndroidHostTest` 中的密钥交付测试不能代替 Keystore 验证。`AndroidLedgerStorageLeaseTest` 验证独立范围的文件租约，可用同一 class 参数选择；其中 app_process 独立进程探针需 API 26 以上，其余系统回归不因此整类排除。范围摘要复用共享实现，关闭结果不确定时继续阻止同范围打开。

Android 内部加密驱动固定官方 SQLCipher Android 4.20.0、SQLDelight Android driver 2.4.1 和 AndroidX SQLite 2.7.1。`AndroidEncryptedSqlDriverTest` 用实际引擎验证精确文本、加密回滚日志、错钥保旧、初始化清理、关闭确认失败和 24 MiB 文本读回，可按上述方式选择该类。官方 AAR 的四种 ABI 原生库及完整第三方声明随 APK 提供；静态 16 KiB 对齐检查不代表已执行相应页大小的设备验证。

Android 使用 Keystore 和 SQLCipher，默认目录为应用的 `noBackupFilesDir/ledger-cache`。本地加密存储按服务地址、使用者和工作区隔离，保存未决记账操作和助手对话。关闭存储只释放资源，退出或撤权时清理对应数据。最后一个会话清空后删除数据库和密钥。

同一 `FinanceApiClient` 串行处理登录令牌的读写和条件删除。会话重试绑定发起请求的凭据和服务地址，迟到的 401 或退出响应只能清理仍匹配原请求的令牌。

内部 `LedgerSessionDirectory` 只保存范围引用、current 与发布代次，原生限定当前单应用进程，Web 通过同源短锁执行 CAS。登录结果固定同次响应身份及凭据；内部绑定操作 ticket 的登录／注册入口在请求前核服务地址和代次，响应后在原凭据互斥内重验代次及请求令牌，再保存响应令牌，避免旧响应覆盖后来已成功的登录。身份发布在原凭据互斥内保存绑定记录，再发布 current 并读回核对。工厂在真实范围租约内登记／移除引用；独立 `LedgerCacheErasure` 处理无需成功开库的坏材料清理，失败须保留同一资源所有者重试。应用默认清理入口强制原操作 ticket，在取得真实租约后核对代次；过期操作只释放原租约，已完成擦除的旧对象只重试释放。内部 `LedgerSessionCacheCleanup` 按原操作、使用者及仍可访问的工作区选取固定目标，失败保留原擦除对象；不会清理其他使用者，也不会在重试时加入新登记范围。在线记账按登录会话清理恢复记录，详见[在线记账的中断恢复](../openspec/changes/archive/2026-12-29-compose-online-client/design.md#在线记账的中断恢复)。

正式客户端启动时通过服务端恢复身份，校验工作区并清理已失去权限的本地范围。发送失败时显示“网络异常”。收支列表、记账恢复和正式账单导入均不下载完整账本。导入预览和确认通过 Rust 服务执行。账本助手通过 Rust 在线查账，设备保存本机对话和文件。

`createFinanceTrackerGraph` 的真实会话仓库记录最近一次经服务端核验的使用者摘要。退出时先按发起时的令牌快照撤销会话，再推进原服务地址的目录代次以封闭迟到恢复、关闭当前恢复对象释放租约，最后按空保留集合清除该使用者的全部本地范围；未核验过身份时不删除任何范围。令牌撤销与缓存清理分别执行，缓存失败保留原擦除对象供同一使用者再次退出重试，并以带原令牌错误的退出失败保留诊断。会话类请求（启动恢复、刷新、工作区选择与创建等）返回 401 时，只清除该请求所用令牌的在线记账恢复记录。同一加密库仍有其他会话时保留其数据和密钥，最后一个会话清空后再删除密钥。在线收支读取遇到令牌失效时退出旧会话，失去工作区权限时清空原列表并刷新可访问工作区。

### 时区与日期

客户端在请求中传入设备时区，Rust 负责按当地日期筛选流水和按月汇总。助手读取设备上下文时，Android 使用 java.time 检查时区，iOS 使用 kotlinx-datetime，Web 使用 Intl。Android 最低支持 API 24，应用启用核心库脱糖。

Dependency notices are packaged as `files/third-party/calendar-third-party-notices.txt` in Compose resources. Before distributing Android binaries, provide the corresponding source and notices required for the exact desugared-library artifact and its build; the linked upstream source reference alone does not establish that release obligation. Application publication is outside the current development validation.

### Static analysis

The Kotlin business modules (`business-contracts`, `business-domain`) run ktlint and detekt. JVM/Android targets use detekt with type resolution; common and platform source sets are checked per configured target.

- ktlint: `./gradlew :backend:ktlintCheck :business-contracts:ktlintCheck :business-domain:ktlintCheck`
- detekt: `./gradlew :backend:detektMain :backend:detektTest`; business targets such as `:business-domain:detektMetadataCommonMain`, `:business-domain:detektJvmMain`, `:business-domain:detektAndroidHostTest`, `:business-domain:detektJsMain`.

`shared` is intentionally outside this gate because it contains Compose UI; Compose rules and Android Lint are not enabled. ktlint formatting rules are limited to unused imports, trailing spaces and final newline until the migrated code is reformatted.

## 账本助手与系统配置

系统管理员在独立的 `/admin` 页面配置模型，无需加入工作区。普通用户打开这个地址时回到当前账本，尚未选择工作区时显示工作区选择页。工作区管理员不会自动获得系统权限。

先注册，再从已登录的 `GET /api/v1/auth/session` 响应读取自己的 `user.id`。部署方核实身份后，将这个 ID 加入 `FT_ADMIN_USER_IDS` 并重启服务。刷新会话后，系统管理员可在 Web 侧边导航打开「系统配置」。模型调用、配置保存与自检都在 Rust 服务中执行。

| 变量 | 用途 |
|---|---|
| `FT_ADMIN_USER_IDS` | 逗号分隔的系统管理员用户 ID 列表；缺失时无人能修改系统配置 |
| `FT_CONFIG_SECRET` | 至少 32 字符的加密密钥，用于落库保存上游凭据；缺失时服务照常启动，但面板的密钥字段只读并提示需配置该变量 |

面板按「账本助手 → 连接 / 高级」组织，两个二级分类分别放连接信息与容量参数：接口形式（OpenAI Chat Completions、Anthropic Messages、Gemini）、接口地址与「完整请求地址」开关、模型名、密钥、上下文窗口、回复上限、额外余量、回合签名密钥。每项改动即时回写，同一时刻只有一套配置生效，下一次推理请求即使用新值。

接口地址填 base URL，服务端按所选协议拼接路径；打开「完整请求地址」后按填写的地址原样请求。模型名可手动填写；展开候选列表才会读取上游模型目录，读取失败不影响手填。「测试连接」发送一次最小真实请求（`Reply OK`），失败时保留上游原文；清除密钥是需要单独点击的显式动作。

模型连接仅从系统配置读取。未配置时助手接口返回 503 和 `assistant_unavailable`。登录并选择工作区后可运行 `ft assistant policy` 查看上下文预算和技能版本。缺少容量参数或预留空间不足时只关闭自动压缩。

`POST /api/v1/ledger-assistant/inference` 使用当前登录会话和工作区，允许仅查看成员查询。它只代理推理，普通记账仍通过原命令及收据接口。服务端日志记录请求路径、状态和耗时。客户端保留设备上的对话，供应商是否留存请求由所选服务和配置决定。

三端和服务端只使用 `assistant-skills-v3`。模型通过 `read_skill` 发现记账、查流水与详情、查收支汇总、分析与导出四个流程及共享英文 `ft-api` 手册，通过 `run_script` 按资源路径执行流程脚本或运行内联 JavaScript。账户、分类、流水和汇总由 Rust 在线查询。脚本读取期间及保存结果前检查账本版本。记账脚本只能提议一张草稿，只有用户在确认卡确认后，客户端才会提交写入。`send_file` 负责发送脚本产出的文件。推理和压缩请求都带 `context_version=1`。获取策略失败、能力不匹配或缺少版本及历史大小上限时，客户端不发送对话。

报告支持 CSV、Markdown 和纯文本，发出的附件正文随本机对话固定保存 30 天，卡片可直接保存，过期后保留消息及文件名。完整文件、逐行读取和工具详情留在本机，显式返回的有界脚本结果可进入下一次模型请求。Web 构建的 QuickJS Worker 和 Wasm 由锁定的 npm 依赖生成，并在首次运行脚本时加载。

请求可提供应用语言和设备 IANA 时区。服务端从可信当前时间计算当地日期，并在当前回合的工具续跑中沿用。默认使用进程内随机签名密钥。多实例或需要跨重启保持既有回合日期时，在面板「高级」里设置独立的高熵回合签名密钥（32 至 256 字符）。密钥变更后，旧凭据无法验证时客户端会清除它，并等待用户手动继续。客户端与服务端需同步更新。当前对话保留原确认卡和未决操作，旧格式对话无法接续。

支持会话压缩的客户端先用同一工作区请求 `GET /api/v1/ledger-assistant/inference` 获取预算，再在模型调用前检查历史。未配置模型容量时仍执行 HTTP 字节预算。压力触发后先缩短过大的工具结果，再摘要较旧的已闭合历史。原始消息和结果保存在本机。模型使用仍在窗口内的历史、裁剪后保留的片段及摘要。明确超长且未收到正文或工具片段时，该模型调用最多自动重试一次。摘要请求没有可执行工具，服务器也不保存摘要或对话正文。

## 账本 CLI

CLI 是 `rust` 里的 `ft-cli`（与 `ft-server` 同一构建产物）：

```bash
cd rust
cargo build --release -p ft-cli
./target/release/ft-cli --help
```

通过 `--server URL` 或 `FT_SERVER_URL` 指定服务地址。远端使用 HTTPS，本机环回地址也支持 HTTP。注册和登录时，建议从标准输入读取密码。也可用 `--password`，但参数可能出现在进程列表或命令历史中。

`ft-cli auth status` 查看会话。服务地址、登录令牌和当前工作区保存在本机明文文件 `~/.config/ft/cli.json`，可用 `FT_CLI_STATE` 指定仓库外的路径。Unix 下新写入的文件仅当前用户可读写。不要分享此文件。会话到期后请重新登录。

脚本查询账本时使用 `--json` 并检查退出码。失败时读取标准输出中的 `error.code`。例如，另一进程切换工作区后，旧工作区的查询会返回 `workspace_access_denied`。先用 `ft-cli auth status --json` 查看当前选择，再决定是否切换。

工作区、成员或邀请操作返回 `result_unknown` 时，先运行 `ft-cli workspace list` 刷新当前选择。成员变动可再用 `ft-cli workspace member list` 查看。创建邀请时丢失的令牌无法查询。不要自动重试这些操作。遇到 `state_read_failed` 时，请检查本机会话文件的路径、权限和内容，终端会保留原文件。

用 `ft-cli workspace list` 查看 ID，再用 `ft-cli workspace use ID` 切换工作区。可用 `current` 查看当前选择，用 `rename --name NAME` 改名，删除时需传 `delete --confirm-name NAME`。管理成员时使用 `workspace member list`、`set-role USER_ID --role ROLE` 或 `remove USER_ID`。管理员用 `workspace invite create --role viewer` 或 `--role editor` 创建邀请。受邀人用 `workspace invite preview TOKEN` 查看，登录后用 `workspace invite accept TOKEN` 加入。邀请令牌只交给受邀人。

```bash
ft-cli auth register --email me@example.com --password-stdin < "$PASSWORD_FILE"
ft-cli workspace create --name 我的账本
ft-cli account create --name 零钱
ft-cli ledger version
ft-cli ledger pages --section cash_transactions --limit 20
ft-cli import preview ~/账单/微信.xlsx --account-id 1
```

### 账户与转账

用 `ft-cli account list --json` 查看账户 ID，用 `ft-cli account show "$ACCOUNT_ID" --json` 查看账户资料和分币种余额。余额只统计已入账且尚未删除的流水。多账户支付按各自分摊额计算。已确认是同一笔付款或退款的金额只计一次，其他等额分项分别计算。明确的账户间转账影响余额，其他导入的转入和转出不计入。未发生交易的币种不列余额。

```sh
ft-cli cash transfer --from-account "$FROM" --to-account "$TO" \
  --amount 5.80 --from-currency CNY --to-currency CNY \
  --date 2026-11-26 --time 04:00 --workspace "$WORKSPACE_ID" --json
```

转出金额填正数，时间按 UTC 传入。跨币种时另传 `--to-amount` 指定实际到账金额。同币种传入此项会报错，不会入账。结果不明时按下方记账规则查看原收据。

### 记账与查看流水

`ft-cli account create --name 零钱` 默认支持 CNY。多币种账户可用 `ft-cli account create --name 外币卡 --currency USD --currency HKD`，只启用列出的币种。已有账户用 `ft-cli account add-currency 12 --currency CNY` 追加，保留其他币种。CLI 和 Compose 创建普通账户时都会提交工作区和操作键，修改或删除还要提交当前账户修订。其他人先改过账户时，请重新读取再操作。

创建普通账户或追加币种后，如果连接中断或响应不完整，CLI 会用原操作键查一次收据。确认已保存时返回原操作结果。若仍无法确定，命令以非零状态退出，`--json` 返回 `error.code=result_unknown` 和 `error.operation_id`。请保留操作 ID，用 `account list` 或 `account show ID` 查看当前账户和币种，避免重复提交。

```sh
ft-cli cash add --account "$ACCOUNT_ID" --amount -12.30 --currency CNY \
  --occurred-at 2023-06-12T08:00:00Z --type consumption --counterparty 商店 --note 午餐 --json
ft-cli cash record "$TRANSACTION_ID" --json
```

收入用 `income`，支出用 `consumption`。成功后用 `receipt.retained_transaction_id` 查看流水。每次记账生成独立的 `operation_id`。记账、转账或提交编辑时，即使收到 HTTP 响应，收据不完整、状态矛盾或错误无法证明未提交时，CLI 也会在当前进程按原操作 ID 查询一次收据，不自动重发。成功结果的 `receipt` 只包含对应的业务字段，不附带账户修改字段或旧账户汇总。若返回 `result_unknown`，保留操作 ID，先查看收支列表，避免重复记账。没有跨进程恢复命令。

### 查询收支

```sh
ft-cli cash list --timezone Asia/Shanghai --account "$ACCOUNT_ID" --limit 20 --json
ft-cli cash summary --timezone Asia/Shanghai --account "$ACCOUNT_ID" --json
```

列表返回工作区、账本版本和 `page`。汇总按月和币种列出筛选范围内的全部收支及待处理笔数。两条命令都可传 `--workspace ID` 校验当前工作区。未指定时区时按 UTC 查询。在线查询不返回 `offline` 或 `synced_at`。

继续翻页时保留筛选条件和时区，传 `--cursor` 和上页的 `page.next_cursor`。也可用 `--start-index 20 --ledger-seq "$SEQ"` 从第 21 笔继续。版本发生变化时从头读取。用 `ft-cli cash list --help` 查看可用的筛选条件。

用 `ft-cli cash show "$PROJECTION_ID" --json` 查看单笔收支。把列表中 `projection_id` 的完整值传给命令。结果中的 `evidence` 包含主流水、组成流水、已确认关联、其他关联提示、退款时间线和资金调拨依据。要看原始账单字段，请把对应的流水 ID 传给 `cash record`。

### 编辑收支和处理关联

先运行 `ft-cli cash record "$TRANSACTION_ID" --json`，从 `record` 取流水 ID 和版本，从 `record.entry` 取收支 ID 和版本。下面的示例修改备注。用实际 ID 和版本替换示例值，版本在输入文件中为整数。金额字段用十进制字符串。

```json
{
  "intent": "edit_entry",
  "transaction_id": "42",
  "expected_revision": 1,
  "entry_id": "e-42",
  "expected_entry_revision": 1,
  "patch": {"note": "买菜"}
}
```

```sh
ft-cli cash edit --input "$EDIT_FILE" --json
ft-cli cash plan "$PLAN_ID" --json
ft-cli cash commit "$PLAN_ID" --review "$PLAN_REVISION" --json
```

`edit` 仅预览，`plan` 用于再次查看。确认结果符合预期且 `can_commit` 为 true 后，再用原 `plan_id` 和 `plan_revision` 提交。计划过期或流水有变化时，重新查看流水并预览。结果不明时，CLI 在当前进程查询一次收据，仍不明确会返回操作 ID。

已有建议时，先用 `{"intent":"maintain_relations","transaction_id":"42","expected_revision":1,"patch":{}}` 生成预览。把预览的 `plan_id` 和 `items[].preview_item_id` 传给 `ft-cli cash plan "$PLAN_ID" --item "$ITEM_ID" --json`。从 `relation_choices` 读取建议和允许的操作。在输入文件里加入 `"relation_choices":[{"suggestion_id":"实际建议标识","action":"accept"}]`，有多个备选时在同一对象里指定选中的 `candidate_id`。拒绝建议用 `ignore`。再运行 `cash edit`，检查新的预览，按新计划和版本提交。

要把退款关联到消费，用 `ft-cli cash candidates "$TRANSACTION_ID" --kind refund_offset --json` 查询。可传 `--keyword`、`--account`、`--date-from`、`--date-to`、`--timezone`、`--amount` 和 `--cursor`。从目标流水的 `component_choices` 中选择实际支付项。预览文件的 `intent` 用 `maintain_relations`，`relation_additions` 放一个对象，包含 `kind`、`target_transaction_id`、`expected_target_revision`、`anchor_component_id` 和 `target_component_id`。沿用上面的预览和提交流程。

### 删除收支

用 `ft-cli cash list --json` 取得收支 ID `page.items[].projection_id` 和账本版本 `ledger_seq`。先查看影响，确认所选收支、其中的流水和涉及的关联组数量后再删除。选择或版本过期时，重新查看账本。返回 `result_unknown` 时先查看最新列表，避免重复操作。

```sh
ft-cli cash delete "$PROJECTION_ID" --ledger-seq "$SEQ" --json
ft-cli cash delete "$PROJECTION_ID" --ledger-seq "$SEQ" --confirm --json
```

可连续传入多个收支 ID。已确认的转账会同时删除两端。操作成功后返回 `deleted`、新的 `projection_version` 和实际影响数量。

### 管理收支分类

分类变动或删除操作返回 `result_unknown` 时，请先刷新分类目录和收支列表，查看实际结果。查询影响返回 `protocol_error` 时，请勿据此确认删除。重复设置相同分类且没有实际修改时，账本版本保持不变。

用 `ft-cli category list --json` 获取目录和版本。创建、编辑和排序后使用返回的新 `revision`。编辑时可传 `--parent ID` 或 `--root`，清空说明用 `--clear-description`。同级排序支持 `before`、`after`、`last` 和 `before_target --target ID`。

```bash
ft-cli category create --name 餐饮 --revision "$REVISION" --json
ft-cli category edit "$ID" --name 吃饭 --revision "$REVISION" --json
ft-cli category reorder "$ID" --direction last --revision "$REVISION" --json
ft-cli category impact "$ID" --json
```

删除前查看子分类数和受影响的流水笔数。先处理子分类。确认删除时，将上一步的 `revision`、`category_revision`、`direct_usage_count` 依次传给下面三个参数。若版本或笔数变化，重新查看影响。

```bash
ft-cli category delete "$ID" --revision "$REVISION" --category-revision "$CATEGORY_REVISION" --usage "$COUNT" --confirm --json
```

给已有收支设置分类时，用 `ft-cli cash list --json` 查看收支 ID 和账本版本 `ledger_seq`。直接使用 `projection_id`，例如 `ft-cli cash categorize "$PROJECTION_ID" --ledger-seq "$SEQ" --category "$ID" --json`。可连续传入多个收支 ID。要清除分类，将 `--category "$ID"` 换成 `--clear`。任一选择过期时整批停止。分类命令可指定 `--workspace ID` 校验当前工作区。JSON 结果中的版本号是十进制字符串，笔数是数字。

### 导入账单

单来源可直接指定账户。多文件或多来源导入与 Compose 的三个步骤对应。CLI 和 Compose 均可保留缺少账户的草稿。各入口只能确认本入口生成的预览。在线预览只列预计保存项，重复和跳过项单独分页。服务端按显示时区汇总整批预览的逐月收支。单笔详情按需返回原始行、资金分摊和可编辑字段。已识别组合支付的新流水可逐项填写金额和账户，金额填齐后合计必须与原流水一致。在原会话重新打开预览时可恢复账户选择、分摊和整笔修改。在线预览可将新流水留作草稿，也可撤销这项选择。仅含一条流水的条目可按整笔编辑引用重新预览，修改不会覆盖来源原文。账本版本变化后，即使只是账户改名，也需要重新预览。在线计划按操作键确认，原会话可查询实际收据。会话过期后，本人仍可在同一工作区用收据 ID 或原操作键读取已保存的收据。收据按正式流水、草稿、重复、跳过分别计数，刷新账本只更新当前待确认数量。本人可按收据分页读取逐行结果。读取本次待确认时，账本分页请求的 filters 传入 `import_receipt_id`、`confirmation_status="pending"` 和 `hide_zero_amount="false"`，不再传流水 ID 列表。三端导入入口使用在线任务，演示仍使用合成数据。已有流水修改和多成员关联尚未完成迁移。

| 页面动作 | 命令 | 结果 |
|---|---|---|
| 选择文件 | `ft-cli import prepare ~/账单/微信.xlsx ~/账单/支付宝.csv` | 返回 `preparation_id` 和 `sources`，每组有引用、名称、笔数和建议账户 ID |
| 选择对应账户 | `ft-cli import preview --preparation-id "$PREPARATION_ID" --map s1=12 --map s2=34` | 返回预览 ID 和将保存的流水 |
| 预览后确认整份导入 | `ft-cli import confirm "$BATCH_ID"` | 返回收据和保存结果 |

新导入的流水随附账单原文，预览不会返回整行原文。表格有同名列时整批停止。单个上传文件与整批解析后原文各自受 `FT_IMPORT_MAX_UPLOAD_BYTES` 限制，默认 64 MiB。单份解析结果最多 25 MiB，包含文件、账户选择和预览在内的整个会话最多 128 MiB。超过任一限制时请减少文件或缩短单份账单的日期范围后重试。原预览保持不变。

服务端按 `FT_IMPORT_STAGING_BACKEND` 选择暂存方式。两种方式都保留解析结果、账户选择和预览，不保留上传文件的完整字节、文件名或密码。会话默认保留 1800 秒，可用 `FT_IMPORT_STAGING_TTL_SECONDS` 设置为 1 到 1800 秒。追加文件和重新预览沿用原到期时间。后台默认每 30 秒按每页 100 份清理过期内容，分别由 `FT_IMPORT_STAGING_SWEEP_SECONDS` 和 `FT_IMPORT_STAGING_SWEEP_PAGE_SIZE` 设置。

- 本地开发用 `memory`，同时设置 `FT_IMPORT_STAGING_ALLOW_MEMORY=1`。服务重启后需重新上传。
- 生产用 `r2`。设置 `FT_R2_ENDPOINT` 为不带路径、查询或片段的 HTTPS 地址，另设 `FT_R2_BUCKET`、`FT_R2_ACCESS_KEY_ID` 和 `FT_R2_SECRET_ACCESS_KEY`。`FT_R2_REGION` 默认为 `auto`，`FT_R2_PREFIX` 默认为 `cash-import`。凭据需要能列出该前缀下的对象，读取对象及元数据，条件创建和删除对象。不同环境使用独立的桶或前缀。重启后连接原数据库和存储桶即可在原期限内继续。暂存格式变化时需要重新上传。

本地内存暂存的序列化内容总计最多 256 MiB。发布新版本时短暂保留旧版本，两份都占用容量。收到 `import_session_capacity_exceeded` 时可以稍后重试。

工行信用卡按银行实际入账的金额和币种导入。例如交易为人民币、入账为美元，账户只需支持这笔入账对应的美元，预览和余额也按美元显示。交易和入账两组字段都保留在账单原文里。

账户缺少币种时，预览和一步导入都会停止。`missing_currencies` 按账户列出 `account_id`、`name` 和缺少的 `currencies`。用 `account add-currency` 补齐后，重新传入 `--preparation-id` 及账户映射。改选账户时继续使用原来的 `--batch-id`。

按实际返回的引用和账本账户 ID 填写映射。明确选择优先于可靠预选。`--account-id` 仅限一个来源。未选择账户且没有可靠建议时，预览保留草稿。可以用 `ft-cli import preview --batch-id "$BATCH_ID" --map s1=12` 补选，也可以在入账后补齐草稿。缺少本方账号的建行借记卡或工行信用卡流水按文件保留草稿。工行借记卡仍须提供能识别唯一卡号的文件。

预览返回 `batch_id`、`total`、`items`、`next` 和已选账户。单来源使用 `account_id`，多来源使用 `mappings`，都未选时省略这两个字段。预览和 `review` 的每一项用字符串 `amount` 和币种代码 `currency` 表示金额，例如 `{"amount":"-28","currency":"USD"}`。列表排除重复和跳过项。组合支付账户已选好但金额无法分摊时，保留一笔待分摊草稿。用返回的预览 ID 翻页或确认。

```bash
ft-cli import review "$BATCH_ID" --limit 50 --after 0
ft-cli import confirm "$BATCH_ID" --idempotency-key "$KEY"
```

`review` 只翻看预计保存的流水。同一订单出现在多份文件中，财务信息和原文字段集合一致时只导入一笔。文件修改时间齐全且互不相同时采用最后修改的文件，否则按 `prepare` 的文件参数顺序采用最后一份。账单中有异常行时，只跳过该行，其余正常导入。`processing` 在 `issue` 中说明原因，包括交易号、时间、金额、币种、收支方向或行结构异常。缺少必需列或文件无法读取时，需重新提供文件。要看跳过、重复或冲突的原因，用 `ft-cli import processing "$BATCH_ID" --limit 50 --after 0` 查看每一行的处理结果。两个列表各自用上一页的 `next` 作为下一页的 `--after`。

同一订单再次导入，若金额、币种、账户、时间、类型及支付组成一致，预览会列出实际变化。更新行带原流水的 `transaction_id`。`changes` 按字段给出 `before` 和 `after`，原文的独有变化按列名放在 `changes.source_payload`。账号、付款方式等敏感内容只标明 `changed=true`，可在有权限的详情中核对。确认后 `updated` 统计更新笔数，`inserted` 只统计新增。收支保留手填内容，金额不重复计算。

`import preview` 和 `import review` 在有建议的行返回 `row_ref` 和 `relations` 数组。同一建议共用 `suggestion_id`。`kind` 区分退款抵扣 `refund_offset`、转账 `transfer_pair` 和同笔支付 `payment_mirror`。`members` 用 `row_ref` 指向本次新增行，用字符串 `transaction_id` 指向已有流水。`action=accept` 表示随导入确认。`action=defer` 只保存这条建议，已确定的其他关联仍生效。建议变化后需要重新预览。

若 `relations[].review_together` 为 `true`，这条同笔消费或退款合并只供核对。按 `suggestion_id` 去重，导入后从收支详情整组处理。不要把这类标识传给 `--decide`。

处理独立建议时，使用 `ft-cli import preview --batch-id "$BATCH_ID" --decide "$SUGGESTION_ID=accept"` 查看预计合并结果。`defer` 保留待确认建议，`ignore` 关闭建议。可以重复传入 `--decide` 处理不同建议。

两笔已有收支的手填值不同时，`relations[].conflict_fields` 列出冲突字段名。此时接受建议会返回 `common_field_conflict`。仍可确认原批次，导入后在流水详情选择保留的值。

返回改账户时用 `ft-cli import preview --batch-id "$BATCH_ID" --map s2=56`。只改指定来源，其余选择不变，无需重新上传。改选成功后使用新的 `batch_id`。服务端拒绝改选时原预览仍保留。预览结果与 `--account-id` 或任一 `--map` 不一致时，CLI 返回 `import_preview_invalid`，请重新准备文件。准备 ID 和预览 ID 不能混用。

`import confirm` 成功后直接返回 `receipt_id`、`batch_id`、`inserted`、`updated`、`drafts` 和 `ledger_seq`。`import run` 在 `confirm` 中返回同一结构。原操作重试或查回时，字段、笔数和版本与首次确认完全相同。暂存过期后仍可找回已提交的收据。

确认时不能换账户或传入账本版本。文件、账本变化或预览过期时，重新准备并预览。确认响应中断或收据不完整时，CLI 会按原操作键查询一次。仍无法确定时，错误结果中会列出 `batch_id` 和 `operation_id`。使用 `ft-cli import confirm "$BATCH_ID" --idempotency-key "$OPERATION_ID"` 继续。未指定操作键时，同一批次默认使用同一个键。若返回 `mutation_idempotency_conflict`，说明这个键已用于其他操作或批次，本次确认被拒绝。请先检查原操作和批次，不要直接换键重发。

`ft-cli import run ~/账单/微信.xlsx --account-id 1` 会直接确认入账。也可以用 `ft-cli import run --preparation-id "$PREPARATION_ID" --map s1=12 --map s2=34` 直接导入准备好的文件。未映射行也会直接保存为草稿。命令在确认前核对准备 ID、账户选择和批次状态，仅读取映射摘要。检查失败时停止，不能把返回的批次直接用于确认。

脚本可用 `ft-cli --json import preview "$FILE"` 获取结构化结果。失败时命令以非零状态退出，标准输出只有一个 JSON 对象。`error.code` 表示原因，`error.parameter` 提示缺少的参数，`error.next_action` 给出可用的处理方法。已选账户缺少币种时，详情保留在顶层。若错误码为 `result_unknown`，请按上文的方法用原批次和原操作键查询，避免再次执行一步导入。

现金流水必须明确记录为账单导入、手工记账或手工转账。已有库的适用版本见[数据库启动与恢复](#数据库启动与恢复)。

Compose 通过 `:client-operations` 读取在线收支目录、列表和详情。Rust 的 `POST /api/v1/cash-import/context` 接受创建批次时的 `session_id` 和工作区请求头，返回当前文件、来源和建议账户。文件或预览变化后仍使用同一会话，但确认只能使用最新预览的批次 ID。`selected_account_id` 表示上次选择，`suggested_account_id` 表示当前建议。共享导入任务读取摘要的 `can_commit` 判断是否允许确认。提交前保存会话、计划、修订和原操作键，重启时先向服务端查询结果，只有明确允许重试时才能重发原请求。导入任务绑定当前会话，切换用户或工作区后重新创建。

追加或替换单个文件使用 `POST /api/v1/cash-import/files`，以 multipart 提交 `metadata` 和 `file`。元数据包含 `session_id`、`expected_session_revision`、`client_file_ref` 和 `extension`。密码放在正文的 `password` 字段，替换时增加 `replacing_file_ref`。移除用 `POST /api/v1/cash-import/files/remove`，传会话、当前修订和 `file_ref`。最多保留 20 份文件。追加可并发，替换和移除要使用最新修订。

在线文件状态为 `ready`、`password_required` 或 `failed`。缺密码和密码错误分别返回 `import_password_required` 和 `import_password_invalid`。有效文件保留，未就绪的文件需单独替换或移除后才能预览。复用相同文件引用追加只会读到原结果，重试密码请显式替换。请求失败时按原会话查询，内部错误可凭错误编号和处理阶段排查。

### 运行 Rust 账单解析服务

Docker 镜像已包含 PDFium。直接运行二进制时，在 `rust` 执行 `scripts/install-pdfium.sh target/debug`，发布构建改用 `target/release`。分发时将动态库与 `pdfium-notices` 一起放在 `ft-server` 旁。脚本校验固定版本的 SHA-256，支持 Linux 和 macOS 的 ARM64、x86-64。也可通过 `FT_PDFIUM_LIBRARY_PATH` 指定可信动态库的绝对路径。启动前和访问 `/readyz` 时都会检查能否加载该库。

服务先通过表格开头或工行 PDF 首页识别渠道。没有匹配或同时匹配多个渠道时返回 `import_channel_unrecognized`，请重新选择银行或支付平台导出的原始账单。表头探测最多查看前 128 行，CSV 和工作表的表头预算为 256 KiB。旧 XLS 的目录与表头引用的共享字符串也有 256 KiB 读取上限，非标准导出可能无法识别。PDF 只在首页前 65,536 个字符内识别，确定渠道后继续解析所有页面。

PDF、XLS、XLSX 在独立进程解析，`FT_PARSE_TIMEOUT_MS` 默认 60000，范围为 1 至 60000 毫秒。超时返回 `worker_timeout`。在线文件的密码随正文传递。CLI 自动从工行文件名提取“密码”后的数字，上传时用 `X-FT-PDF-Password` 传递，不转发原文件名或跟随上传重定向。反向代理应隐藏该请求头，禁止记录上传正文。

服务端与命令行位于 `rust/`。Rust CLI 使用本机状态文件保存令牌和工作区信息。Kotlin 侧保留 Compose 客户端和尚在迁移的业务计算。

---

Learn more about [Kotlin Multiplatform](https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html),
[Compose Multiplatform](https://kotlinlang.org/compose-multiplatform/),
[Kotlin/Wasm](https://kotl.in/wasm/)…

We would appreciate your feedback on Compose/Web and Kotlin/Wasm in the public Slack channel [#compose-web](https://slack-chats.kotlinlang.org/c/compose-web).
If you face any issues, please report them on [YouTrack](https://youtrack.jetbrains.com/newIssue?project=CMP).

## CLI 性能门禁

`client-operations-performance` 在独立 runner 上跑 Rust CLI 的冷进程场景：5 次预热 + 30 次采样取 p95，RSS 取 `/usr/bin/time` 高水位，预算与历史数值维护在 [budgets.json](client-operations/perf/budgets.json)（`rustCli` 为现行预算，`cli.*` 保留 Kotlin CLI 时期的实测与退役标记）。

从仓库根目录运行：

```bash
cd rust && cargo build --release -p ft-server -p ft-cli
scripts/install-pdfium.sh target/release
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="sqlite:///tmp/ft-perf/db.sqlite" FT_BIND=127.0.0.1:18193 \
  ./target/release/ft-server &
python3 scripts/perf/cli-bench.py --server http://127.0.0.1:18193 \
  --cli ./target/release/ft-cli --work /tmp/ft-perf/work --out /tmp/ft-perf/report.json
```

重标定用 `scripts/perf/recalibrate.py`（把两次实测报告写回 `budgets.json` 与 `cli-scenarios.json`）。Compose 侧的 Node 采集器随 Kotlin CLI 一并退役。

CI 基准固定 Ubuntu 26.04 x64 与 stable Rust。预算以 CI 报告为准，本机结果用于诊断；旧 Kotlin CLI 的实测数字保留在 `budgets.json` 的 `history` 里，供对照迁移收益。
