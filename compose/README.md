This is a Kotlin Multiplatform project targeting Android, iOS, Web.

## 本地 Docker + PostgreSQL

仓库根目录的 `compose.yaml` 会构建 Kotlin 后端与 Compose Web，由 nginx 同源代理 `/api` 到后端，再由 Caddy 内部 CA 提供局域网 HTTPS。PostgreSQL 与 Caddy CA 数据保存在命名卷中。完整步骤、根证书安装、手工备份和回滚见[本地 Docker + PostgreSQL](../docs/deployment/local-docker-postgres.md)。

## Render Compose Web 部署

在 Render 创建 Static Site 时，将 **Root Directory** 设为 `compose`，**Build Command** 设为 `./build-wasm-web.sh`，**Publish Directory** 设为 `webApp/build/dist/wasmJs/productionExecutable`。构建脚本会下载并校验 Azul Zulu JDK 21 GA 版本，再执行 Compose Web 的 Wasm 浏览器分发任务；下载的 JDK 缓存到 Render 提供的 `$XDG_CACHE_HOME`。

在该 Static Site 的 **Environment** 中设置 `FT_API_ORIGIN`，值为后端公开的 HTTPS origin，例如 `https://finance-api.onrender.com`。共享模块会通过 BuildKonfig 在构建时把它编译进 Android、iOS 和 Web 客户端；它是公开配置，不要放 API 密钥或其他凭据。值只填写 origin，不带 `/api`、路径或查询参数。Compose Web 部署脚本在变量未设置或留空时会保留现有默认值 `http://127.0.0.1:18240`。部署到 Render 时，如果不设置该变量，站点访问者的浏览器会请求访问者自己设备上的 `127.0.0.1:18240`，而不是 Render 后端；线上使用时应设置后端的公开 HTTPS origin。后端服务还需设置 `FT_WEB_ORIGIN` 为 Compose 站点 origin（例如 `https://finance-tracker.onrender.com`），以允许该站点通过 CORS 访问 API。站点必须发送 `Cross-Origin-Opener-Policy: same-origin` 与 `Cross-Origin-Embedder-Policy: require-corp`，加密缓存才能在跨源隔离环境中使用 OPFS 与 `SharedArrayBuffer`；Render Blueprint 在 `render.yaml` 声明这两个响应头，本地预览也发送相同的头。缺少隔离头时缓存初始化失败，登录与浏览会报错，不能把该配置当作可选优化。修改环境变量或响应头后选择重新构建并部署。

## 部署后排查

1. 在浏览器开发者工具的 Console 搜索 `[Finance Tracker runtime]`。启动记录包含 Git 提交 SHA、安全上下文、跨源隔离、`SharedArrayBuffer`、Web Locks 和 OPFS 能力。也可在 DevTools 的 Local Storage 读取 `finance-tracker:runtime-diagnostics`。记录包含当前页的启动和最近事件，刷新时重新开始。
2. 找到 `auth_response`，检查 `operation`、`status` 和 `requestId`。也可以在 Network 的响应头查看 `X-Request-ID`。登录及会话返回 `200` 后若仍无法进入账本，先检查启动记录中的 `crossOriginIsolated` 和 `sharedArrayBuffer`，再查看 `[Finance Tracker diagnostic]` 中的应用错误码。
3. 在 Render API 服务的 Logs 搜索 `request_id=<X-Request-ID>`。`http_request` 包含路由模板、状态、耗时和后端版本，`http_failure` 包含意外异常的异常类型及脱敏 JVM 调用帧。Web 记录全局异常类别及可识别的脚本位置。
4. 如果浏览器没有收到响应，先在 Network 检查请求目的地、跨源响应和连接状态。如果响应来自托管平台或代理，可能没有应用生成的请求 ID。

