# 16: 修复模型保存测连通、Anthropic 思考模式探测与 Gateway 安全/取消缺口

**What to fix:** 实现保存模型时同步测连通（或修复平台模型表单绑定与测试入口）；修复 Anthropic 思考模式下 `maxOutputOverride=64 <= budget(1024)` 必败的 bug；为 `ModelGateway` 补齐超时/中断取消底层请求、错误消息 Key 脱敏、7 位密钥 `SecretCipher.mask` 泄露与 `ModelConfigRequest.toString()` 脱敏；修复 `SettingsView.vue` 可访问性与异常处理，清理废弃 `prompts/platform/check.txt`，并补齐 `ModelGateway` 确定性测试。

**Blocked by:** 03

**Status:** ready-for-agent

**Source:** Spec & Standards review of ticket 03

## Acceptance Criteria
- [ ] 保存个人/平台模型配置时同步触发连通性探测并返回明确结果（无超时盲目重试、探测使用合理短超时）
- [ ] 修复 `ModelGateway.probe()` 对启用 Anthropic thinking 的模型不再因 `maxOutputOverride(64) <= budget(1024)` 必败
- [ ] `ModelGateway` 在 `done.get` 超时或线程中断时主动取消底层 HTTP 请求并正确释放 `concurrencyGate`
- [ ] `ModelConfigRequest` 覆写 `toString()` 脱敏 `apiKey`；`SecretCipher.mask` 对短密钥（含 ≤8 位）绝不回显全部明文；`ModelGateway` 日志与返回客户端的异常信息对 `apiKey` 脱敏
- [ ] `SettingsView.vue` 修复平台页签独立表单与测试按钮、保存后清空 `apiKey`、补齐 `<label>`/`aria-label`/`type="button"`/空态以及 `deleteModel`/`testModel`/`deleteSkill` 异常提示
- [ ] 删除无引用的 `backend/server/src/main/resources/prompts/platform/check.txt`
- [ ] 补齐 `ModelGateway` 确定性替身测试：超时不自动重试、超时取消上游、Anthropic 思考模式探测成功、错误脱敏

## References
- `backend/server/src/main/java/ai/codecraft/model/{ModelController,ModelConfigService,ModelDtos,ModelGateway,SecretCipher}.java`
- `frontend/src/views/SettingsView.vue:46-96,199-237,274-279,336-341`
- `backend/server/src/main/resources/prompts/platform/check.txt`

## Comments
