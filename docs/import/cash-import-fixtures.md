# 现金账单导入回归夹具

当前默认后端用同一批[实际格式切片](../../compose/client-operations/src/jvmTest/resources/cash-import-slice/)验证文件字节、完整本地业务计算、新写集提交及原独立事实期望。旧上传／计划全流程已退役；当前浏览器覆盖与尚待迁移的四格式用例见运行回归，不把旧接口测试当作当前证据。

```mermaid
flowchart LR
    A[身份脱敏 source.json] --> B[实际文件与 manifest]
    B --> C[读取文档及公共归一桥]
    C --> D[同一快照本地计算]
    D --> E[真实写集 HTTP 与永久结果]
    E --> F[原键重放与新键重导]
    G[独立 expected.json] --> E
    G --> F
```

## 数据边界与覆盖

### 脱敏口径：城市是地板，逐格双射

用户定稿的口径是**城市是允许的地板，比城市更细的一律不许出现**。落地只有一条规则：
**逐格双射替换**——同一个原始字符串永远得到同一个占位，不同的原始字符串必须得到不同占位，
**不做任何跨写法归并**（`麦当劳` 与 `北京麦当劳食品有限公司` 在原始账单里就是两个值，脱敏后
仍是两个值；「是不是同一个对象」由导入链路自己判断，脱敏替它合并会让两侧永远对不上）。

允许与禁止的边界：

| 类别 | 处理 | 例 |
|---|---|---|
| 城市级线索 | **保留** | `北京`、`国网北京市电力公司`、`北京市自来水集团有限责任公司` |
| 全国/区域连锁品牌主体 | **保留主体名**，门店/路名/号院/铺号剥离，同名不同店按稳定序号 | `便利蜂`、`便利蜂2`、`便利蜂3`、`京客隆`、`高德打车`、`美团`、`铁路12306` |
| 单店长尾 | 占位 `样例商户NNN` | 不保留原名 |
| 区县、街道、小区、门牌、商圈、门店 | **剥离** | `便利蜂（小营北路15号院店)` → `便利蜂3`；`茶百道(望京首开广场店)` → `样例商户NNN` |
| 个人姓名、昵称、P2P 对方、账号型商户 | 占位 `测试对象NNNNNN` | `Zelophre`、`ve**店`、`商户苏广锋` |
| 自由描述（商品/商品说明/交易地点附言/交易场所/地区） | 占位 `测试说明NNNNNN` + 决策词后缀 | `转账备注:微信转账` → `测试说明000025 转账` |
| **医疗机构与科室** | **整类保留原名**（用户明确选择，见下） | `中日友好医院`、`北京国大药房连锁有限公司劲松连锁店` |
| 完整卡号/账号、邮箱 | 替换成 `9900…`（同长度）/ `user<hex>x<hex>@example.invalid` | |
| **单独 4 位卡尾号、平台已遮挡形态** | **保留** | `(1200)`、`130******20` |
| 金额、日期时间、币种、收/支、交易分类、交易状态、付款方式组成 | **原样保留**（定稿⑦） | |
| 语义后缀（`-退款`、`-还款`…）与决策词 | **原样保留**，否则 `record_type` 判分支会分叉 | `样例医院…`→ 医疗名保留后直接 `中日友好医院-退款` |

### 医疗整类保留（用户明确选择，风险已登记）

用户原话：「医院这个不管了吧，不脱敏了」。因此医疗机构与药房/门诊**整类保留原名**，连同分店与
区县后缀（`劲松`、`南磨房`）和 `-退款` 后缀；医疗行的交易日期也不平移。

**风险（不美化）**：就医地点重新可定位——机构名 = 区县 + 专科方向（`安定医院` 即精神专科），
叠加就诊时间可还原就医轨迹。这是明确选择而非遗漏；**改口径需要重新对齐并重生成语料**。
审计侧相应去掉了医疗机构断言与医疗单元格上的区县/异地城市断言；商业商户的门店与区县仍然剥。

### 入库语料与规模

两份语料都在仓库里，都由生成器按同一口径产出，都要过 `audit-corpus.py`（0 命中）：

| 语料 | 位置 | 规模 | 用途 |
|---|---|---|---|
| 代表性月度切片 | `compose/client-operations/src/jvmTest/resources/cash-import-slice/` | 11 份 / 759 行 | JVM 侧字节、格式边界与写集合同 |
| **全量真实账单** | `compose/rust/scripts/gate/fixtures-full/` | **14 份 / 解析 8,690 行 / 去重 7,897 行** | Rust 侧全量导入门禁与脱敏等价验收 |

全量语料按来源：微信 6 份 xlsx（解析 3,974 / 去重 3,549）、支付宝 6 份 csv（3,763 / 3,395）、
建行 2 份 xls（953 / 953）。支付宝同一订单发生时间冲突时整组跳过。两份建行文件各自按行计数，文件内重复出现的相同金额保留实际笔数。排除冲突后共保存 7,897 笔流水、
156 组关系配对。`map.json`（原始值 → 占位）含原始值，只在本机生成、不入库。

原始账单、原文件名、密码与身份对应表不在仓库内，也不随分支发布。
## 独立期望与重新生成

`source.json` 是已脱敏单元及格式元数据；`manifest.json` 绑定实际提交文件的 SHA-256、来源和行数。`expected.json` 另绑定 source 的 SHA-256，保存独立核定的日期、带符号精确金额、币种、来源与状态多重集。期望由匿名单元、Decimal、上海时区和既有冻结合同独立推导并复核，没有调用被测解析、归一、规划或导入结果生成。实际结果在首次确认、原键重放及再次导入后分别与同一份期望比较，不能用再次导入纠正首批错误。

