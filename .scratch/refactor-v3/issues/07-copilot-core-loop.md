# 07: Copilot 任务主链路（Agent Loop、Steer、Follow-up、审批与闭合）

**What to build:** 用户在 ChatThread 发起 Copilot 任务，虚拟线程流式 Agent Loop 读写工作区、跑测试；ASK 模式下修改提案逐次审批；运行中可 Steer，可排队 Follow-up；取消、Steer 或实例租约过期时 `tool_calls` 都被补齐闭合；跨实例 STOP / STEER 经 Pub/Sub 送达；前端经单一 SSE 实时展示，重连后拉快照对账。

**Blocked by:** 03, 04, 05

**Status:** ready-for-agent

- [ ] 每个 `tool_call` 都有对应 `tool_result`：取消 → `CANCELLED`、Steer → `STEERED`、租约过期 → `INTERRUPTED`，各有注入故障测试
- [ ] 工具批次与结果同事务提交；POST 补全不自动重试
- [ ] AI 编辑校验 `observedSha256`（Read-Before-Edit），与 04 的 revision CAS 一致
- [ ] 审批用内存等待，拒绝理由回填模型；AUTO 不扩大可访问路径
- [ ] Follow-up 在当前任务彻底结束后按序启动
- [ ] 另一实例发出 STOP 能终止本实例虚拟线程
- [ ] 80% 上下文行内压缩不破坏工具闭合
- [ ] 跨供应商历史剥离 thinking 签名
- [ ] SSE 断线重连后状态与服务端快照一致

## Review scope

- Commits：`e6ca21d`（copilot 主循环部分）、`1d161cb`（Pub/Sub、Task Lease）、`7722c9e`（ChatThread、sse.ts）
- 删除核对：`a63e141` 中 copilot 模块
- 路径：`backend/server/src/main/java/ai/codecraft/copilot/`、`backend/server/src/main/java/ai/codecraft/redis/`、`frontend/src/components/ChatThread.vue`、`frontend/src/lib/sse.ts`
- 相关文档：`docs/design/copilot-loop-and-tools.md`、`docs/design/task-recovery-and-realtime.md`、ADR-0001

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java：`mvn test` 通过（`CopilotAndExerciseInvariantsTest` 4 项仅测 `CopilotTools` 局部规则与 `ControlBus.deliverLocal`，对 `CopilotAgentLoop`、`CopilotStore`、`SseHub` 为 0 覆盖）。
  - Frontend：`npm run typecheck` / `lint` / `test:unit` 通过（无 `ChatThread.vue` 与 `sse.ts` 单测）。
