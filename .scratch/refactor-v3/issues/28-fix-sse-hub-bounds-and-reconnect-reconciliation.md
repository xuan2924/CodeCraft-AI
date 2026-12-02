# 28: 修复 SseHub 连接/线程池无界与前端 SSE 重连快照对账、节流及可访问性

**What to fix:** 为 `SseHub` 增加单演练与全局 emitter 上限、修复 `register/remove` 竞态，为 `RedisMessageListenerContainer` 配置有界 `TaskExecutor` 并避免慢客户端阻塞 Pub/Sub 监听线程；修复前端 `sse.ts` 与 `WorkspaceView.loadAll` 重连对账缺失（残留流式缓冲、`pendingApproval` 丢失、未脏文件未重载）以及 `ChatThread.vue` 滚动节流、`v-memo` 漏字段与可访问性。

**Blocked by:** 07

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 07

## Acceptance Criteria
- [ ] `SseHub` 强制单演练与全局连接数上限，使用原子 `compute`/`computeIfPresent` 消除 `register/remove` 孤立 `Set` 竞态，将慢客户端写操作与 Redis Pub/Sub 监听线程解耦
- [ ] `RedisPubSubConfig` 为 `RedisMessageListenerContainer` 配置显式有界线程池与拒绝策略
- [ ] 后端 `ConversationDetailView` 返回当前挂起的 `pendingApproval` 元数据；前端 `WorkspaceView.loadAll` 重连对账时清空残留 `copilotStreamText`/`copilotStreamThinking`、恢复 `pendingApproval` 卡片并重载已打开且未脏的文件内容
- [ ] `frontend/src/lib/sse.ts` 在所有回调前检查 `closed`，并在调度新重连前清理旧 `reconnectTimer`
- [ ] `ChatThread.vue` 为流式自动滚动增加 `rAF` 节流，`v-memo` 补齐 `item.badge`/`item.toolCalls`/`item.toolName`，为取消 Follow-up 图标按钮与 `<textarea>` 补齐 `aria-label`/`<label>`
- [ ] 新增后端 `SseHub` 并发上限单测与前端 SSE 重连快照对账单测

## References
- `backend/server/src/main/java/ai/codecraft/redis/{SseHub,RedisPubSubConfig}.java`
- `backend/server/src/main/java/ai/codecraft/copilot/CopilotDtos.java`
- `frontend/src/{lib/sse.ts,components/ChatThread.vue,views/WorkspaceView.vue:95-117}`
- 不变量 #7（`.scratch/refactor-v3/spec.md`）、`backend/AGENTS.md:8,15`、`frontend/AGENTS.md:14`

## Comments
