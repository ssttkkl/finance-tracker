## 1. 思考

- [x] 1.1 复现部署失败：本机以 `org.gradle.configuration-cache=true` 执行 `:backend:installDist`，得到与 Docker 构建相同的两条问题——`cannot serialize Gradle script object references` 与 `cannot serialize object of type DefaultResolvableConfiguration`。
- [x] 1.2 定位根因：`generateXlsWorkerRuntimeManifest` 的 `doLast` 闭包捕获脚本对象与 `configurations.runtimeClasspath.get()`；CI 全部使用 `--no-configuration-cache`，部署是唯一启用配置缓存的构建路径。按 C 类处理，不改清单语义与部署拓扑。

## 2. 计划

- [x] 2.1 建立轻量 change；修复边界限定为任务声明方式与一条部署等价 CI 检查，不调整依赖、镜像或运行时。

## 3. 任务拆分

- [x] 3.1 后端构建脚本改为声明式任务类型，类路径与输出目录通过任务属性声明。
- [x] 3.2 PR 检查增加配置缓存下的后端安装分发构建。

## 4. 构建

- [x] 4.1 `compose/backend/build.gradle.kts`：`GenerateXlsWorkerRuntimeManifest` 使用 `@InputFiles`、`@PathSensitive(NAME_ONLY)` 与 `@OutputDirectory`，动作不再引用 `Configuration`。
- [x] 4.2 `.github/workflows/pr-checks.yml`：后端作业在既有构建步骤后执行 `./gradlew :backend:installDist`。

## 5. 审查

- [x] 5a 范围复核：改动仅限 `compose/backend/build.gradle.kts` 与 `.github/workflows/pr-checks.yml`；清单路径、内容格式、校验条件和 `installDist` 结构不变，未触及业务代码、依赖版本或部署配置。
- [x] 5b 代码库防劣化：构建脚本与 CI 配置变更，不产生契约或 UI 变更，`$codebase-degradation-review` 不适用。

## 6. 测试与 QA

- [x] 6.1 配置缓存保存：`GRADLE_USER_HOME=<临时目录> ./gradlew :backend:installDist --no-daemon` 成功，`BUILD SUCCESSFUL in 7s`，输出 `Configuration cache entry stored`。
- [x] 6.2 配置缓存复用：同一命令再次执行，`Reusing configuration cache.`，`BUILD SUCCESSFUL in 2s`；删除 `build/generated/xls-worker` 后再执行，任务实际运行并按预期重建两份清单。
- [x] 6.3 清单产物：`backend/build/generated/xls-worker/META-INF/` 下两份文件存在；`ft-xls-parent-runtime.txt` 与 `installDist` 的 `lib/` 内容一致（仅少自身 `backend.jar`），worker 清单 29 个 jar、parent 清单 139 个 jar，均排序并以换行结尾。
- [x] 6.4 `:backend:stagePerformanceReplayClasspath`：`BUILD SUCCESSFUL in 16s`，`Configuration cache entry stored`，同文件的另一任务已兼容，无需改动。
- [x] 6.5 `openspec validate --all --strict` 与 `git diff --check` 通过。
- [ ] 6.6 PR 检查（GitHub Actions）结果。

## 7. 发布

- [ ] 7.1 归档 change，提交并推送分支，创建到 `main` 的 PR。
- [x] 7.2 用户决策反思：本次为构建失败的直接修复，用户未提出新的产品、UI、系统或数据库取舍；无需新增规范条目。
