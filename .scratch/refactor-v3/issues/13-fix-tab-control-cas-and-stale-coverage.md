# 13: 修复多标签页控制权 Lua CAS 语义、写接口覆盖与并发测试

**What to fix:** 为 `TAKEOVER_CONTROL_SCRIPT` 增加 expected generation（或原持有者检查）确保并发抢占只有一方成功，将 `verifyControl` 改为单次原子 Lua 校验+续期；为所有演练写接口补齐 `X-Control-Token` 校验并在前端所有写路径统一处理 `409 STALE_CONTROL`；补齐 Redis Session 与并发控制权测试。

**Blocked by:** 02

**Status:** done

**Source:** Spec review of ticket 02

## Acceptance Criteria
- [x] `TAKEOVER_CONTROL_SCRIPT` 支持原子 CAS 语义，并发抢占测试验证只有一方成功、另一方收到冲突或需重取
- [x] `verifyControl` 改由单次 Lua 脚本原子完成 Token 校验与 TTL 续期，并注入可控 `Clock`
- [x] 补齐以下写接口的 `X-Control-Token` 校验：`DELETE /api/exercises/{id}`、`PUT /api/exercises/{id}/settings`、`POST .../copilot/conversations`、`/btw`、`POST .../interviewer/messages`、`.../report/retry`
- [x] 前端所有演练写操作（`WorkspaceView.vue` / `stores/workspace.ts`）收到 `409 STALE_CONTROL` 均统一切换 `controlStatus = 'STALE'` 并给出明确接管提示，不漏 `try/catch`
- [x] 补齐确定性单测/集成测试：Redis Session 登录/登出/过期、多标签页并发抢占互斥、旧标签页写返回 `409 STALE_CONTROL`

## References
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:51-56,146-158,177`
- `backend/server/src/main/java/ai/codecraft/exercise/ExerciseController.java:73-86`
- `backend/server/src/main/java/ai/codecraft/copilot/CopilotController.java:40,129`
- `backend/server/src/main/java/ai/codecraft/ai/AiController.java:33,48`
- `frontend/src/stores/workspace.ts:149`、`frontend/src/views/WorkspaceView.vue:145-265`
- 不变量 #3（`.scratch/refactor-v3/spec.md`）

## Comments
- 后端实现：
  - `RedisStateService`：`TAKEOVER_CONTROL_SCRIPT` 增加 `expectedGeneration` 原子 Lua CAS（不匹配返回 `CONFLICT`，抛出 `409 CONTROL_HELD`）；新增 `VERIFY_CONTROL_SCRIPT` 单次原子校验 `token`/`userId`/`expiresAtMs` 并续期 `expiresAtMs` + `EXPIRE`；Session 与控制权均接入注入的 `Clock` 支持确定性过期。
  - `ExerciseController`/`ExerciseService`、`CopilotController`/`CopilotAgentLoop`、`AiController`/`InterviewerService`/`EvaluatorService`：补齐 6 个写接口的 `X-Control-Token` 校验，并移除 `end()` 中的 `releaseControl` 以便有效持有者在 `ENDED` 后仍可通过校验重试报告而旧标签页被 `409 STALE_CONTROL` 拦截。
- 前端实现：
  - `api.ts`、`stores/workspace.ts`、`WorkspaceView.vue`、`DashboardView.vue`：所有写接口传递 `X-Control-Token`，`takeoverControl` 传递 `expectedGeneration` 并处理 `409 CONTROL_HELD`；`WorkspaceView.vue` 通过 `runWrite` + `store.handleWriteError` 覆盖全部写路径 `try/catch`，收到 `409 STALE_CONTROL` 统一置 `controlStatus = 'STALE'` 并展示接管提示。
- 验证划分：
  - **真实 Docker 测试（`redis:7.4-alpine`）**：`TabControlCasAndStaleTest` 中 `realRedisSessionLoginSlidingRenewalExpiryAndLogout`、`realRedisConcurrentTakeoverCasAllowsOnlyOneWinner`（8 线程并发 CAS 仅 1 胜出、7 抛 `CONTROL_HELD`）、`realRedisVerifyControlAtomicallyRenewsTtlAndExpiresWithClock`。
  - **单元/替身测试**：`TabControlCasAndStaleTest`（内存 Redis 替身验证 `AuthService` 登录/登出/24h 过期；MockMvc + 真实 Controller/Service 验证 6 个新护栏接口 + `takeover` 冲突 + `end` 后 `retryReport`）；`frontend/src/lib/tabControlStale.test.ts`（Vitest + jsdom 挂载 `WorkspaceView` 与 `useWorkspaceStore` 覆盖全部写路径 `409 STALE_CONTROL` 及 `CONTROL_HELD`）。
