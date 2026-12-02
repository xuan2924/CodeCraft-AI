# 26: 修复 Copilot 工具闭合原子事务、Subagent 租约误杀、优雅停机并补齐故障注入测试

**What to fix:** 将 `ASSISTANT(tool_calls)`、工具结果批次、状态更新与 `closeOpenToolCalls` 收敛进原子事务并锁会话行防 `nextSeq` 并发冲突；修复 Subagent 无续约被 `recoverExpiredLeases` 在 20 秒后误杀并破坏父线工具闭合的问题，传播父任务取消并闭合 Subagent 自身 `tool_calls`；修复 `leaseScheduler` 异常停摆与 `@PreDestroy` 未等待虚拟线程收尾；补齐 `CANCELLED`/`STEERED`/`INTERRUPTED`/跨实例 STOP/Follow-up 故障注入测试。

**Blocked by:** 07, 08

**Status:** done

**Source:** Standards & Spec review of tickets 07, 08

## Acceptance Criteria
- [x] `CopilotStore` 在同一事务内提交工具批次及其 `tool_result`（含 `closeOpenToolCalls` 与任务状态转换），`nextSeq` 锁定会话行防止 `(conversation_id, seq)` 并发冲突，`send()` 查重与建任务原子化
- [x] `listAllActiveTasks()` 与 `recoverExpiredLeases()` 区分 `MAIN` 与 `SUBAGENT`（或为 Subagent 续约独立租约且仅闭合对应子会话），绝不误杀运行中 Subagent 或向父会话重复插入 `INTERRUPTED`
- [x] `runSubagent()` 接收父任务 `ActiveRun`/取消信号，父任务取消或结束时立即中止 Subagent、标为 `CANCELLED` 并闭合 Subagent 自身所有未完成 `tool_calls`
- [x] `leaseScheduler` 心跳任务用 `try/catch` 兜底不因单次 Redis 抖动永久停摆；`recoverExpiredLeases()` 改用注入的 `Clock`；`shutdown()` 在 `@PreDestroy` 等待在途主任务与 BTW 虚拟线程完成 `finally` 闭合落库（带合理超时）
- [x] 补齐确定性故障注入与单测：取消 → `CANCELLED`、Steer → `STEERED`、租约过期 → `INTERRUPTED`、跨实例 Redis Pub/Sub STOP 终止虚拟线程、Follow-up 在当前任务彻底结束后按序启动、Subagent 取消闭合
- [x] `mvn test` 通过

## References
- `backend/server/src/main/java/ai/codecraft/copilot/{CopilotAgentLoop,CopilotStore}.java`
- `backend/server/src/test/java/ai/codecraft/CopilotAndExerciseInvariantsTest.java`
- 不变量 #5、#7（`.scratch/refactor-v3/spec.md`）

## Comments
- **实现要点**：
  - `CopilotStore` 新增 `lockConversation()` (`SELECT ... FOR UPDATE`)、原子 `startMainTaskAtomically()`、`commitAssistantTurnBatch()`（`ASSISTANT(tool_calls)` + `TOOL` 结果 + 合成闭合 + Steer `USER` + 任务终态同事务提交）、`closeOpenToolCallsAndFinishTask()`、`recoverExpiredMainTask()`、`recoverExpiredSubagentTask()`、`listActiveMainTasks()`；消除 `@Transactional` 自调用。
  - `CopilotAgentLoop` 注入 `Clock` 用于 `recoverExpiredLeases()`；`recoverExpiredLeases()` 区分 `MAIN` 与 `SUBAGENT`（不误杀运行中 `SUBAGENT` 且不向父会话重复插入 `INTERRUPTED`）；`runSubagent` 续约独立租约并接收父 `ActiveRun` 取消信号，取消时标 `CANCELLED` 并闭合自身未完成 `tool_calls`；`leaseScheduler` 心跳加 `try/catch`；`@PreDestroy shutdown()` 取消并等待在途主任务与 BTW 虚拟线程完成 `finally` 闭合（带 10s 超时）；DB/SSE 闭合持久化前保护线程中断位避免中断信号导致 JDBC/Redis 中止。
- **验证（单测/替身与故障注入）**：
  - `Push-Location backend\server; mvn test; Pop-Location`（合并最新 `feat/refactor-v3-fixes` 后重跑）：Checkstyle 0 违规；61 tests run, 0 failures, 0 errors（含 `CopilotClosureAndLeaseRecoveryTest` 11 项确定性并发/故障注入/可控时钟测试、`CopilotAndExerciseInvariantsTest` 4 项及同包全量测试）。
- **验证（真实 Docker PostgreSQL 17 + Redis 7.4）**：
  - 临时拉起 `postgres:17`（Flyway `V1__init.sql`）与 `redis:7.4-alpine` 容器，运行 `mvn test -Dtest=CopilotPostgresRedisIT`：2 tests run, 0 failures, 0 errors（实测 8 线程并发 `appendMessage` `seq` 零冲突、4 线程并发 `startMainTaskAtomically` 互斥、批次约束异常整批回滚、`recoverExpiredMainTask` 恢复、跨实例 Redis Pub/Sub `STOP` 中断虚拟线程并向 PG 提交 `CANCELLED` 闭合批次）。
