## 1. 思考

- [x] 用户确认首批四个流程。核对六个原模型工具、五项 ft 读取、会话压缩及写入授权。定为 A 类，原因是模型合同、客户端脚本权限和待确认记账的恢复均受影响。

## 2. 计划

- [x] 通过请求能力区分 V3、V2 和旧版工具目录。常用意图按技能路径执行，V3 继续通过既有卡片、命令和收据处理授权。

## 3. 任务拆分

- [x] 在基线 `82340d47d` 先验收 V3 目录缺失和临时文件续期接口不可用。失败记录见本机 `~/.paseo/qa/ledger-workflows-red.log` 和 `~/.paseo/qa/ledger-workflows/files-red.log`。再覆盖资源登记、原工具调用身份、只读角色、查询结果与文件有效期。

## 4. 构建

- [x] 完成 V3 协商及记账、查流水与详情、查收支汇总、分析与导出四个流程，沿用 `ft-api`、Koog、QuickJS、查询卡与现金记账命令。
- [x] 未改页面布局和组件。Web、Android 与 iOS 共享工具宿主及原卡片，浏览器走 QuickJS Worker，原生走现有 QuickJS 宿主。

## 5. 审查

- [x] 独立上下文以 `82340d47d` 为基线复核模型目录、旧历史、确认与取消、金额及权限、设备存储和最终范围。修复账户及分类卡与脚本筛选不一致、草稿或失败脚本提前续期临时文件两项。卡片使用脚本选中 ID 对应的真实账本记录。V3 文件调用成功、脚本正常结束并持久化后才续期，附件截止时间独立。
- [x] 按代码库防劣化检查执行契约专项。能力登记同时约束服务端工具目录和本机技能资源，草稿承载原命令与收据，无新增数据库列。查询和记账复用原详情、确认与取消组件，无新增交互，UI 复用核查聚焦既有组件入口。

## 6. 测试与 QA

- [x] `./gradlew :webApp:wasmJsBrowserDistribution -Pkotlin.compiler.execution.strategy=in-process '-Dorg.gradle.jvmargs=-Xmx7168m -Dfile.encoding=UTF-8'` 通过。Chrome 158，1440×900 和 390×844，合成模型通过实际 HTTPS SSE、后端认证、本机 QuickJS 与 SQLite。31 次推理 POST 均为 200，无页面异常。刷新待确认草稿无推理请求，确认后只发送一个命令，数据库中该工作区 `cash_create_manual` 收据恰好一笔。实际打开流水详情、核对 ¥36.50 汇总、点附件下载 CSV。读取 ft-api 后执行内联脚本，真实读取当前账户。发送纠正关联原调用并取消。只读账号、脚本异常及混合文件和草稿均未产生可确认写入。
- [x] 体验入口 [本机演示](http://127.0.0.1:18844/workflows-demo.html)。验收脚本和证据在本机 `~/.paseo/qa/ledger-workflows/`，包括 `browser-verified.log`、`receipt-check.log`、`wide-pending.png`、`wide-detail.png`、`narrow-summary.png` 和 `narrow-viewer.png`。实测旧消息数组、V1、V2 与包含旧工具往返的 V3 请求均通过，见 `workflow-http.log`。本轮未接真实供应商，未验证实际模型的技能选择。
- [x] 2026-12-06，`./gradlew --no-configuration-cache :backend:test --tests '*LedgerAssistantInferenceTest' --tests '*OpenApiContractTest' :shared:testAndroidHostTest --tests '*LedgerAssistant*' :shared:compileKotlinIosSimulatorArm64 :androidApp:assembleDebug` 通过。Android 助手 31 项通过。全量 Android JVM 1182 项、10 跳过，20 个已有失败与基线逐项一致。17 个缺跨模块 HTTP 或投资夹具，3 个为既有导入恢复断言。
- [x] `./gradlew --no-configuration-cache :backend:test` 报告 1628 项，1269 通过、359 条件跳过、0 失败。`./gradlew --no-configuration-cache :shared:iosSimulatorArm64Test --tests '*LedgerAssistant*'` 24 项通过。未覆盖 Android/iOS 设备交互。变更的存储为设备侧对话文件，后端账本存储逻辑未变，无新的 PostgreSQL 迁移或存储合同。Android 全量补跑需提供 `FT_KOTLIN_CLIENT_CONTRACT_DIR`、`FT_KOTLIN_INVESTMENT_READ_CONTRACT_DIR`、`FT_KOTLIN_PORTFOLIO_CONTRACT_DIR` 和 `FT_KOTLIN_PORTFOLIO_HOST_FILE` 的当前合同夹具。

## 7. 发布

- [x] 更新功能地图、README 和主规格，归档技能合同与验收。本步交付至 `rainy-deer`，部署沿用单独授权。
- [x] 回退边界见 design。退回旧客户端前先处理新版通过脚本发起的待确认草稿。技能拆分是账本助手合同，沿用既有用户确认和写入安全原则，无需沉淀全局规则。
