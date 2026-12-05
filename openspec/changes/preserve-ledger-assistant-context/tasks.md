## 1. 思考

- [x] 查明旧轮工具结果在请求组装中的丢失点，并核对 DeepSeek 执行、压缩和技能目录。
- [x] 定级 A。影响推理合同、持久恢复、上下文预算与跨端行为。

## 2. 计划

- [x] 确定保留 Koog 和 DeepSeek 技能重读语义。
- [x] 用户确认首版仅自动压缩，供应商明确拒绝超长输入时只自动重试该模型调用一次。

## 3. 任务拆分

- [x] 将完整工具往返保留及目录重读与后续压缩和回查分步验收。

## 4. 构建

- [x] 让模型窗口保留预算内的旧轮工具往返，覆盖取消后更正的连续性。
- [ ] 实现按来源引用的只读结果回查、预算规划和安全压缩。

## 5. 审查

- 首步独立复核以 `c139ea3f7` 为比较基线，发现历史更正可能脱离原草稿。修复后复核同意以完整轮边界选取历史，实际 Koog 测试检查取消结果、原调用 ID 和更正原文；单轮自身超过硬限额留待压缩一步处理。
- [ ] 独立核查财务范围、闭合边界、鉴权及旧会话兼容。

## 6. 测试与 QA

- 首步在 `c139ea3f7` 之上验证，取消更正的两条预算回归先失败，修复后通过。`./gradlew --offline --no-configuration-cache :shared:testAndroidHostTest --tests '*LedgerAssistant*' :shared:compileKotlinWasmJs :shared:compileKotlinIosSimulatorArm64` 及 `./gradlew --offline --no-configuration-cache :backend:test --tests '*LedgerAssistantInferenceTest'` 通过。三端共用推理窗口，无页面或交互改动。后续自动压缩和实际 Web 验收仍待完成。
- [ ] 覆盖旧轮追问、强制压缩、重启、技能重读、写入收据及 Web 和原生端。

## 7. 发布

- [ ] 核对功能地图、回滚与相称验证，按授权提交。
