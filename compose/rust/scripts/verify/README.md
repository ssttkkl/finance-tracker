# SQLite 和 PostgreSQL 验收

从 `compose/rust` 运行。准备 Python 3.11、openpyxl、xlrd、xlwt、curl 和 sqlite3。每组测试用独立空库启动 ft-server，通过 HTTP 或 CLI 验证业务结果。测试目录默认建在系统临时目录，可把 `VERIFY_WORK_DIR` 指向仓库外的目录。目录内有测试会话和日志，请勿上传。

同时验证 PostgreSQL 时，先准备本机 PostgreSQL 18 和 psql。用环境变量 `FT_TEST_POSTGRES_URL` 指定已存在的专用控制库，例如 `postgresql://127.0.0.1:5432/finance_tracker_test`。库名使用字母、数字、下划线或连字符，以 `_test` 结尾，URL 不带连接参数。测试用户需要建库权限。脚本在同一实例为各组创建随机命名的临时库，用后删除。控制库只用于建库和清理，实例由操作者管理。

单独运行 `python3 -B scripts/gate/test_startup.py --pg` 可验证启动迁移。脚本在临时库中创建合成账本，模拟 Render 与普通启动、旧版本、冲突、回滚和并发升级。PostgreSQL 开启 TLS 时验证强制加密连接，未启用时验证强制加密不会回退到明文。

```bash
cargo build --locked
scripts/install-pdfium.sh target/debug
# 对照 Web 构建配置、服务启动和跨源响应头
python3 -B scripts/verify/web-origins.py
# 在独立测试环境安装 pypdf[crypto] 后运行合成 PDF 测试
python3 scripts/verify/parse-worker.py target/debug/ft-server
scripts/verify/run-all.sh         # 只跑 SQLite
scripts/verify/run-all.sh --pg    # SQLite + PostgreSQL 18
```

新目录需使用绝对路径。单独测试关联时运行 `scripts/verify/rel.sh <新目录> <数据库URL> <端口> [pg]`。SQLite 的 URL 指向新目录下的 `l.db`。PostgreSQL 使用单独的空测试库并追加 `pg`，单项脚本会直接写入指定的库。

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

## Android 主机测试

在仓库外新建临时目录，运行下列命令后，在同一终端生成响应并执行测试。目录只放合成测试响应。不要把服务日志、数据库或真实账单放在里面。

```bash
export FT_PAGE_FIXTURES="$(mktemp -d)"
```

按上面的收支页面步骤运行 `cash-page.py`，再用另一个空测试库启动服务，运行 `python3 scripts/verify/associations.py http://127.0.0.1:29724 /绝对路径/测试.db`。两个脚本分别在 SQLite 和 PostgreSQL 上各运行一次。使用 PostgreSQL 时把最后一个参数改为 `pg`，让测试和服务指向同一个专用空库。

运行 `python3 scripts/verify/android-fixtures.py` 验证 Gradle 能识别响应变化。脚本在临时副本中损坏再恢复 SQLite 分类响应，检查对应测试依次通过、失败、通过。只运行不读服务响应的单元测试时可以不设 `FT_PAGE_FIXTURES`。全量主机测试还依赖投资用例自己的响应和在线服务，以上步骤只覆盖账本。

## 验收脚本

| 脚本 | 覆盖 |
|---|---|
| `cat.sh` | 分类新建、父子分类改名和导入确认。新建、改名和排序拒绝位置数组及重复字段，检查目录和账本版本不变。调用 `category-cli.py` 验证分类目录、版本冲突、批量设置与清除、分类与收支删除确认及 JSON 输出。响应对象、版本或笔数矛盾时检查错误结果和请求次数 |
| `inv.sh` | 投资事件创建/改名、同步游标 upsert 与列表 |
| `rel.sh` | 退款与转账两类关系、候选生命周期、采纳/拒绝 |
| `mb.sh` | 成员增删查、邀请签发/接受/重复接受 |
| `fin.sh` | 融资关系写入与 revision 校验、组合聚合、助手入口 |
| `chain.sh` | 端到端冒烟：注册 → 建工作区 → 记账 → 重放 → 收据 → 导入 → 确认 → 关系 → 分页 |
| `upload-limits.sh` | 上传安全：字节上限 413、行数上限 422、解压比炸弹 400（收紧限额启动） |
| `fault.sh` | 批次过期、预览后账本变化、重放和操作键冲突，以及日志载荷泄露检查 |
