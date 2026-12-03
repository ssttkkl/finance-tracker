## ADDED Requirements

### Requirement: 后端安装分发兼容 Gradle 配置缓存

启用 Gradle 配置缓存时，后端 `:backend:installDist` MUST 成功生成安装分发，并生成与各自运行时依赖一致的 XLS worker 与后端运行时清单。

#### Scenario: 在相同依赖下重复构建

- **WHEN** 使用仓库默认的配置缓存连续执行 `:backend:installDist`
- **THEN** 首次构建保存配置缓存，再次构建复用缓存，两份运行时清单按 jar 名称排序生成

#### Scenario: 运行时依赖变化

- **WHEN** 后端或 XLS worker 的运行时依赖版本变化后重新构建
- **THEN** 清单包含新的 jar 名称，不保留旧名称
