# 双端验证脚本

每支脚本都是「起一个独立 ft-server → 用真实 HTTP/CLI 打一串请求 → 断言关键状态」。

```bash
cargo build --locked
scripts/install-pdfium.sh target/debug
# 在独立测试环境安装 pypdf[crypto] 后运行合成 PDF 测试
python3 scripts/verify/parse-worker.py target/debug/ft-server
scripts/verify/run-all.sh         # 只跑 SQLite
scripts/verify/run-all.sh --pg    # SQLite + PostgreSQL 18（每支脚本重建空库容器）
```

单支脚本可以单独跑：`scripts/verify/rel.sh <工作目录> <数据库URL> <端口> [pg]`。

会话到期与跨域预检使用独立空库。先设置 `FT_DATABASE_URL`，SQLite 使用临时文件，PostgreSQL 使用显式指定的 `FT_TEST_POSTGRES_URL`，数据库名称以 `_test` 结尾。每次测试启动一个新的服务。

```bash
FT_BIND=127.0.0.1:29724 FT_SESSION_TTL_SECONDS=60 FT_WEB_ORIGIN=http://localhost:8081 \
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$FT_DATABASE_URL" target/debug/ft-server
# 另一终端执行，等待 61 秒
python3 scripts/verify/session-expiry.py http://127.0.0.1:29724
```

工作区性能测试使用另一个空库，按上面的启动命令运行服务并去掉 `FT_SESSION_TTL_SECONDS=60`。SQLite 执行 `python3 scripts/verify/workspace-matrix.py http://127.0.0.1:29724 /绝对路径/测试.db`，PostgreSQL 执行 `python3 scripts/verify/workspace-matrix.py http://127.0.0.1:29724 pg`，两端必须指向同一个测试库。脚本验证邀请过期、删除失败回滚以及 PostgreSQL 等锁期间原会话过期时邀请仍可用，预热两次后采集 20 组耗时。注册与登录 p95 预算为 1.5 秒，工作区删除为 1 秒，其他接口为 250 毫秒。

收支页面和分类使用独立空测试库。服务启动时设置 `RUST_LOG=sqlx::query=debug`，将输出重定向到仓库外的日志文件。测试进程设置 `FT_CATEGORY_PERF_LOG` 指向该文件、`FT_CATEGORY_SERVER_PID` 指向服务进程号。执行 `python3 scripts/verify/cash-page.py http://127.0.0.1:29724 /绝对路径/测试.db`。PostgreSQL 设置 `FT_TEST_POSTGRES_URL` 指向同一个专用 `_test` 库，最后一个参数改为 `pg`。脚本生成千个分类、万笔收支和成员归属。删除影响与确认删除各预热 5 次，采样 30 次，分别检查 P95 不超过 1500 和 1000 毫秒、进程 RSS 增量不超过 128 MiB，并统计 SQL 语句数。

| 脚本 | 覆盖 |
|---|---|
| `ws.sh` | 弃用写集入口：提交、重放、status/receipt、未知字段、未移植集合、base_ledger_seq、usage 计数、entries/source_bindings 落表 |
| `cat.sh` | 账户改名/停用、分类新建/改名/子分类约束、导入确认与账户映射。调用 `category-cli.py` 验证分类目录、版本冲突、批量设置与清除、分类与收支删除确认及 JSON 输出 |
| `inv.sh` | 投资事件创建/改名、同步游标 upsert 与列表 |
| `rel.sh` | 退款与转账两类关系、候选生命周期、采纳/拒绝 |
| `mb.sh` | 成员增删查、邀请签发/接受/重复接受 |
| `fin.sh` | 融资关系写入与 revision 校验、组合聚合、助手入口 |
| `chain.sh` | 端到端冒烟：注册 → 建工作区 → 记账 → 重放 → 收据 → 导入 → 确认 → 关系 → 分页 |
| `deprecated.sh` | 弃用门禁：旧写集入口可提交并出收据、同键重放、拒新增字段/集合、usage 计数可读、删除已登记 |
| `upload-limits.sh` | 上传安全：字节上限 413、行数上限 422、解压比炸弹 400（收紧限额启动） |
| `fault.sh` | 幂等与故障：批次/暂存 TTL 过期 410、核对页版本冲突 409、重放与同键异摘要、写集基线过期不留半笔；附带日志载荷泄露检查 |