Render 提供 Web 构建和后端运行所需的 `RENDER_GIT_COMMIT`。本地 Web 构建从 Git 读取提交 SHA，其他后端部署可在运行时设置 `FT_RELEASE` 为 40 位 Git SHA。诊断保存在浏览器或后端标准输出，无需第三方账号。Render 默认变量见 [Render 环境变量说明](https://render.com/docs/environment-variables)。

## Sentry 错误上报

建议为 API（Java）和 Web（Browser JavaScript）各建一个 Sentry 项目。后端在 Render API 服务的运行环境设置 `FT_SENTRY_DSN`，Web 在 Render Static Site 的构建环境设置 `FT_WEB_SENTRY_DSN` 并重新构建。Web DSN 是公开的客户端密钥，可随静态产物发布。请使用项目的 DSN，API Token 用途不同。

| 来源 | 上报事件 | 可用定位信息 |
| --- | --- | --- |
| Kotlin API | 进入通用异常处理的意外服务端错误 | Git SHA、请求 ID、路由模板、状态码、脱敏 JVM 调用帧 |
| Wasm Web | 启动能力缺失、脚本加载或全局运行错误、认证 5xx 及无 HTTP 状态的认证未知错误 | Git SHA、固定错误类别、可识别的脚本位置，以及认证响应中可读的请求 ID |

在 Sentry Issues 查看事件后，用 `request_id` 到 API 服务日志查找同一次请求。Web 启动或本地缓存故障可能没有请求 ID。已知认证 4xx 可在原本地诊断和服务端访问日志中查看。

配置留空时该端不上报。API 可撤掉变量并重启，Web 可撤掉变量并重新构建。接入停用用户信息和 IP 推断，也不采集请求内容、浏览器回放或性能追踪。网络接收方仍能看到连接来源 IP，可在 Sentry 项目隐私设置开启 **Prevent Storing of IP Addresses**。

Wasm 发布产物包含现金导入与现金流水查询的 Worker。计算调用共用带请求编号和任务名称的消息协议，以及启动、响应匹配和取消机制。导入 Worker 负责 CSV／XLSX 解析、核对输入及计算、按需读取、确认材料和结果归档准备。每个已认证账本会话单独持有流水查询 Worker，按缓存版本复用投影索引。加密缓存与预览共享内存使用同一组跨源隔离响应头。静态站点发布 `cash-import-worker/`，内容指纹目录下的脚本和 Wasm 可长期缓存，`client.mjs` 每次加载时重新验证缓存。已打开的页面可在断网时从浏览器缓存重建已加载的 Worker。

## 本地 Compose demo

在仓库根目录运行：

```sh
node compose/qa/web/scripts/start-compose-demo.mjs
```

命令会构建 Wasm production distribution，并启动本地 SPA 预览，默认地址为 <http://127.0.0.1:5186/>；按 `Ctrl+C` 停止。预览服务器把同源 `/api/*` 请求转发到 Kotlin 后端，默认目标为 `http://127.0.0.1:18240`，因此需要 API 流程时请另行启动后端。可用 `FT_API_PROXY_ORIGIN=http://127.0.0.1:<端口>` 指向本机其他 API 端口，或用 `FT_COMPOSE_PREVIEW_PORT=<端口>` 更改 demo 端口。构建依赖需要镜像时，可通过 `FT_GRADLE_INIT_SCRIPT=/本机路径/gradle-mirror.init.gradle` 提供仓库外 Gradle init script。

需要无需 API 服务器的 Compose 演示时，在仓库根目录运行 `node compose/qa/web/scripts/start-compose-offline-demo.mjs`。它通过构建环境变量 `FT_COMPOSE_DEMO_MODE=true` 和空的 `FT_API_ORIGIN` 生成共享模块的 `ComposeBuildConfig`，并启动不提供 API 代理的静态服务，默认地址为 <http://127.0.0.1:5186/>；正式 API 预览仍使用上面的 `node compose/qa/web/scripts/start-compose-demo.mjs` 命令。演示初始进入固定合成用户和工作区，收支、分类、投资、邀请和工作区数据均由进程内仓库提供，改动在进程结束后重置；导入流程提供内置合成账单。演示模式不会读取真实登录凭据或请求 API 服务器；字体等静态资源仍可从配置的 CDN 加载。Compose Web Playwright 与预览服务位于 `compose/qa/web/`，可在该目录运行 `npm ci`，再执行 `npx playwright install chromium` 安装浏览器，随后运行 `npm run test:node` 和 `npm run test:e2e`。Node 工具集合包含真实 DOM 的平台语义生命周期回归，也需要 Chromium；PR 检查执行该完整集合。已有 Chrome 时也可设置 `PLAYWRIGHT_CHROME_PATH` 指向浏览器可执行文件。完整端到端套件中的实时注册用例需要本地 Kotlin 后端通过 `FT_API_PROXY_ORIGIN` 可访问。

PR 的 `Compose Web E2E` check 运行完整浏览器套件，使用临时 SQLite 数据库和本机 Kotlin 后端，包含同源代理注册流程；沿用单 worker 和零自动重试。浏览器统一使用 `zh-CN` 和 `Asia/Shanghai`，使现有 `+08:00` 夹具及日历断言不依赖宿主时区；此套件不代表多时区或夏令时端到端验收。CI 先构建后端，并用 `node compose/qa/web/scripts/start-compose-demo.mjs --build-only` 构建、校验 Web 产物并记录源码指纹，不启动预览服务；随后由 Playwright 再次校验指纹并管理自己的预览服务。本地也可使用 `--build-only` 预先完成冷构建。报告、失败 trace/截图及构建、后端和浏览器日志作为 `compose-web-e2e` artifact 保留 7 天，临时数据库不上传。完整 E2E 的首次 CI 耗时以实际运行结果为准。

本地 demo 启动器会对 Compose 源码、构建配置、相关环境值和实际服务产物计算指纹；输入或产物与上次构建不一致时会强制重新执行 Gradle 任务，并在启动服务前确认构建期间输入未变化。Playwright 每次通过独立端口启动预览服务，不复用已运行的 demo；设置 `FT_COMPOSE_PREVIEW_PORT` 时若端口被占用会显式失败，避免测试静默连到旧包。

Android、iOS 和 Web 都从共享模块的 BuildKonfig 读取 `FT_COMPOSE_DEMO_MODE` 与 `FT_API_ORIGIN`。演示模式默认关闭；API 地址默认为空。Android 可在仓库根目录运行 `cd compose && FT_COMPOSE_DEMO_MODE=true ./gradlew :androidApp:installDebug` 安装演示包。iOS Debug 构建也使用同一环境变量，Swift 入口仅在 `#if DEBUG` 下读取演示模式开关。可通过 `cd compose && FT_COMPOSE_DEMO_MODE=true xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug -destination 'generic/platform=iOS Simulator' build` 构建 iOS 演示包。Android、iOS Release 和仓库生产 Web 构建都会强制使用正式数据图。构建需连接 API 的原生包时，通过构建环境变量设置地址，例如 `FT_API_ORIGIN=http://localhost:18240 ./gradlew :androidApp:installDebug` 或 `FT_API_ORIGIN=http://localhost:18240 xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug -destination 'generic/platform=iOS Simulator' build`。Compose Web 本地预览在变量为空时使用预览站点 origin，再由本地代理转发 `/api/*` 请求。

UI 页面结构和样式以共享 Compose 实现为准；业务行为与验收位于 `openspec/specs/`，token 位于 `openspec/specs/shared/design-system/tokens/`。Compose Web 及其 QA 工具位于 `compose/webApp` 和 `compose/qa/web/`。

iOS 的 SQLCipher 4.20.0 由 Kotlin SwiftPM 导入及 Xcode 的本地 `KotlinMultiplatformLinkedPackage` 链接；首次构建需下载官方 XCFramework。版本固定在 Gradle catalog、生成包和 `compose/.swiftpm-locks/`，不需要 CocoaPods。修改 Swift 包依赖后，在 `compose/` 执行 `XCODEPROJ_PATH="$PWD/iosApp/iosApp.xcodeproj" ./gradlew :shared:integrateLinkagePackage`，核对生成包、Xcode 工程及锁文件一并提交。当前 Kotlin 2.4.20 的 SwiftPM 集成仍为 Alpha，升级时须重跑真实驱动测试和最终 Xcode 构建。该依赖用于内部加密驱动，Apple 缓存工厂已完成组件组合验证，应用会话、原生索引和页面尚未接线，详见[离线账本任务](../openspec/changes/offline-first-ledger-import/tasks.md)。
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

### Running tests

Use the run button in your IDE's editor gutter, or run tests using Gradle tasks:

- Android tests: `./gradlew :shared:testAndroidHostTest`
- Web tests:
  - Wasm target: `./gradlew :shared:wasmJsTest`
  - JS target: `./gradlew :shared:jsTest`
- iOS tests: `./gradlew :shared:iosSimulatorArm64Test`

真实 Keychain 集成测试使用单独模式。先用 `xcrun simctl list devices available` 选定测试模拟器，并手动启动；在 `compose/` 运行 `./gradlew -PledgerKeychainTests=true :shared:iosSimulatorArm64Test --device <UDID> --rerun`。该模式只运行依赖系统 Keychain 的仓储、缓存工厂及独立清理用例，关闭 standalone 并使用仅测试二进制内的授权声明；不改变应用授权。普通模式保留纯 ID 校验，排除需要系统服务的 Keychain 类，因此普通单测通过不能写成 Keychain 验证通过。Kotlin 2.4.20 的 SwiftPM 仅为默认测试任务配置动态库路径，两个模式复用同一测试二进制；升级工具链须复跑两种模式。

Android 密钥仓储使用系统 Keystore 的不可导出 AES 密钥包装独立数据库密钥，包装记录留在 `noBackupFilesDir`。真实系统回归位于 `AndroidLedgerKeyVaultTest`：手动启动指定 QA 模拟器后，在 `compose/` 运行 `ANDROID_SERIAL=<serial> ./gradlew -Pandroid.testInstrumentationRunnerArguments.class=com.finance.tracker.AndroidLedgerKeyVaultTest :shared:connectedAndroidDeviceTest`。测试只使用合成范围；`testAndroidHostTest` 中的密钥交付测试不能代替 Keystore 验证。`AndroidLedgerStorageLeaseTest` 验证独立范围的文件租约，可用同一 class 参数选择；其中 app_process 独立进程探针需 API 26 以上，其余系统回归不因此整类排除。范围摘要复用共享实现，关闭结果不确定时继续阻止同范围打开。

Android 内部加密驱动固定官方 SQLCipher Android 4.20.0、SQLDelight Android driver 2.4.1 和 AndroidX SQLite 2.7.1。`AndroidEncryptedSqlDriverTest` 用实际引擎验证精确文本、加密回滚日志、错钥保旧、初始化清理、关闭确认失败和 24 MiB 文本读回，可按上述方式选择该类。官方 AAR 的四种 ABI 原生库及完整第三方声明随 APK 提供；静态 16 KiB 对齐检查不代表已执行相应页大小的设备验证。

Android 内部缓存工厂已组合范围租约、Keystore、SQLCipher 和完整快照存储，默认目录为应用的 `noBackupFilesDir/ledger-cache`。`AndroidLedgerFactCacheTest` 验证精确快照、范围隔离、现存库缺钥／错钥保旧、孤立边文件与路径拒绝、实际删除失败后重试、关闭不确定时的租约保留，以及打开后取消的清理。原生索引及应用登录／撤权、页面尚未接线，内部工厂不代表 Android 离线功能已可用。

`AndroidLedgerSnapshotSyncTest` 再将真实工厂与版本同步、本地分页组合，验证不变版本不下载、换版、失败保旧及 401／403 清除实际存储。HTTP 使用合成 MockEngine，不能替代后端集成、应用登录或断网重启的身份恢复验证。内部同步与本地浏览 owner 在尚未终结时用 close 保留加密事实和密钥，显式 clear／撤权才选择擦除；若已选择终结，close 只等待或重试该原动作。终结前先封闭读取，首次动作固定，取消不会提前释放仍在关闭的存储。旧保留关闭实例不能转为擦除后来新建的缓存。

同一 `FinanceApiClient` 对登录令牌的读取、写入及条件删除串行化；迟到的 401 或退出响应只清理仍匹配原请求的令牌。退出取消也完成条件清理，存储与远端双故障保留双方诊断。会话重试及 `KtorLedgerSnapshotSource` 在捕获后绑定原令牌与地址；恢复协调器可把同一快照用于会话、版本和整包读取，单参数 source 只在首次读取时捕获，实例不可跨登录复用。实际 Graph 地址为实例常量，不承诺任意可变 provider 的原子采集。该边界不协调采集期间的状态变化、多个客户端、浏览器标签页或页面状态；`FinanceApiCredentialLifecycleTest`、`LedgerCredentialSnapshotTest` 覆盖相应请求边界。

内部 `LedgerStorage` 将恢复身份与完整事实保存在同一加密库，复用 `SessionDto`，只保存原令牌的单向摘要。读出身份须同时匹配原令牌、服务地址、使用者和工作区，并已有完整快照。普通 `close()` 确认关库后保留材料并释放租约；`clear(scope)` 才擦除。同一旧实例只能重试首次选定的终结动作。三端 `existingOnly` 打开拒绝缺失或零字节主库，不创建替代数据库或密钥。

内部 `LedgerSessionDirectory` 只保存范围引用、current 与发布代次，原生限定当前单应用进程，Web 通过同源短锁执行 CAS。登录结果固定同次响应身份及凭据；内部绑定操作 ticket 的登录／注册入口在请求前核服务地址和代次，响应后在原凭据互斥内重验代次及请求令牌，再保存响应令牌，避免旧响应覆盖后来已成功的登录。身份发布在原凭据互斥内保存绑定记录，再发布 current 并读回核对。工厂在真实范围租约内登记／移除引用；独立 `LedgerCacheErasure` 处理无需成功开库的坏材料清理，失败须保留同一资源所有者重试。应用默认清理入口强制原操作 ticket，在取得真实租约后核对代次；过期操作只释放原租约，已完成擦除的旧对象只重试释放。内部 `LedgerSessionCacheCleanup` 按原操作、使用者及仍可访问的工作区选取固定目标，失败保留原擦除对象；不会清理其他使用者，也不会在重试时加入新登记范围。具体协议及平台边界见[缓存设计](../openspec/changes/offline-first-ledger-import/design.md#d10-缓存加密与登出清理)。

单次内部 `LedgerSessionRestoration` 默认委托三端正式工厂。服务端会话只把仍可访问的工作区作为活动项返回，已移除成员返回空活动项且不回写会话行；客户端仍要求活动项属于工作区列表。在线核验后先校验完整工作区范围，清理该用户已无权访问的缓存，再刷新活动工作区事实；离线恢复不据历史身份作撤权决定，仅认证请求的已识别网络失败才打开已有缓存。清理失败停止发布并保留原对象；关闭只完成已开始资源，不启动剩余删除。分页、现金账户、类型目录和分类目录共用原身份、令牌、目录代次和关闭围栏；目录读取不发请求，也不初始化投影索引。类型与子类型标签复用服务端同一共享生成器，分类每项使用目录版本并按父项名称重建路径；现金账户保留停用项和原币种转换，按账户编号排序。失败或取消仍保留资源，关闭先封闭迟到结果，再等待实际本地关闭。

`createFinanceTrackerGraph` 的真实会话仓库记录最近一次经服务端核验的使用者摘要。退出时先按发起时的令牌快照撤销会话，再推进原服务地址的目录代次以封闭迟到恢复、关闭当前恢复对象释放租约，最后按空保留集合清除该使用者的全部本地范围；未核验过身份时不删除任何范围。令牌撤销与缓存清理分别执行，缓存失败保留原擦除对象供同一使用者再次退出重试，并以带原令牌错误的退出失败保留诊断。会话类请求（启动恢复、刷新、工作区选择与创建等）返回 401 时，按该请求实际使用的令牌清除恢复记录绑定一致的全部本地范围；摘要匹配不猜测使用者，冷启动也可清除，新登录范围不会被旧拒绝选中。本地合成 401、登录失败、网络／协议错误及业务读取的 401 只清令牌或保留缓存。启动恢复已改由同一内部恢复对象执行：在线成功时刷新缓存但仍读服务端分页；仅在识别到网络失败并从加密恢复记录取得身份时，收支分页、现金账户、类型目录与分类目录才从本地读取，因此断网启动可浏览已缓存账本。工作区切换、登录／注册／接受邀请与退出会先关闭旧恢复对象；现金写入、账户和分类变更成功后会刷新请求发起时捕获的本地恢复对象；读取已提交收据恢复成功时也会刷新，并累计收据版本下限。刷新失败保留提交成功及安全诊断，暂时隐藏陈旧的本地读取，后续取得完整新事实后恢复；迟到旧响应不刷新新会话。始终本地读取、离线提示、详情与导入的离线能力以及更广页面 QA 仍未接入。真实平台工厂、协议回归和产品冒烟的具体范围见[实施证据](../openspec/changes/offline-first-ledger-import/tasks.md)。

内部 `restoreSessionWithOfflineFallback` 只对单次会话请求的已识别 I/O／超时读取缓存身份，明确 HTTP 拒绝、坏回包、凭据仓储故障及程序错误不回退。严格会话路径先取得响应头，拒绝正文断开仍保留 HTTP 状态及原诊断；普通写请求保持原 saved-response 和结果未知语义。该策略已与真实加密缓存组合。Web 默认引擎按本客户端实际 fetch Promise 拒绝及 Ktor 3.6.0 的直接异常桥识别传输故障，不按错误文本或任意原因链猜测；HTTP／凭据仓储错误与取消不转为离线资格。浏览器不能据此区分物理断网、DNS、TLS 或 CORS 拒绝。应用启动恢复与已知撤权清理已接入；离线运行期间的持续联网核验仍待接通。

### Local ledger calendar dependencies

The local ledger date-range helper uses `java.time` on Android, `kotlinx-datetime` 0.8.0-0.6.x-compat on iOS (matching the existing Ktor dependency; the new bridge uses `kotlin.time.Instant`) and `@js-temporal/polyfill` 0.5.1 on JS/Wasm. Android API desugaring is enabled in `androidApp` for minSdk 24. The accepted named-zone catalog is generated by `scripts/GenerateLedgerTimeZoneIds.java` using its pinned Temurin runtime; it contains names only. Platform timezone data still determines transitions. This helper is not yet wired to the ledger page.

Dependency notices are packaged as `files/third-party/calendar-third-party-notices.txt` in Compose resources. Before distributing Android binaries, provide the corresponding source and notices required for the exact desugared-library artifact and its build; the linked upstream source reference alone does not establish that release obligation. Application publication is outside the current development validation.

### Static analysis

The Kotlin backend and the pure business modules (`business-contracts`, `business-domain`) run ktlint and detekt. Backend and JVM/Android targets use detekt with type resolution; common and platform source sets are checked per configured target.

- ktlint: `./gradlew :backend:ktlintCheck :business-contracts:ktlintCheck :business-domain:ktlintCheck`
- detekt: `./gradlew :backend:detektMain :backend:detektTest`; business targets such as `:business-domain:detektMetadataCommonMain`, `:business-domain:detektJvmMain`, `:business-domain:detektAndroidHostTest`, `:business-domain:detektJsMain`.

`shared` is intentionally outside this gate because it contains Compose UI; Compose rules and Android Lint are not enabled. ktlint formatting rules are limited to unused imports, trailing spaces and final newline until the migrated code is reformatted.

## 账本助手与系统配置

账本助手的模型连接不再来自环境变量，而在实例级后台面板 `/admin` 配置。仅当登录邮箱出现在 `FT_ADMIN_EMAILS` 白名单内才会在 Web 端侧边导航看到该入口，也只有他们能打开该页面；它不是工作区角色，管理员也不必属于任何工作区。非管理员打开该地址会直接回到主页面，访问接口得到 403。

| 变量 | 用途 |
|---|---|
| `FT_ADMIN_EMAILS` | 逗号分隔的系统管理员邮箱白名单；缺失时无人能修改系统配置 |
| `FT_CONFIG_SECRET` | 至少 32 字符的加密密钥，用于落库保存上游凭据；缺失时服务照常启动，但面板的密钥字段只读并提示需配置该变量 |

面板按「账本助手 → 连接 / 高级」组织，两个二级分类分别放连接信息与容量参数：接口形式（OpenAI Chat Completions、Anthropic Messages、Gemini）、接口地址与「完整请求地址」开关、模型名、密钥、上下文窗口、回复上限、额外余量、回合签名密钥。每项改动即时回写，同一时刻只有一套配置生效，下一次推理请求即使用新值。

接口地址填 base URL，服务端按所选协议拼接路径；打开「完整请求地址」后按填写的地址原样请求。模型名可手动填写；展开候选列表才会读取上游模型目录，读取失败不影响手填。「测试连接」发送一次最小真实请求（`Reply OK`），失败时保留上游原文；清除密钥是需要单独点击的显式动作。

`FT_ASSISTANT_*` 系列环境变量已删除，不做自动迁移。升级后需在 `/admin` 重新配置连接；未配置时推理接口继续返回 `assistant_unavailable`，客户端文案不变。

`GET /api/v1/ledger-assistant/inference` 的取值随之变化：旧版本始终返回 200 与预算，现在未配置时返回 503 `assistant_unavailable`，客户端据同一文案提示暂不可用。

`POST /api/v1/ledger-assistant/inference` 使用当前登录会话和工作区，允许仅查看成员查询。它只代理推理，普通记账仍通过原命令及收据接口。服务端日志记录请求路径、状态和耗时。客户端保留设备上的对话，供应商是否留存请求由所选服务和配置决定。

客户端协商 `assistant-skills-v3` 后，模型通过 `read_skill` 发现记账、查流水与详情、查收支汇总、分析与导出四个流程及共享英文 `ft-api` 手册，通过 `run_script` 按资源路径执行流程脚本或运行内联 JavaScript。查询沿用现有设备端账本接口。记账脚本只能提议一张草稿，只有用户在确认卡确认后，客户端才会提交写入。`send_file` 负责发送脚本产出的文件。服务端仍接受 v1、v2 和原消息数组格式。

报告支持 CSV、Markdown 和纯文本，发出的附件正文随本机对话固定保存 30 天，卡片可直接保存，过期后保留消息及文件名。完整文件、逐行读取和工具详情留在本机，显式返回的有界脚本结果可进入下一次模型请求。Web 构建的 QuickJS Worker 和 Wasm 由锁定的 npm 依赖生成，并在首次运行脚本时加载。

v2 和 v3 请求可提供应用语言和设备 IANA 时区。服务端从可信当前时间计算当地日期，并在当前回合的工具续跑中沿用。默认使用进程内随机签名密钥。多实例或需要跨重启保持既有回合日期时，在面板「高级」里设置同一个独立的高熵回合签名密钥（32 至 256 字符）。密钥变更后，旧凭据无法验证时客户端会清除它，并等待用户手动继续。先部署支持 v3 的服务端，再更新客户端。

支持会话压缩的客户端先用同一工作区请求 `GET /api/v1/ledger-assistant/inference` 获取预算，再在模型调用前检查历史。未配置模型容量时仍执行 HTTP 字节预算。压力触发后先缩短过大的工具结果，再摘要较旧的已闭合历史。原始消息和结果保存在本机。模型使用仍在窗口内的历史、裁剪后保留的片段及摘要。明确超长且未收到正文或工具片段时，该模型调用最多自动重试一次。摘要请求没有可执行工具，服务器也不保存摘要或对话正文。

## 账本 CLI

CLI 通过本地 npm 包安装为 `ft`。构建使用 JDK 21，运行使用 Node.js 26.2.0 或更新版本。

```bash
cd compose
./gradlew :cli:stageNpm
npm pack ./cli/build/npm --pack-destination ./cli/build
npm install --global ./cli/build/finance-tracker-cli-0.1.0.tgz
ft --version
```

设置 `FT_CLI_SERVER` 或在命令末尾传入 `--server URL`。服务地址使用 HTTPS，环回地址可使用 HTTP。后端须包含预期工作区守卫。登录和注册通过 `--password-stdin` 从标准输入接收密码。无交互调用缺少必需参数时退出。JSON 模式用 stdout 返回结果或结构化错误，金额、账本版本和操作引用按字符串保留。错误的 `commit_state` 为 `unknown` 时可接续同一操作。

```bash
ft auth status --json
ft workspace use "$WORKSPACE_ID"
ft cash summary --workspace "$WORKSPACE_ID" --timezone Asia/Shanghai --json
ft cash list --workspace "$WORKSPACE_ID" --start-index 0 --json
ft cash show "$PROJECTION_ID" --json
```

联网读取先核对认证会话和工作区版本。实际网络不可达时可用原登录令牌读取加密快照，结果包含 `offline` 和 `synced_at`。JSON 中的 `synced_at` 是该份快照取得的时间。请求失败或明确失去访问权时，错误由对应命令报告。

macOS 默认使用登录钥匙串。无交互环境可由密钥管理器为每次进程注入同一个 `FT_CLI_STORAGE_KEY`，值为 32 字节随机密钥的 Base64 表示。默认状态目录是 `~/.finance-tracker-cli`，可通过 `FT_CLI_STATE_DIR` 选择独立目录。会话、快照、文件捕获和恢复材料按服务地址、原登录身份及工作区隔离。退出或确认失去访问权时清理对应材料。

```bash
ft import prepare statement.xlsx --workspace "$WORKSPACE_ID" --json
ft import map "$BATCH_ID" --revision "$BATCH_REV" \
  --source-account "$SOURCE_REF" --account "$ACCOUNT_ID" --account-revision "$ACCOUNT_REV" --json
ft import review "$BATCH_ID" --json
ft import items "$BATCH_ID" --status pending --json
ft import confirm "$BATCH_ID" --review "$REVIEW_REV" --json
ft import status "$BATCH_ID" --json
ft import result "$BATCH_ID" --kind row --json
```

准备结果列出文件、来源账户与批次修订。每次文件或选择变化都使用最新修订；确认使用整批核对返回的 `review_revision`。CSV／XLSX 本地解析，PDF／旧 XLS 需要服务端解析。PDF 密码按文件从标准输入提供。退出后用 `ft import batches` 查批次，用 `ft import resume "$BATCH_ID"` 接续准备或核实收据。标为已保存但明细待补齐时，也用原批次继续。账户创建与补币种即时生效，用 `ft import account undo` 按原修订逐项撤回。

用 `ft import items`、`item` 或 `processing` 查看已核对修订。批次文件、选择、账本及规则版本未变化时，重开或断网仍可查看同一顺序、条目标识和游标。要更新结论，运行 `ft import review`。输入变更或旧批次缺少已保存的核对展示时，查看会先重新核对。

默认确认等到原操作的入账收据才报告成功。要在服务端持久受理后退出，在确认命令加 `--no-wait`。它会返回批次、操作标识和实际状态。用 `ft import status` 只查询，用 `ft import resume` 接续原确认并读取收据。退出 CLI 只结束本次等待。使用 `ft import cancel-confirmation "$BATCH_ID"` 显式取消已受理的确认。服务端未记录取消时可沿用原批次重试，已提交时读取原收据。

核对和确认的阶段进展写入标准错误，`--json` 的标准输出仍是单个 JSON 结果。批次和账本版本未变化时，确认直接使用已核对的整批内容。`error.code` 为 `payload_too_large` 且 `error.commit_state` 为 `not_committed` 时，可在原批次调整文件并重新核对。状态为 `unknown` 时先接续原批次核实结果。

记账、转账和维护确认由服务端保存。进程在结果返回前关闭时，用 `ft cash pending` 找原操作，再用 `ft cash resume "$OPERATION_ID"` 核实。分类和删除等需要确认实际影响的命令使用当前账本或目录修订；操作结果待核实时先重新读取目标。命令参数与子命令帮助见 `ft auth --help`、`ft workspace --help`、`ft cash --help`、`ft category --help`、`ft account --help`、`ft import --help`。

Compose 正式页面和 `ft` 共用 Kotlin 模块 `:client-operations`。账本读取和现金账户目录使用原工作区的快照。记账、转账、维护和整批现金导入使用原请求和幂等键核实收据。Compose 使用平台的加密账本缓存和 Worker，`ft` 使用自己的加密本机状态。客户端退出、切换工作区或断网后，回到原工作区打开原有入口即可继续核实。

`ft import account currencies` 只提交缺失币种。账户已支持所需币种时，JSON 返回 `"changed": false` 和当前账户，账户修订与账本版本保持原值。`ft account list` 使用现金账户快照，已同步的账本可断网查询。

Kotlin 宿主实现挂起式 HTTP、加密持久化和会话检查。写入前保存冻结命令，通过条件更新记录权威收据。CLI 的参数解析与打印位于 `:cli`。

---

Learn more about [Kotlin Multiplatform](https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html),
[Compose Multiplatform](https://kotlinlang.org/compose-multiplatform/),
[Kotlin/Wasm](https://kotl.in/wasm/)…

We would appreciate your feedback on Compose/Web and Kotlin/Wasm in the public Slack channel [#compose-web](https://slack-chats.kotlinlang.org/c/compose-web).
If you face any issues, please report them on [YouTrack](https://youtrack.jetbrains.com/newIssue?project=CMP).

## 共享客户端性能门禁

每次以 main 为目标的 PR 都在独立 runner 上运行普通共享入口、安装包冷命令和 19 文件导入，通过 `client-operations-performance` 汇总结果。预算、公共入口归属和场景定义维护在 [budgets.json](client-operations/perf/budgets.json)。GitHub Actions 为每组上传独立的环境、原始样本、判定和诊断。首次目标基线缺少共享模块或 CLI 时，报告会标明不可比，head 仍执行全部绝对预算。

从仓库根目录运行以下命令。构建和打包会先于计时。最大场景使用显式指定、空的环回 PostgreSQL 测试库，库名以 `_test` 结尾，另需 Python 3、`qpdf`、`openssl`、`psql` 和系统 `time`。脚本生成合成数据及临时本地状态。

```bash
node compose/client-operations/perf/run-gate.mjs ordinary /tmp/ft-perf-ordinary
FT_TEST_POSTGRES_URL='postgresql://ft_test@127.0.0.1:5432/ft_perf_test' \
  node compose/client-operations/perf/run-gate.mjs maximum /tmp/ft-perf-maximum
```

CI 基准固定 Ubuntu 26.04 x64、Node 26.13.1 和 JDK 21。候选提交正文中使用独立一行 `Performance-Calibration: five hosted runners` 时，同一 head 的每组负载在五台独立主机上运行。日常 PR 每组执行一次。本机可通过 `FT_PERF_ORDINARY_LANE=shared` 或 `FT_PERF_ORDINARY_LANE=cli` 单独核对一组。预算以 CI 报告为准，本机结果用于诊断。
