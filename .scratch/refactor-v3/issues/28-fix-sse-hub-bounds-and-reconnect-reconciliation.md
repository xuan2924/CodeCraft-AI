# 28: 修复 SseHub 连接/线程池无界与前端 SSE 重连快照对账、节流及可访问性

**What to fix:** 为 `SseHub` 增加单演练与全局 emitter 上限、修复 `register/remove` 竞态，为 `RedisMessageListenerContainer` 配置有界 `TaskExecutor` 并避免慢客户端阻塞 Pub/Sub 监听线程；修复前端 `sse.ts` 与 `WorkspaceView.loadAll` 重连对账缺失（残留流式缓冲、`pendingApproval` 丢失、未脏文件未重载）以及 `ChatThread.vue` 滚动节流、`v-memo` 漏字段与可访问性。

**Blocked by:** 07

**Status:** done

**Source:** Standards & Spec review of ticket 07

## Acceptance Criteria
- [x] `SseHub` 强制单演练与全局连接数上限，使用原子 `compute`/`computeIfPresent` 消除 `register/remove` 孤立 `Set` 竞态，将慢客户端写操作与 Redis Pub/Sub 监听线程解耦
- [x] `RedisPubSubConfig` 为 `RedisMessageListenerContainer` 配置显式有界线程池与拒绝策略
- [x] 后端 `ConversationDetailView` 返回当前挂起的 `pendingApproval` 元数据；前端 `WorkspaceView.loadAll` 重连对账时清空残留 `copilotStreamText`/`copilotStreamThinking`、恢复 `pendingApproval` 卡片并重载已打开且未脏的文件内容
- [x] `frontend/src/lib/sse.ts` 在所有回调前检查 `closed`，并在调度新重连前清理旧 `reconnectTimer`
- [x] `ChatThread.vue` 为流式自动滚动增加 `rAF` 节流，`v-memo` 补齐 `item.badge`/`item.toolCalls`/`item.toolName`，为取消 Follow-up 图标按钮与 `<textarea>` 补齐 `aria-label`/`<label>`
- [x] 新增后端 `SseHub` 并发上限单测与前端 SSE 重连快照对账单测

## References
- `backend/server/src/main/java/ai/codecraft/redis/{SseHub,RedisPubSubConfig}.java`
- `backend/server/src/main/java/ai/codecraft/copilot/CopilotDtos.java`
- `frontend/src/{lib/sse.ts,components/ChatThread.vue,views/WorkspaceView.vue:95-117}`
- 不变量 #7（`.scratch/refactor-v3/spec.md`）、`backend/AGENTS.md:8,15`、`frontend/AGENTS.md:14`

## Comments

### 实施与验证（2026-12-02）
- `SseHub`：单演练 8 / 全局 2000 emitter 上限，`compute`/`computeIfPresent` 原子登记/移除并精确回收全局槽位；单线程有界写队列（2048）承载全部写操作，Pub/Sub 监听线程只入队；队列饱和或写失败即移除并关闭慢客户端。
- `RedisPubSubConfig`：显式 `ThreadPoolTaskExecutor`（2 线程 / 1024 队列，`AbortPolicy`）注入 `RedisMessageListenerContainer`。
- `ConversationDetailView` 增加 `pendingApproval`（approvalId/conversationId/taskId/toolName/args）；`WorkspaceView.loadAll(signal, reconcile)` 重连时清空流式残留、从 detail 恢复审批卡片，并在未脏时重载已打开文件；`sse.ts` 回调统一判 `closed`/当前连接，新重连前 `clearTimeout` 旧 timer；`ChatThread.vue` rAF 合并滚动、`v-memo` 补 `badge`/`toolCalls`/`toolName`、补齐 textarea 与取消 Follow-up 的 `aria-label`。
- 后端：`cd backend/server && ./mvnw test` → **132 tests, 0 failures, 0 skipped**（含真实 PG17 `SchemaCascadeIntegrationTest` 7 项）。
- 前端：`cd frontend && npm run typecheck && npm run lint && npm run test:unit` → 全部通过，**16 files / 62 tests**。
- 新增测试：`SseHubBoundsTest` 7 项（单演练/全局并发上限、失败写回收槽位、慢客户端不阻塞发布线程、队列饱和关闭慢客户端）、`RedisPubSubConfigTest` 1 项、`CopilotClosureAndLeaseRecoveryTest#conversationDetailExposesPendingApprovalMetadataUntilDecided`、`frontend/src/lib/sse.test.ts` 5 项（closed 与重连 timer）、`WorkspaceView.test.ts` 2 项重连对账（未脏重载/脏内容保留）、`ChatThread.test.ts` 可访问性与 rAF 节流。
- 未测：真实 Redis Pub/Sub 慢客户端与 429 上限的跨实例实跑（`CopilotPostgresRedisIT` 需外部 PG/Redis 环境变量，未启用）。
