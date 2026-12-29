# 共享规则规格

[返回业务能力总览](../README.md)

## 当前主规格

| 子能力 | 完整能力 ID |
|--------|-------------|
| [账本记录](ledger-records/spec.md) | `shared/ledger-records` |
| [共享客户端操作层](client-operations/spec.md) | `shared/client-operations` |
| [账本助手](ledger-assistant/spec.md) | `shared/ledger-assistant` |
| [账本 CLI](ledger-cli/spec.md) | `shared/ledger-cli` |
| [时间语义](time-semantics/spec.md) | `shared/time-semantics` |
| [运行时数据库](runtime-database/spec.md) | `shared/runtime-database` |
| [跨端展示合同](cross-platform-presentation/spec.md) | `shared/cross-platform-presentation` |
| [设计系统](design-system/spec.md) | `shared/design-system` |
| [Compose 演示模式](compose-demo-mode/spec.md) | `shared/compose-demo-mode` |
| [部署诊断](deployment-diagnostics/spec.md) | `shared/deployment-diagnostics` |
| [本地 Docker 部署](local-docker-deployment/spec.md) | `shared/local-docker-deployment` |
| [公共业务规则](business-core/spec.md) | `shared/business-core` |
| [服务端运行与兼容边界](kotlin-backend-parity/spec.md) | `shared/kotlin-backend-parity` |
| [离线缓存适用范围](offline-ledger-cache/spec.md) | `shared/offline-ledger-cache` |
| [账本版本和分区读取](ledger-snapshot-sync/spec.md) | `shared/ledger-snapshot-sync` |

## 相关能力

- [业务能力总览](../README.md)

## 设计资源

页面结构与样式以 Compose 实现为准，业务行为与验收写入对应规格；`design/` 下的 `.pen` 是历史参考，不是当前事实源。不单独维护页面或组件 YAML。[共享设计系统规格](design-system/spec.md) 定义组件与 token 合同，[共享 token 资源](design-system/README.md) 保留代码生成输入。
