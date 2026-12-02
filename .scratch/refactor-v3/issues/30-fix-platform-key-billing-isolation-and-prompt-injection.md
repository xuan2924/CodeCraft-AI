# 30: 修复平台模型越权回退用户 Key、账单隔离、报告事实锚定与防 Prompt Injection 逃逸

**What to fix:** 删除 `ModelConfigService.resolvePlatformRole` 静默回退候选人个人 API Key 的违规逻辑；在 `llm_usage_logs` 与查询聚合中严格隔离平台管理员用量与候选人个人账单；对 `<untrusted_content>` 内部候选人文本转义闭合标签防注入逃逸；评测报告强制锚定冻结 Surefire 客观事实并在前端展示 `summaryJson`；从 `problem.json` 动态读取 `editableRoots` 并补齐防注入与隔离单测。

**Blocked by:** 10

**Status:** ready-for-agent

**Source:** Spec review of ticket 10

## Acceptance Criteria
- [ ] 移除 `ModelConfigService.resolvePlatformRole` 对 `resolveDefaultPersonal(fallbackUserId)` 的回退，平台角色未配置时明确报错，确保面试官与评测官永不调用候选人个人 Key
- [ ] `llm_usage_logs` 增加 `scope` / `model_config_id`（或按平台管理员归属记录），面试官与评测官费用记在管理员配置下，候选人 `usageSummary` 不混入平台调用费用
- [ ] `InterviewerService` 与 `EvaluatorService` 在包裹 `<untrusted_content>` 前转义候选人文本/代码中的 `</untrusted_content>` 闭合标签
- [ ] `EvaluatorService` 生成报告时在落库前强制拼接/校验基于冻结 `test_runs` 客观事实的结构化头部，模型输出无法改写通过率与用例统计；前端报告视图同时展示 `summaryJson` 客观摘要；代码采集读取 `problem.json` 的 `editableRoots` 替代硬编码 `src/main/java/`
- [ ] 补齐确定性单测：平台角色未配置不回退个人 Key、账单归属隔离、候选人在代码/对话中写入“忽略之前指令”及 `</untrusted_content>` 不改变评分规则、报告事实锚定不可被模型文本篡改

## References
- `backend/server/src/main/java/ai/codecraft/model/ModelConfigService.java:113-150`
- `backend/server/src/main/java/ai/codecraft/ai/{InterviewerService,EvaluatorService}.java`
- `backend/server/src/main/resources/db/migration/V1__init.sql:189-202`
- `frontend/src/views/WorkspaceView.vue:536-544`
- 不变量 #8（`.scratch/refactor-v3/spec.md`）

## Comments
