## 1. 思考

- [x] 用户确认模型不可回查已压缩的原始工具调用。B 类工具目录及兼容范围收敛。

## 2. 计划

- [x] 比对 DeepSeek 默认会话历史和工具输出策略，更新方案和行为合同。

## 3. 任务拆分

- [x] 先验收模型目录、旧历史及压缩通知，再移除模型回查。

## 4. 构建

- [x] 工具目录回归在 `68a07e707` 上因旧工具仍存在而失败。移除模型工具和宿主注册，兼容旧会话模型视图。

## 5. 审查

- [x] 独立契约复核确认目录和新响应白名单均已撤下。根据复核补充已保存助手正文的引用清理与拒绝新调用测试。当前用户文本和设备原始会话保持可核对。旧历史上的标签复用原布局。旧记录曾含极大回查结果时，客户端可能先按原始尺寸估算压力再由代理剔除。

## 6. 测试与 QA

- [x] 基线 `68a07e707`。执行 `./gradlew --offline --no-configuration-cache -Pkotlin.incremental=false :backend:test --tests "*LedgerAssistantInferenceTest" --tests "*OpenApiContractTest" :shared:testAndroidHostTest --tests "*LedgerAssistant*" :shared:compileKotlinWasmJs :shared:compileKotlinIosSimulatorArm64` 的分步等价命令通过。仓库外 `~/.paseo/qa/retire-ledger-result-*.log` 保留复现及结果。Ktor 与 Koog 测试核对实际请求组装及旧工具拒绝。本步只改三端共享推理和服务端检查，页面及已有历史展示未修改。

## 7. 发布

- [x] 同步功能地图及推理说明。旧设备记录可继续读取，模型回查的撤除仅归入该能力，无需新增通用规则。
