## 1. 思考

- [x] 1.1 复现部署失败：本机以 `org.gradle.configuration-cache=true` 执行 `:backend:installDist`，得到与 Docker 构建相同的两条问题——`cannot serialize Gradle script object references` 与 `cannot serialize object of type DefaultResolvableConfiguration`。
- [x] 1.2 定位根因：`generateXlsWorkerRuntimeManifest` 的 `doLast` 闭包捕获脚本对象与 `configurations.runtimeClasspath.get()`；CI 全部使用 `--no-configuration-cache`，部署是唯一启用配置缓存的构建路径。按 C 类处理，不改清单语义与部署拓扑。

## 2. 计划

- [x] 2.1 建立轻量 change；修复边界限定为任务声明方式、一条部署等价 CI 检查与一条主规格要求，不调整依赖、镜像或运行时。

## 3. 任务拆分

- [x] 3.1 后端构建脚本改为声明式任务类型，类路径与输出目录通过任务属性声明。
- [x] 3.2 PR 检查在冷构建位置增加启用配置缓存的后端安装分发构建。

## 4. 构建

- [x] 4.1 `compose/backend/build.gradle.kts`：`GenerateXlsWorkerRuntimeManifest` 使用 `@InputFiles`、`@PathSensitive(NAME_ONLY)` 与 `@OutputDirectory`，动作不再引用 `Configuration`。
- [x] 4.2 `.github/workflows/pr-checks.yml`：后端作业在既有测试步骤之前执行 `./gradlew :backend:installDist --configuration-cache`，冷构建同时覆盖缓存保存与任务执行。
- [x] 4.3 `openspec/specs/shared/deployment-diagnostics/spec.md`：归档时新增后端安装分发在默认配置缓存下的构建与清单一致性要求。

## 5. 审查

- [x] 5a 范围复核：改动限于 `compose/backend/build.gradle.kts`、`.github/workflows/pr-checks.yml` 与 `shared/deployment-diagnostics` 规格；清单路径、内容格式、校验条件和 `installDist` 结构不变，未触及业务代码、依赖版本或部署拓扑。独立复核无阻断项；采纳冷构建与显式缓存参数、补规格要求，证据与隔离方式按复核意见更正。
- [x] 5b 代码库防劣化：构建脚本、CI 配置与构建规格变更，不产生契约或 UI 变更，`$codebase-degradation-review` 不适用。

## 6. 测试与 QA

- [x] 6.1 配置缓存保存：在 `compose/` 首建后执行 `./gradlew :backend:installDist --no-daemon`（`GRADLE_USER_HOME=<临时目录>`），`BUILD SUCCESSFUL in 7s`，输出 `Configuration cache entry stored`；配置缓存条目位于 `compose/.gradle/configuration-cache`。
- [x] 6.2 配置缓存复用：同一命令再次执行，`Reusing configuration cache.`，`BUILD SUCCESSFUL in 2s`；删除 `build/generated/xls-worker` 后再执行，任务实际运行并按预期重建两份清单。
- [x] 6.3 清单产物：`backend/build/generated/xls-worker/META-INF/` 下两份文件存在；`ft-xls-parent-runtime.txt` 与 `installDist` 的 `lib/` 内容一致（仅少自身 `backend.jar`），worker 清单 29 个 jar、parent 清单 139 个 jar，均排序并以换行结尾。
- [x] 6.4 `:backend:stagePerformanceReplayClasspath`：`BUILD SUCCESSFUL in 16s`，`Configuration cache entry stored`，同文件的另一任务已兼容，无需改动。
- [x] 6.5 在基于 `origin/main=1d507161c1508d00feccecc4bb86a148ef9409ac` 的干净检出上按 Dockerfile 命令构建：`BUILD SUCCESSFUL in 47s`，`Configuration cache entry stored`，两份清单生成。
- [x] 6.6 `openspec validate --all --strict` 37/37 与 `git diff --check` 通过（含新增规格要求）。
- [x] 6.7 PR #128 在 `2ae3cb2` 的检查（run `46882163860`）：Backend (Kotlin) 通过（含新增的配置缓存构建步骤），Compose Web E2E、Build and verify ft npm package、Validate the daily CLI inventory 通过。`Compose shared and native checks` 与 `Compose client` 的 wasm 浏览器用例随机报 `Error`：同一套件两次运行分别失败不同用例，Compose client 重跑后该套件通过；同期无关 PR #127（run `46883327180`）失败同类用例，确认与本次改动无关。
- [x] 6.8 未运行 Docker 镜像构建：本环境 Docker 守护进程不可用；按 Dockerfile 相同 Gradle 命令在干净检出验证，镜像分层与 Docker 缓存行为未覆盖，残余风险限于 Docker 构建环境本身。

## 7. 发布

- [x] 7.1 归档 change 并同步主规格。
- [x] 7.2 已推送 `adc56d5`、`2ae3cb2` 并创建到 `main` 的 PR #128；本 tasks 随 PR 更新。
- [x] 7.3 用户决策反思：本次为构建失败的直接修复，用户未提出新的产品、UI、系统或数据库取舍；无需新增规范条目。

当前基线：分支 `fix/deploy-configuration-cache`，代码提交 `2ae3cb2`，比较基线 `origin/main=1d507161c1508d00feccecc4bb86a148ef9409ac`，本机 Darwin、Temurin 21、Gradle 9.5.1，本地验证执行时间 2026-12-02；CI 结果取自 run `46882163860`。
- [x] 7.4 文档核对：`README.md`、`compose/README.md`、`compose/backend/README.md` 的本地构建命令仍显式关闭配置缓存，没有描述部署构建路径；`docs/deployment/local-docker-postgres.md` 的 `docker compose up -d --build` 流程与产物不变。本次无需修改文档，构建保证记录在 `shared/deployment-diagnostics` 规格。
