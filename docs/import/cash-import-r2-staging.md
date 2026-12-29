# 现金账单导入暂存配置

[在线导入](cash-import-flow.md)把文件交给 Rust 服务解析。服务只暂存解析结果、逐行原文、摘要、账户选择、预览和继续操作必需的批次信息，不保存上传文件、文件名或密码。临时状态到期后需要重新上传，已入账的流水和收据不受影响。

## 本地与测试

同时设置 `FT_IMPORT_STAGING_BACKEND=memory` 和 `FT_IMPORT_STAGING_ALLOW_MEMORY=1`。重启服务后内存内容丢失。未配置暂存后端或缺少许可时，服务拒绝启动，不会自动切换介质。

## R2 配置

生产使用 `FT_IMPORT_STAGING_BACKEND=r2`。设置以下环境变量，凭据由部署环境提供，不写入仓库或日志。

| 变量 | 取值 |
|---|---|
| `FT_R2_ENDPOINT` | 不带路径、查询或片段的 HTTPS 地址 |
| `FT_R2_BUCKET` | 私有存储桶名 |
| `FT_R2_ACCESS_KEY_ID`、`FT_R2_SECRET_ACCESS_KEY` | 限定暂存范围的访问凭据 |
| `FT_R2_PREFIX` | 对象前缀，默认 `cash-import` |
| `FT_R2_REGION` | 默认为 `auto` |

为不同环境分配独立桶或前缀。凭据需要列举对象、读取内容和元数据、条件创建和删除对象的权限。只对授权的命名空间操作，不清空整桶。真实 R2 还未联调，现有验证使用内存和模拟存储服务。

## 到期和清理

`FT_IMPORT_STAGING_TTL_SECONDS` 默认为 1800 秒，允许 1 到 1800 秒。追加文件或重新预览不延长保留期。到期即禁止读取，物理删除时间取决于服务运行和网络状况。

[后台清理](../../compose/rust/crates/ft-server/src/import/staging.rs)按 `FT_IMPORT_STAGING_SWEEP_SECONDS` 指定的间隔运行，默认 30 秒。每页数量由 `FT_IMPORT_STAGING_SWEEP_PAGE_SIZE` 设置，默认 100。两项均需为正整数。R2 清理失败会记录“导入暂存清理未完成”，下一轮继续尝试。部署时需观察清理告警并配置私有存储生命周期作为兜底。体积上限与运行说明见 [Compose 与服务端配置](../../compose/README.md)。
