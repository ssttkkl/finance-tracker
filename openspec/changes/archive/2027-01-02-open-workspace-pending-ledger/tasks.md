## 1. 思考
- [x] 1.1 复核查询、演示、分页和草稿权限。A 类，查询与三端联动。
## 2. 计划
- [x] 2.1 Web 与原生共享筛选，服务端与演示同口径。
## 3. 拆分
- [x] 3.1 验证两组单选联动、建议标记与其他待核对原因的区别、类型内待确认数量和其他条件保留。
## 4. 构建
- [x] 4.1 ft-core 的 cash_filters 测试先收到 invalid_filter，补充 relation_pending 后 7 项通过。共享 Compose 使用两组 FilterChip，应用时提交状态选择，复用当前筛选计数。
## 5. 审查
- [x] 5.1 独立工程与合同、复用审查发现从本次待确认切到正常再回全部会提前清除回执范围。弹窗内只记录临时状态，应用时转换，已复核。Hallmark 与独立截图检查未见遮挡、截断或选中歧义。
## 6. 测试
- [x] 6.1 2027-01-02 02:24 UTC+8，基线及 HEAD 5227c2e68。cargo test --offline --locked -p ft-core --test cash_filters、SQLite scripts/verify/cash-page.py、OpenSpec 严格校验及 git diff --check 通过。Web 与 Android、iOS 共用筛选组件和查询，演示与在线均按成员标记过滤，不改变存储。
- [x] 6.2 Chromium 在 http://127.0.0.1:5296/w/demo-workspace/ 的 390×844 和 1100×844 验证默认值、首页联动、正常、草稿、关联建议与清除。Android 主机 LedgerStatusTest 与 pendingCountMatchesCurrentTypeAndStatus 通过。02:26 最终 Web 开发构建与 Android 演示包构建通过，模拟器启动成功。浏览器复验待确认下先选正常再回全部和取消改动均保留原范围。03:31 UTC+8，Android 主机测试 963 项、iOS 模拟器单测 948 项通过（排除 Android 外部集成套件），未执行 iOS 设备交互。
## 7. 发布
- [x] 7.1 用户已确认演示。查询扩展随服务端先行，回滚先恢复客户端。筛选口径仅适用于账本，无需增加通用规范。
