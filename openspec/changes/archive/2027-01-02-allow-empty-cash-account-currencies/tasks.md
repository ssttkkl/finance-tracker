## 1. 思考
- [x] 1.1 B 类。仅放宽普通账户创建的最小数量，既有存储支持空列表。
## 2. 计划
- [x] 2.1 用户确认允许零币种建户，不改变未支持币种的记账限制。
## 3. 拆分
- [x] 3.1 真实接口覆盖建户、重放、查询、补充和记账边界。
## 4. 构建
- [x] 4.1 旧接口拒绝空数组并返回 400。仅取消普通账户创建的非空检查。
## 5. 审查
- [x] 5.1 独立工程及防劣化契约复核通过。保留必填、去重、上限、重放、批量追加与投资账户边界，增加缺字段及 null 拒绝用例。此步不修改前端。
## 6. 测试与 QA
- [x] 6.1 2027-01-02 01:38，HEAD 及比较基线 6dd6e16dd。rust 下 cargo build 和 cargo test -p ft-server --locked --offline 通过，34 项单测通过。独立运行 cash-page.py 的 check_empty_account_currencies 及 CLI 初始化、HTTP 辅助函数，SQLite 和本机 PostgreSQL 16 专用库 ft_currency_final_test 均通过，显式设置 FT_TEST_POSTGRES_URL。未运行整份无关收支套件。git diff --check 及 OpenSpec 严格校验通过。
## 7. 发布
- [x] 7.1 已更新账户模块与总览。零币种决定限于普通账户创建，沿用账户词表，不改变 CLI 参数、配置、部署或投资，无需另改 README 和通用规范。规格归档后按单个提交回退。
