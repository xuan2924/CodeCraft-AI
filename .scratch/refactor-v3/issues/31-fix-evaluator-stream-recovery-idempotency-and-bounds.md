# 31: 修复评测官 Redis Stream 崩溃恢复/重放幂等、流式内存上限与前端 Markdown 节流

**What to fix:** 为评测报告 Redis Streams 消费者补齐 `XAUTOCLAIM`/`XPENDING` PEL 崩溃恢复、`ReadOffset.from("0-0")` 建组与 `WHERE state='QUEUED'` 原子幂等守卫；为 `retryReport` 增加 `QUEUED`/`RUNNING` 互斥与限流；修复 `stopWorker` 不中断阻塞线程、异常静默吞没、流式 `StringBuilder` 无上限、`InterviewerService.listInternal` 超过 80 条丢新消息及 `MarkdownView.vue` `rAF` 节流失效问题。

**Blocked by:** 10

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 10

## Acceptance Criteria
- [ ] `RedisStateService` 与 `EvaluatorService` 实现 PEL 崩溃恢复（`XAUTOCLAIM` 认领超时未 ACK 消息，仅启动时建组一次且用 `ReadOffset.from("0-0")` 防止首条丢失），`generateReport` 用 `UPDATE ... SET state='RUNNING' WHERE exercise_id=? AND state='QUEUED'` 原子抢占防止重复生成
- [ ] `retryReport` 在已有 `QUEUED`/`RUNNING` 报告时拒绝重复入队并施加限流保护平台额度
- [ ] `stopWorker()` 中断阻塞中的 worker 线程实现快速优雅停机；`EvaluatorService` 与 `InterviewerService` 用 SLF4J 记录异常且不向客户端泄漏原始内部异常信息
- [ ] 两处流式收集 `StringBuilder` 改用有界缓冲；`InterviewerService.listInternal` 改为取最新 80 条再正序返回并加字符预算；修复 `bestBase`/`bestChal` 语义或命名并清理未使用 `prob` 参数
- [ ] `MarkdownView.vue` 修正 `rAF` 50ms 节流逻辑、在 `streaming=false` 时取消挂起 `rafId` 并补齐 `aria-live="polite"`；`WorkspaceView.vue` 为面试官模式与提示等级 `<select>` 补齐 `<label>`/`aria-label`
- [ ] 新增确定性单测：Stream 消费者未 ACK 崩溃后可被重新领取且不重复生成、`retryReport` 并发幂等拒绝、`InterviewerService` 历史截断保留最新消息

## References
- `backend/server/src/main/java/ai/codecraft/ai/{EvaluatorService,InterviewerService}.java`
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:210-250`
- `frontend/src/components/MarkdownView.vue:15-43`、`frontend/src/views/WorkspaceView.vue:683-711`
- `backend/AGENTS.md`、`frontend/AGENTS.md`

## Comments
