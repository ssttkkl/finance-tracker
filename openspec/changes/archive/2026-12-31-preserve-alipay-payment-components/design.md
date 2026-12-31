## Context

B 类。单账户付款金额明显矛盾或损坏时，用户确认只跳过异常行并给出原因。能认出部分账户的组合支付沿用既有草稿合同。变更覆盖支付宝付款项的扫描、可缺失的来源引用、草稿保存和读取校验，以及现金渠道共用的来源金额精度校验。无新表或新交互步骤，不重算历史归属。

## Decisions

逐行验证账单金额能同时被写入和汇总，复用 Money 与 Amount 的精确范围。CLI 两行样例中，超出账本范围的整数或等价指数会使同批正常金额也无法预览，按既有无效金额合同只跳过错误行。

以账单总额为准。按支付方式中的明确金额标记解析精确值，剔除非资金优惠，分期归基础账户。已知来源按首次出现次序合并，金额不能确定时保留缺项，禁止用相减或取首项猜分配。已有完整单账户信息时在解析期阻断矛盾，不生成账户映射或草稿。单账户无标注金额仍沿用总额。整行没有可识别账户时保留支付宝原有规则。保留支付项数量上限。

部分可辨认的组合支付允许有未识别项。缺来源时分组索引和预览组成项来源引用均为空值，仍有稳定的位置。该项不能建立映射，不编造来源名称。保存和详情仍保留来源原文。各端按位置而非来源组数核对，付款账户和金额完整、合计相符才可正式。更新共享契约并生成 Kotlin 类型。已有原文、普通单项及分组引用不变，预览旧客户端无法读取新增的缺引用组合，先更新客户端。更新临时快照版本，旧预览重新准备。

## Presentation

遵循现有[设计规范](../../../../docs/shared/ui-design-rules.md)。Web、Android、iOS 复用同一处理明细和只读预览。异常行在原有原因位置区分付款金额无效与总额不符，去掉把组合支付说成全由首个账户支付的误导。CLI 的处理明细给出对应行号和错误码。不在预览增加编辑入口、弹窗或提示区。与草稿缺项界面一同进行 Web 演示及复核。

Hallmark 预检复用仓库 2026-10-17 的主题记录。对照 `GeneratedTokens.kt`、`FinanceTokens.kt` 与版本目录，保留 FinanceTheme、Noto Sans SC、IBM Plex Mono、4 dp 间距体系和既有动效。按 [Lists](https://m3.material.io/components/lists/overview) 和[规格](https://m3.material.io/components/lists/specs)就地展示可核对的事实，按 [States](https://m3.material.io/foundations/interaction/states/overview) 用文字区分状态，按 [Start building with Material 3 Expressive](https://m3.material.io/blog/building-with-m3-expressive) 控制视觉强调。保持已有 Compose 1.12.1 与 Material3 1.12.0-alpha03，未引入新组件或实验调用。

## Risks / Trade-offs

重点回归整行无识别账户、非资金项、同账户重复、未映射组、确认时账户变化、异常输入、旧批次和双库草稿转正式。回退先回退服务，再回退客户端。已保存草稿使用原有可空账户和金额，回退不撤销已保存记录。
