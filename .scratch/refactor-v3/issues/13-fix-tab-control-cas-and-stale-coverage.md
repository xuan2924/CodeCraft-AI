# 13: 修复多标签页控制权 Lua CAS 语义、写接口覆盖与并发测试

**What to fix:** 为 `TAKEOVER_CONTROL_SCRIPT` 增加 expected generation（或原持有者检查）确保并发抢占只有一方成功，将 `verifyControl` 改为单次原子 Lua 校验+续期；为所有演练写接口补齐 `X-Control-Token` 校验并在前端所有写路径统一处理 `409 STALE_CONTROL`；补齐 Redis Session 与并发控制权测试。

**Blocked by:** 02

**Status:** ready-for-agent

**Source:** Spec review of ticket 02

## Acceptance Criteria
- [ ] `TAKEOVER_CONTROL_SCRIPT` 支持原子 CAS 语义，并发抢占测试验证只有一方成功、另一方收到冲突或需重取
- [ ] `verifyControl` 改由单次 Lua 脚本原子完成 Token 校验与 TTL 续期，并注入可控 `Clock`
- [ ] 补齐以下写接口的 `X-Control-Token` 校验：`DELETE /api/exercises/{id}`、`PUT /api/exercises/{id}/settings`、`POST .../copilot/conversations`、`/btw`、`POST .../interviewer/messages`、`.../report/retry`
- [ ] 前端所有演练写操作（`WorkspaceView.vue` / `stores/workspace.ts`）收到 `409 STALE_CONTROL` 均统一切换 `controlStatus = 'STALE'` 并给出明确接管提示，不漏 `try/catch`
- [ ] 补齐确定性单测/集成测试：Redis Session 登录/登出/过期、多标签页并发抢占互斥、旧标签页写返回 `409 STALE_CONTROL`

## References
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:51-56,146-158,177`
- `backend/server/src/main/java/ai/codecraft/exercise/ExerciseController.java:73-86`
- `backend/server/src/main/java/ai/codecraft/copilot/CopilotController.java:40,129`
- `backend/server/src/main/java/ai/codecraft/ai/AiController.java:33,48`
- `frontend/src/stores/workspace.ts:149`、`frontend/src/views/WorkspaceView.vue:145-265`
- 不变量 #3（`.scratch/refactor-v3/spec.md`）

## Comments
