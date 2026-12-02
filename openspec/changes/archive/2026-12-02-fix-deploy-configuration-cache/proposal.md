## Why

`docker compose up -d --build` 构建后端镜像时，Dockerfile 以仓库默认的 `org.gradle.configuration-cache=true` 执行 `./gradlew :backend:installDist`，构建在保存配置缓存阶段失败：`generateXlsWorkerRuntimeManifest` 由 `DefaultTask` 加 `doLast` 定义，动作闭包捕获了构建脚本对象和已解析的 `Configuration`，配置缓存无法序列化，报告 `Configuration cache problems found` 并丢弃缓存条目，镜像构建以退出码 1 结束。

仓库 CI 的全部 Gradle 命令都显式传 `--no-configuration-cache`，因此该路径没有回归覆盖，只有 Docker 部署构建会暴露。

## What Changes

- `generateXlsWorkerRuntimeManifest` 改为声明式任务类型：XLS worker 运行时与后端运行时类路径作为 `@InputFiles`，输出目录作为 `@OutputDirectory`，任务动作只读取任务属性，不再捕获 `Configuration` 或构建脚本对象。
- 清单产物保持原路径与内容：`build/generated/xls-worker/META-INF/ft-xls-worker-runtime.txt` 与 `ft-xls-parent-runtime.txt`，每行一个 jar 名称、排序并以换行结尾，保留非空、全为 jar、无重名校验。
- PR 检查的后端作业新增一步，用部署相同的配置缓存设置执行 `:backend:installDist`，让构建脚本的配置缓存兼容性在 CI 中暴露。该步骤放在冷构建位置，保存与执行两类缓存问题都能暴露。

非目标：不改依赖集合、清单语义、镜像分层、启动参数、安装分发结构或部署拓扑；不调整其他 Gradle 任务，也不修复 CI 中其他 `--no-configuration-cache` 调用。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `shared/deployment-diagnostics`：新增后端安装分发在默认配置缓存下的构建要求，与既有 Web 生产分发要求并列；不改变部署能力 `shared/local-docker-deployment` 的对外合同。

## Impact

- 代码：`compose/backend/build.gradle.kts` 的任务定义，`.github/workflows/pr-checks.yml` 的后端构建步骤。
- 规格：`openspec/specs/shared/deployment-diagnostics/spec.md` 新增 `后端安装分发兼容 Gradle 配置缓存` 要求。
- 无数据结构、API、UI 或运行时行为变化；无迁移。回滚为反转本次提交。
- 分级：C 类局部修复。根因是任务动作捕获了不可序列化的构建对象，影响限于构建配置缓存路径，少量构建验证可证明既定行为恢复。
