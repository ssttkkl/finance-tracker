# Render 启动迁移

- [x] 1. A 类。启动写入生产结构，影响双库策略和上线安全。核对 199065fe9 的 Kotlin 启动条件、80f748228 的版本 7、9c2ed45fe 的版本 8、Render 镜像与主规格。
- [x] 2. 按用户确认仅 Render PostgreSQL 逐版升级，Kotlin 旧库不动。影响、锁、失败回滚和部署边界见设计。
- [x] 3. 先用真实进程复现旧版拒绝和多条版本误放行，再验证升级、重启、并发、回滚、非目标保护及 TLS。
- [x] 4. 测试先行。原程序在 Render 拒绝真实 v7 建表脚本创建的库，SQLite 有两条当前版本记录时仍能启动，强制 TLS 连接失败。已增加启动策略、事务锁、逐版升级、单条版本校验和 SQLx TLS。仅调整投资测试调用的启动策略参数，无投资功能改动。
- [x] 5. 独立工程与契约复核通过。阻断问题为自定义 search_path 使版本写入 public、设置表建到其他位置。用 shadow,public 复现后在每条连接固定 public，并验证空库与升级结果。迁移拒绝缺表、同名视图和冲突，日志不输出连接串或错误中的测试标记。锁等待回归使用非阻塞方式取得测试锁。无页面、共享客户端、API 业务字段或 CLI 参数变化，无 UI 复用或设备验收项。
- [x] 6. 2026-12-29 20:09 CST，HEAD 与比较基线 9c2ed45fe。macOS arm64，PostgreSQL 18.6 本机独立集群。cargo fmt --all -- --check、cargo clippy --workspace --all-targets --locked --offline -- -D warnings、cargo test --workspace --locked --offline 通过，248 项通过、1 项默认忽略。另在专用空库运行 cargo test -p ft-store --test investment --locked --offline -- --ignored postgres 通过。debug、release 均以 --offline --locked 构建 ft-server 和 ft-cli，gen-identity、gen-routes、gen-entrypoints 的 --check 通过。
- [x] 6. scripts/verify/run-all.sh --pg 两轮通过，每轮 SQLite 与真实 PostgreSQL 共 28 组。python3 -B scripts/gate/test_startup.py --pg 通过，含并发升级、结构一致、写版本失败回滚、锁超时、未知版本、多条记录、非目标环境拒绝及原有账本保持。核验未受信任证书被拒，使用临时证书和 sslmode=verify-full 加载 80f748228 原始 PostgreSQL DDL，发布版升级至就绪约 0.27 秒，重启约 0.27 秒，ft-cli 写入后重启读取同一笔收支。锁冲突约 10 秒后安全退出。耗时仅为本机合成小库观察。
- [x] 7. 同步运行时数据库及 Rust 服务规格、说明、功能地图和验证入口。Ruby YAML 核验 render.yaml 的 Docker 路径、入口、端口及探针，变更文档相对链接、OpenSpec 严格校验与 git diff --check 通过。Render CLI 登录失效，远端 Blueprint 验证返回 401。Docker 守护进程未运行，本机未重建 Linux 镜像。上线前在已登录的 Render 工作区核实服务名称、独立空库、备份、R2、Web 来源与目标提交，在隔离服务验证镜像和 /readyz 后再切换。未部署。观察启动错误、版本及连接状态，回退保留新写入并恢复配套服务和数据库。用户决定限定在 Render 的 Rust PostgreSQL 启动策略，无需新增通用规则。
