# 双端验证脚本

每支脚本都是「起一个独立 ft-server → 用真实 HTTP/CLI 打一串请求 → 断言关键状态」。

```bash
cargo build                       # 需要 target/debug/{ft-server,ft-cli}
scripts/verify/run-all.sh         # 只跑 SQLite
scripts/verify/run-all.sh --pg    # SQLite + PostgreSQL 18（每支脚本重建空库容器）
```

单支脚本可以单独跑：`scripts/verify/rel.sh <工作目录> <数据库URL> <端口> [pg]`。

| 脚本 | 覆盖 |
|---|---|
| `ws.sh` | 弃用写集入口：提交、重放、status/receipt、未知字段、未移植集合、base_ledger_seq、usage 计数、entries/source_bindings 落表 |
| `cat.sh` | 账户改名/停用、分类新建/改名/子分类约束、导入确认与账户映射 |
| `inv.sh` | 投资事件创建/改名、同步游标 upsert 与列表 |
| `rel.sh` | 退款与转账两类关系、候选生命周期、采纳/拒绝 |
| `mb.sh` | 成员增删查、邀请签发/接受/重复接受 |
| `fin.sh` | 融资关系写入与 revision 校验、组合聚合、助手入口 |
| `chain.sh` | 端到端冒烟：注册 → 建工作区 → 记账 → 重放 → 收据 → 导入 → 确认 → 关系 → 分页 |
| `deprecated.sh` | 弃用门禁：旧写集入口可提交并出收据、同键重放、拒新增字段/集合、usage 计数可读、删除已登记 |
| `upload-limits.sh` | 上传安全：字节上限 413、行数上限 422、解压比炸弹 400（收紧限额启动） |
| `fault.sh` | 幂等与故障：批次/暂存 TTL 过期 410、核对页版本冲突 409、重放与同键异摘要、写集基线过期不留半笔；附带日志载荷泄露检查 |