生成器的输入必须是已经脱敏的 JSON；工具不执行脱敏，也不读取原账单。使用 JDK 21 和后端已有 POI／SnakeYAML 依赖，无额外 Python 依赖。在仓库根目录执行：

```bash
./compose/gradlew -p compose :backend:installDist --no-configuration-cache
python3 scripts/generate_cash_import_fixtures.py \
  --source compose/client-operations/src/jvmTest/resources/cash-import-slice/source.json \
  --output /tmp/finance-cash-fixtures
```

重建工作簿的容器时间戳可能变化，应比较解码后的单元和格式边界；提交字节变化时同步 manifest。生成器不生成或更新 `expected.json`。调整切片必须重新独立核定期望，不能从被测服务实际输出回填；改变匿名化范围需先与用户对齐。

## 运行回归

默认后端保留 `CashImportSliceFixtureTest` 的字节、独立期望及大 XML／旋转 PDF 边界检查。`CashImportWriteSetHttpTest.originalMonthlyFileFactsSurviveLocalCalculationWriteSetReplayAndFreshReimport` 在两个后端使用同一批 11 份格式文件，经现有 reader、公共文档桥、本地完整计算和真实写集 HTTP，核对原独立 377 条事实多重集、382 条批内重复、实际结果分页、原键重放及新键重导。没有用新实现重写期望。

```bash
export FT_TEST_POSTGRES_URL='postgresql://localhost/finance_tracker_test'
./compose/gradlew -p compose :backend:test \
  --tests '*CashImportSliceFixtureTest' \
  --tests '*CashImportWriteSetHttpTest' \
  --tests '*CashImportCurrencyRequirementsHttpTest' \
  --tests '*CashTemporaryPlanCapacityHttpTest' --no-configuration-cache
```

先准备专用 PostgreSQL `_test` 库并显式配置，未配置的跳过不算双库通过。新写集测试按工作区隔离并清理，不自动启动或探测数据库；SQLite 使用独立临时目录。单独账户币种合同还验证各项独立事务、原币种及非零余额、修订冲突、原键重放、权限、未知结果和程序错误停止后续项目。

PDF／旧 XLS 的实际 parse-only HTTP 合同另验证标准文档、权限变化、上传及响应预算、资源释放、错误来源，以及禁止读取财务表／写入数据。当前全量矩阵和显式外部测试环境见[任务证据](../../openspec/changes/offline-first-ledger-import/tasks.md)；有历史测试标签的项目必须实际运行，不能把默认排除计为通过。

上述全批后端测试使用 JVM reader 和生产公共文档桥，不能代替浏览器本地 CSV／XLSX reader 或完整页面验证。当前 `compose-local-import.e2e.ts` 连接真实 Kotlin 服务验证 CSV、本地核对、写集、冲突重核对、成功后收尾恢复以及浏览器重启离线读取；`compose-cash-import-live.e2e.ts` 已在真实 Chrome 和 Kotlin 服务上验证四份实际格式文件：本地 CSV／XLSX、PDF／旧 XLS parse-only，206 条事实及分来源数量、分渠道账户、补 USD、恢复有效选择并重选冲突同名组、一次写集、完整结果与返回本地账本。全程不调用旧会话／计划／投影 GET，也不上传 CSV／XLSX。

浏览器安装见[本地预览](../../compose/README.md#本地-compose-demo)，启动见[后端与 Compose](../../README.md#启动后端与-compose)。使用仓库外专用测试数据库和允许的内存维护暂存，后端 `FT_WEB_ORIGIN` 与预览 origin 一致。例如后端为 `18240`：

```bash
FT_COMPOSE_PREVIEW_PORT=5186 FT_API_PROXY_ORIGIN=http://127.0.0.1:18240 \
  npm --prefix compose/qa/web run test:e2e -- compose-local-import.e2e.ts --retries=0
```

当前逐项结果和主页面 QA 的准确浏览器、构建、视口及剩余限制以任务记录为准。四格式用例定向通过不代表整套浏览器 E2E 或所有格式变体通过；更广页面与剩余旧 parity 清理仍按当前任务完成。

三份月度 XLSX 的无来源提示读取另与原 native 完整文档差分；原有效共同向量同样不要求来源提示。自动识别复用现有唯一表头规则，显式不支持来源和格式预检保持。

月度汇总另有[独立期望](../../compose/business-domain/src/commonTest/resources/oracles/cash-import-monthly-oracle.json)，覆盖跨月、待确认统计资格、退款净抵减、空月份、多币种和 80 位有效精度；本地汇总读取完整冻结输入，不由首页估算。显示时区不改事实时间、金额或业务选择。

## Rust 侧全量门禁与脱敏等价验收

JVM 切片之外，Rust 服务端另有一套**全量真实账单**门禁（`compose/rust/scripts/gate/`，
说明见[门禁 README](../../compose/rust/scripts/gate/README.md)）：

- `audit-corpus.py`：语料口径守门人（城市是地板 + 逐格双射），0 命中才算过；
  `audit-selftest.py` 用脏版/干净版/医疗正例证明审计会失败也会放行；
- `full-bills-gate.sh`：14 份全量语料跑完整导入链，断言 36 条（行数、去重、重放、156 组关系）；
- `real-vs-desensitized.py`：**脱敏前后导入结果必须完全一致**（事实多重集、关系组、收据结构、
  `ledger_seq` 轨迹），14 份 × 多轮乱序 × SQLite/PostgreSQL 双端。它需要本机原始账单，
  **只能本机跑，CI 不可跑**。

`audit` 通过不等于等价，两者都要：audit 守隐私边界，差分守语义等价。
