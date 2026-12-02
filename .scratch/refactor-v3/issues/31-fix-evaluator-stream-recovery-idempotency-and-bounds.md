# 31: 修复评测官 Redis Stream 崩溃恢复/重放幂等、流式内存上限与前端 Markdown 节流

**What to fix:** 为评测报告 Redis Streams 消费者补齐 `XAUTOCLAIM`/`XPENDING` PEL 崩溃恢复、`ReadOffset.from("0-0")` 建组与 `WHERE state='QUEUED'` 原子幂等守卫；为 `retryReport` 增加 `QUEUED`/`RUNNING` 互斥与限流；修复 `stopWorker` 不中断阻塞线程、异常静默吞没、流式 `StringBuilder` 无上限、`InterviewerService.listInternal` 超过 80 条丢新消息及 `MarkdownView.vue` `rAF` 节流失效问题。

**Blocked by:** 10

**Status:** done

**Source:** Standards & Spec review of ticket 10

## Acceptance Criteria
- [x] `RedisStateService` 与 `EvaluatorService` 实现 PEL 崩溃恢复（`XAUTOCLAIM` 认领超时未 ACK 消息，仅启动时建组一次且用 `ReadOffset.from("0-0")` 防止首条丢失），`generateReport` 用 `UPDATE ... SET state='RUNNING' WHERE exercise_id=? AND state='QUEUED'` 原子抢占防止重复生成
- [x] `retryReport` 在已有 `QUEUED`/`RUNNING` 报告时拒绝重复入队并施加限流保护平台额度
- [x] `stopWorker()` 中断阻塞中的 worker 线程实现快速优雅停机；`EvaluatorService` 与 `InterviewerService` 用 SLF4J 记录异常且不向客户端泄漏原始内部异常信息
- [x] 两处流式收集 `StringBuilder` 改用有界缓冲；`InterviewerService.listInternal` 改为取最新 80 条再正序返回并加字符预算；修复 `bestBase`/`bestChal` 语义或命名并清理未使用 `prob` 参数
- [x] `MarkdownView.vue` 修正 `rAF` 50ms 节流逻辑、在 `streaming=false` 时取消挂起 `rafId` 并补齐 `aria-live="polite"`；`WorkspaceView.vue` 为面试官模式与提示等级 `<select>` 补齐 `<label>`/`aria-label`
- [x] 新增确定性单测：Stream 消费者未 ACK 崩溃后可被重新领取且不重复生成、`retryReport` 并发幂等拒绝、`InterviewerService` 历史截断保留最新消息

## References
- `backend/server/src/main/java/ai/codecraft/ai/{EvaluatorService,InterviewerService}.java`
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:210-250`
- `frontend/src/components/MarkdownView.vue:15-43`、`frontend/src/views/WorkspaceView.vue:683-711`
- `backend/AGENTS.md`、`frontend/AGENTS.md`

## Comments
- **实现说明**：
  - `RedisStateService`：`ensureReportStreamGroup()` 改用 `ReadOffset.from("0-0")` 防止首条早于建组时丢失，并通过 Lua `XAUTOCLAIM` 脚本实现 `claimPendingReports(...)`（规避 Spring Data Redis/Lettuce `conn.execute` 单值输出截断多维响应的问题）。
  - `EvaluatorService`：worker 仅启动时建组一次（遇到 `NOGROUP` 时自动重置重试）；每次轮询先认领超时 PEL 消息；`generateReport` 用 `WHERE exercise_id = ? AND state = 'QUEUED'` 原子抢占；`retryReport` 使用 `ON CONFLICT ... WHERE state NOT IN ('QUEUED', 'RUNNING')` 原子互斥并接入 `report-retry` 令牌桶限流；`stopWorker()` 通过 `Future.cancel(true)` + 线程中断优雅停机；流式缓冲限定 `MAX_STREAM_CHARS = 128 KiB`；`bestBase`/`bestChal` 重命名为 `latestBase`/`latestChallenge`（`prob` 已在票 30 用于 `editableRoots` 故保留）。
  - `InterviewerService`：提取复用 `EvaluatorService` 的有界流式辅助与 `loadAuthority`；`listInternal` 改为先 `ORDER BY created_at DESC, id DESC LIMIT 80` 再正序返回并施加 `MAX_HISTORY_CHARS = 48,000` 字符预算；两处均用 SLF4J 记录异常并过滤非 `BusinessException` 内部细节。
  - `MarkdownView.vue` & `WorkspaceView.vue`：修正 `rAF` 50ms 二次时间校验、`streaming=false` 取消挂起 `rafId` 并立即刷新、补齐 `aria-live="polite"`；为面试官模式与提示等级 `<select>` 补充 `<label class="sr-only">` 与 `aria-label`。
- **单元测试（替身/Mock）**：
  - Java：`Push-Location backend\server; mvn test` -> 28 tests, 0 failures, Checkstyle 0 violations（含新增 `EvaluatorAndInterviewerBoundsTest` 7 项：Lua `XAUTOCLAIM`/`0-0` 建组、PEL 崩溃恢复与重复投递幂等、`retryReport` 并发互斥与限流、`stopWorker()` 线程中断、异常脱敏、面试官最新 80 条正序与字符预算、流式有界缓冲）。
  - Frontend：`Push-Location frontend; npm run typecheck; npm run lint; npm run test:unit` -> 全部通过（3 test files, 9 tests，含新增 `MarkdownView.test.ts` 3 项）。
- **真实 Docker 环境验证**：
  - 启动临时 `redis:7.4-alpine` 容器实测 `RedisStateService`：`enqueueReport` 早于 `ensureReportStreamGroup()` 时 `readReportBatch` 成功读到首条；未 ACK 超时后新消费者通过 `claimPendingReports`（Lua `XAUTOCLAIM`）成功认领并 `ackReport` 清空 PEL（`READ_OK` / `XAUTOCLAIM_OK` / `ACK_OK=true`）。PostgreSQL 未单独启库实测，SQL 条件已按 PG17 语法编写并在内存替身强制校验。
