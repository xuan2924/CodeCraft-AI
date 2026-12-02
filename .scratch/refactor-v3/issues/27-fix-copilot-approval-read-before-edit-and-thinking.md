# 27: 修复 Read-Before-Edit 绕过、审批中断/理由回填、Thinking 签名与压缩死循环

**What to fix:** 修复 `CopilotTools.execEditFile` 在报错前覆写 `observedHashes` 导致 Read-Before-Edit 可重试绕过的漏洞；修复审批遇到 STOP 误记 `REJECTED`、STEER 不唤醒审批挂起、丢弃拒绝理由与 `approvalId==null` NPE；修复跨供应商/Anthropic `thinking_signature` 缺失导致 400 的问题；修复 80% 压缩无进展死循环；同步 `prompts/copilot/system.txt` 工具名。

**Blocked by:** 07

**Status:** done

**Source:** Standards & Spec review of ticket 07

## Acceptance Criteria
- [ ] `CopilotTools.execEditFile` 检测到 `FILE_CHANGED_SINCE_READ` 时**不再**覆写 `observedHashes`，强制模型重新调用 `read_file` 后才能编辑，并有单测验证连续重试仍被拒
- [ ] `awaitApproval` 不再吞掉 `InterruptedException`（恢复中断位并按 `CANCELLED` 处理 STOP）；`STEER` 命令唤醒 `pendingApprovals` 结束等待并按 `STEERED` 闭合；`decideApproval` 校验 `approvalId` 非空（否则抛 `BusinessException`）并将用户拒绝理由 `reason` 完整回填模型（含前端理由输入）
- [ ] `CopilotStore` 持久化 `thinking_signature` 或在 `buildWireMessages` 中对无签名的 `thinking` 块及跨供应商历史严格剥离，确保切换供应商或 Anthropic 续聊不触发 400，并补齐单测
- [ ] `compactInline` 增加 `newThroughSeq > conv.summaryThroughSeq()` 守卫避免尾部长工具批导致每步重复压缩，并补齐“压缩不破坏工具闭合”单测
- [ ] 更新 `backend/server/src/main/resources/prompts/copilot/system.txt` 中的工具名为当前真实名称（`read_file`/`list_files`/`edit_file`/`write_file`/`read_skill`/`spawn_subagent`）
- [ ] `mvn test` 通过

## References
- `backend/server/src/main/java/ai/codecraft/copilot/{CopilotTools,CopilotAgentLoop,CopilotStore,CopilotDtos}.java`
- `backend/server/src/main/resources/prompts/copilot/system.txt`
- `frontend/src/components/ChatThread.vue`、`frontend/src/lib/api.ts`
- 不变量 #2、#5（`.scratch/refactor-v3/spec.md`）

## Comments

- 修复 `execEditFile`：`FILE_CHANGED_SINCE_READ` 不再写 `observedHashes`；单测 `fileChangedSinceReadIsNotRebaselinedAndRetriesStayRejectedUntilFreshRead` 覆盖连续重试仍拒绝、重新 `read_file` 后才可编辑。
- 审批：`ApprovalResult`（APPROVED/REJECTED/CANCELLED/STEERED）贯穿工具层；STOP 中断恢复中断位并返回 CANCELLED，STEER 唤醒 `pendingApprovals` 并以 STEERED 闭合，`decideApproval` 空 `approvalId` 抛 `BusinessException(BAD_REQUEST)`，拒绝 `reason` 经控制总线与工具结果完整回填模型；前端 `ChatThread` 增加理由输入并经 `api.ts` 提交。测试：`rejectionReasonIsFullyFedBack...`、`steerWakesPendingApproval...`、`stopDuringApprovalWait...`、`decideApprovalRejectsBlankId...`、`ChatThread.test.ts`。
- Thinking 签名：新增 Flyway `V2__copilot_thinking_signature.sql`，`CopilotStore` 读写 `thinking_signature`；`buildWireMessages` 仅重放同协议且有签名的 thinking，无签名/跨供应商一律剥离。测试：`signedThinkingIsPersistedAndReplayedForAnthropicContinuation`、`buildWireMessagesStripsUnsignedAndCrossProviderThinking...`、真实 PG `SchemaCascadeIntegrationTest#copilotStorePersistsAndReadsThinkingSignature`。
- 压缩：`compactInline` 增加 `newThroughSeq > conv.summaryThroughSeq()` 守卫；测试 `compactionBacksOffTailToolBatchSoWireHistoryStaysClosed` 验证尾部长工具批不拆断工具闭合，`compactionSkipsWhenThroughSeqWouldNotAdvance` 验证不重复压缩。
- `prompts/copilot/system.txt` 工具名改为 `list_files`/`read_file`/`grep`/`edit_file`/`write_file`/`bash`/`run_tests`/`read_skill`/`spawn_subagent`/`web_search`。

验证命令与结果（worktree `D:\hot\prototype\cc-v3-wt-27`）：

- `cd backend/server && ./mvnw -q validate`：exit 0（Checkstyle）。
- `cd backend/server && ./mvnw test`：合入 `feat/refactor-v3-fixes`（d762d08）后 `Tests run: 110, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`（含 Docker 真实 PG17 的 SchemaCascadeIntegrationTest 7 项）。
- `cd frontend && npm run typecheck && npm run lint && npm run test:unit`：合入后均通过；`Test Files 13 passed (13)`，`Tests 43 passed (43)`。
- 未运行：`CopilotPostgresRedisIT`（需 `CODECRAFT_IT_PG_URL`/`CODECRAFT_IT_REDIS_HOST` 环境，默认跳过）。