- **真实 Docker / Redis 实跑**：未测（尚无跨实例 Redis Pub/Sub STOP/STEER 与租约过期故障注入集成测试）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`CopilotAgentLoop.java:491,588-605` & `CopilotStore.java:241-248`**（`AGENTS.md` 原则 2、`backend/AGENTS.md:15`）：`runSubagent` 创建 `RUNNING` 子任务从未写/续 Redis 租约，而 `recoverExpiredLeases` 扫全量活跃任务（含 `SUBAGENT`），致运行超 20s 的子任务被误判过期并调用父会话 `closeOpenToolCalls` 破坏工具配对；且 `:592` 直调 `Instant.now()` 未用注入 `Clock`。
2. **`SseHub.java:22,31-44` & `RedisPubSubConfig.java:24-34`**（`backend/AGENTS.md:8,15` 流/线程池有界）：`emitters` 无单演练及全局数量上限；`RedisMessageListenerContainer` 未配边界 `TaskExecutor` 且监听线程同步 `emitter.send()`，单慢客户端阻塞广播。
3. **`CopilotAndExerciseInvariantsTest.java:43-164`**（`AGENTS.md` 原则 2）：对 `CopilotAgentLoop`/`CopilotStore`/`SseHub` 均为 0 覆盖。
4. **`CopilotTools.java:203` & `CopilotAgentLoop.java:243-248,545`**（`backend/AGENTS.md:8,15`）：宽泛捕获 `Exception` 吞掉 `InterruptedException` 未恢复中断位；`decideApproval` 未校验 `req.approvalId()` 非空，`Map.of` 抛 NPE（500）。
5. **`RedisStateService.java:92`**（`backend/AGENTS.md:13`）：`ControlLease` 明文暴露 `token`。
6. **`ChatThread.vue:204-209,215-223`**（`frontend/AGENTS.md:14`）：取消 Follow-up 纯图标按钮与 `<textarea>` 缺 `aria-label`/`<label>`。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Divergent Change*：`CopilotAgentLoop.java:71-756` 耦合 6 类职责；`STEER`（`:569-575`）不唤醒 `pendingApprovals`；`leaseScheduler` 心跳（`:342-343`）未 `try/catch` 遇异常永久停摆；`askBtw`（`:263`）未纳入 `@PreDestroy`。
- *TOCTOU 竞态*：`CopilotStore.nextSeq(:168-172)` 无行锁；`send`（`:200-204`）查重与建任务非原子；`SseHub.register/remove` 孤立 `Set` 竞态。
- *Primitive Obsession / Speculative Generality*：`CopilotStore` 状态全裸字符串；`mapMessage:345` 静默吞异常无日志；`ApprovalDecisionRequest.reason` 未使用。
- *前端细节*：`ChatThread.vue:42-50,80` 流式滚动每 token `nextTick` 缺 `rAF` 节流，`v-memo` 漏 `toolCalls`/`badge`；`sse.ts:67,98` 回调未判 `closed` 且未清旧 `reconnectTimer`。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `docs/design/copilot-loop-and-tools.md`、`docs/adr/0001`（旧类、持久化提案、默认 `ASK`）、`docs/design/task-recovery-and-realtime.md`、`GLOSSARY.md`、`backend/AGENTS.md`、`frontend/AGENTS.md` 均与 v3 实现脱节。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **故障注入与核心单测全缺**：`CANCELLED`/`STEERED`/`INTERRUPTED` 三类故障注入测试、跨实例 STOP、Follow-up 按序启动、80% 压缩闭合、跨供应商 thinking 剥离、SSE 重连对账测试均为 0。
2. **工具批次未同事务提交**：`CopilotAgentLoop.java:391,442` 将 `ASSISTANT(tool_calls)` 与各 `TOOL` 拆为多次独立事务；`closeOpenToolCalls` 与状态更新分事务；`nextSeq` 无行锁。
3. **审批拒绝理由未回填模型**：`decideApproval(:247)` 丢弃 `reason`，`pendingApprovals` 仅存 `Boolean`，`CopilotTools(:277,310,332)` 硬编码 `"User rejected..."`，前端也无理由输入。
4. **优雅停机未收敛**：`shutdown(:151-162)` 仅发 `interrupt()` 即返回，不等虚拟线程完成 `finally` 闭合与释租约。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- `a63e141`（旧 `modules/copilot/` 235 文件）与 `18e0124`（旧 `frontend/src/copilot/` 54 文件）已清理，无计划外功能新增（`AUTO` 受 `editableRoots` 约束、POST 无重试、`handleCopilotSend` 已先调 `ensureSaved()`）；但旧故障测试未补回；`prompts/copilot/system.txt` 仍残留旧工具名（`read/find/edit/write/load_skill/delegate_task`）。

**(c) 实现有误 (Incorrect Implementation)**
1. **Read-Before-Edit 校验被自毁**：`CopilotTools.execEditFile(:263)` 在报 `FILE_CHANGED_SINCE_READ` 前覆写 `observedHashes` 为最新 `sha256`，模型直接重试即可绕过。
2. **租约回收误杀活跃 Subagent 破坏闭合**：`recoverExpiredLeases(:591)` 误杀无续租的 `SUBAGENT` 并向父会话插 `INTERRUPTED`，随后父任务再写同 `toolCallId` 致重复 `TOOL` 结果。
3. **审批遇 STOP/STEER 行为错误**：`awaitApproval(:545)` 吞 `InterruptedException` 返 `false`，STOP 误记 `REJECTED` 而非 `CANCELLED`；`STEER` 不唤醒 `pendingApprovals` 致审批期 Steer 卡死至 10 分钟超时。
4. **thinking 签名处理错误**：`CopilotStore` 未存 `thinking_signature`，但 `buildWireMessages(:645)` 在 `ANTHROPIC` 时回传无签名 `thinking` 块致 400；同协议跨供应商亦未剥离。
5. **SSE 重连对账不全**：`WorkspaceView.loadAll(:95-117)` 重连未清残留 `copilotStreamText/Thinking`、未对账 `pendingApproval`（刷新后审批卡片丢失）、未重载未脏打开文件。
6. **压缩无进展重复触发**：`compactInline(:676)` 未判 `newThroughSeq <= conv.summaryThroughSeq()`，尾部长工具批回退后每步重复调压缩模型。

**Summary:** Standards: 6 hard violations, 4 smell groups (worst: `CopilotAgentLoop.java:491,588-605` `runSubagent` 无租约被 `recoverExpiredLeases` 误杀并破坏父会话闭合，且主循环 0 单测); Spec: 4 missing/partial areas, 6 incorrect implementations (worst: `tool_calls↔tool_result` 闭合不变量多处破损且 `CANCELLED`/`STEERED`/`INTERRUPTED` 故障注入测试均为 0).

**已建修复票**：`26-fix-copilot-tool-closure-tx-and-lease-recovery.md`、`27-fix-copilot-approval-read-before-edit-and-thinking.md`、`28-fix-sse-hub-bounds-and-reconnect-reconciliation.md`。
