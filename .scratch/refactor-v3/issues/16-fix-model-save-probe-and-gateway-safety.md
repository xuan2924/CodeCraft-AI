# 16: 修复模型保存测连通、Anthropic 思考模式探测与 Gateway 安全/取消缺口

**What to fix:** 实现保存模型时同步测连通（或修复平台模型表单绑定与测试入口）；修复 Anthropic 思考模式下 `maxOutputOverride=64 <= budget(1024)` 必败的 bug；为 `ModelGateway` 补齐超时/中断取消底层请求、错误消息 Key 脱敏、7 位密钥 `SecretCipher.mask` 泄露与 `ModelConfigRequest.toString()` 脱敏；修复 `SettingsView.vue` 可访问性与异常处理，清理废弃 `prompts/platform/check.txt`，并补齐 `ModelGateway` 确定性测试。

**Blocked by:** 03

**Status:** done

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

### 诊断（2026-12-02）
- 卡死根因在测试夹具而非生产代码：两个取消用例的 try-with-resources 先关闭 `serverPool` 再关闭 `serverSocket`，accept 线程永久阻塞在 `accept()`，`ExecutorService.close()` 等不到终止。用 `jstack` 定位到 `ModelSaveProbeAndGatewaySafetyTest:355` 的 `ExecutorService.close`，已把 `serverSocket` 调整为先关闭。
- 修复夹具后的 RED：`probeSucceedsForAnthropicThinkingEnabledModel`（maxOutput=64 ≤ budget=1024）、`probeUsesShortTimeoutAndNeverAutoRetriesOnTimeout`（探测读超时 60s）、两个取消用例（超时/中断后上游 TCP 未断开）。
- 错误脱敏测试原先因 JDK 在固定长度流式模式下丢弃 401 错误体而“假绿”；改用 400 响应体并断言错误仍可读（含 "Incorrect API key"）后再脱敏，测试才真正覆盖泄漏路径。

### 实现
- 保存个人/平台模型后同步探测并返回 `ModelSaveResult(config, probe)`；探测读/连接超时封顶 10s，不作自动重试；平台页签使用独立表单。
- Anthropic thinking 探测下限修正：`max_tokens` 至少为 `budget+1`。
- `ModelGateway` 用 `CallCancellation` 在 `done.get` 超时/线程中断时 disconnect 上游连接并中断读取线程；`concurrencyGate` 始终在 finally 释放。
- `SecretCipher.mask` 对 ≤8 位密钥一律 `****`；新增 `SecretCipher.redact`，`ModelConfigRequest.toString()`、网关日志与客户端错误消息统一脱敏。
- `SettingsView.vue`：平台独立表单与测试按钮、保存后清空 apiKey、label/aria-label/`type="button"`、四个空态、删除/测试/删除 Skill 异常提示；新增 `SettingsView.test.ts`。
- 删除未被引用的 `prompts/platform/check.txt`。

### 验证（本机，合入 `feat/refactor-v3-fixes` 后复跑）
- `cd backend/server && ./mvnw -Dtest=ModelSaveProbeAndGatewaySafetyTest -DfailIfNoTests=false test` → 9 tests, 0 failures。
- `cd backend/server && ./mvnw test` → 113 tests, 0 failures, BUILD SUCCESS（含真实 PG 的 `SchemaCascadeIntegrationTest` 6 项）。
- `cd frontend && npm run typecheck && npm run lint && npm run test:unit` → 通过；单测 14 文件 / 51 用例（含新增 `SettingsView.test.ts`）。
- `go -C backend/sandbox test -count=1 ./...` 与 `go -C backend/sandbox vet ./...` → 通过（合入分支的 Go 改动回归）。
- `node scripts/verify.mjs --docs` → 0 error(s), 26 docs scanned。
- 以上为 Java 替身/本机单测与真实 PG 集成测试，未做真实 Docker 沙箱或浏览器实跑。
