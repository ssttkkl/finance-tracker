## 1. 思考

- [x] 1.1 复核 P0 第 30 项。基线 `9ffee017a` 的 CLI 与服务端在隔离 SQLite 上 16 组预览、回读及重启结果一致。定位到演示预览和建议处理，按 C 类恢复既定行为。

## 2. 计划

- [x] 2.1 限定内存演示同笔支付，不改变正式账本、关联规则或窗口布局。

## 3. 任务拆分

- [x] 3.1 按两端发起、取消、接受、重复提交、原始时间及其他建议设计回归。Web、Android 和 iOS 共用演示仓库，均受影响。

## 4. 构建

- [x] 4.1 旧演示仓库新增 3 个用例均失败。银行卡侧拿不到同一组建议，微信侧手动选择后预览仍为待确认。命令及证据见第 6 阶段。
- [x] 4.2 修正演示代表信息和已处理建议状态。预览和保存共用成员顺序，单候选两端可处理同一条建议。

## 5. 审查

- [x] 5.1 独立复核范围、输入、修订、幂等、来源和未处理项。阻断项为选择其他流水时合法的忽略建议加手动新增被拒绝。已补失败回归，保留合法替换并拒绝重复新增和同时接受，复审通过。既有演示仓库可直接提交被重新预览取代的计划，界面不提供该入口。本次限定单候选处理。无公共契约、界面或持久化实现改动，5b 无适用专项。

## 6. 测试与 QA

- [x] 6.1 2027-01-01，验证时 HEAD 和对照基线均为 `9ffee017a`。在 `compose/` 以 `FT_COMPOSE_DEMO_MODE=true FT_API_ORIGIN=` 运行 `./gradlew :shared:testAndroidHostTest --tests 'com.finance.tracker.DemoCashAuditScenariosTest*'`，并运行 `:shared:iosSimulatorArm64Test`，两端各 12 项演示场景通过。Android 调试包、iOS 模拟器共享层与 Web Wasm 发行构建通过。失败与通过记录在本机 `qa/local-evidence/android-ui-audit/p0/association/`。
- [x] 6.2 Chromium 151，411 × 914，`http://192.168.1.111:5296/w/demo-workspace/`。从银行卡详情手动关联微信，取消后原建议仍在，重新预览、确认、重开均为 12:30，支出 28 CNY 只计一次，待确认从 9 变成 7。原文保留 12:30、12:31。未观察到非 GET 请求或脚本异常，见 `web-{cancel,preview2,saved,after,reopened,sources}.png`。Android 手机通过接受建议路径核对同一结果。正式实现未改，16 组 SQLite 对照见 `sqlite-matrix.csv`。无存储变更，未跑 PostgreSQL 或外部合同。
- [x] 6.3 `openspec validate fix-demo-payment-mirror-preview --strict` 和差异检查通过。

## 7. 发布

- [x] 7.1 仅将演示与正式支付事实对齐，用户区分演示异常与易用性的决定无需新增通用规范。核对共享功能地图、词表、README、接口和配置，保留原命令与权限。归档时同步共享演示规格。回退本次演示仓库改动并重启演示即可，无需迁移。未部署。
