## Why

Rust 后端和 CLI 已独立构建，原来仍藏在 Compose 客户端内，导致部署、测试和契约生成共用容易出错的相对路径。按用户确认的目录调整，发布时一并切换本地与 Render 构建入口。

## What Changes

- Rust 工作区移到根目录的 `rust/`，Compose 保持原 Gradle 工程。
- 浏览器验证移到 `qa/web/`，原演示证据原样迁入 `qa/evidence/`。Web 容器和代理配置归入 `deploy/`，根目录保留两种部署清单。合并同类脚本及测试入口。
- 同步生成器、样本引用、脚本、文档和 CI。验收以新位置的构建、双库验证、浏览器冒烟和历史证据逐文件一致为准。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `shared/cross-platform-presentation` 的 Web QA 工具路径更新，跨端行为不变。

## Impact

不修改账单计算、用户界面、命令、存储和投资逻辑。启动迁移按独立变更验收。真实部署只切换到独立 Rust 库，原 Kotlin 库保留。
