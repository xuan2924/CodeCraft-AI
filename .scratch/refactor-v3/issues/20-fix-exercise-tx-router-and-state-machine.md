# 20: 修复 ExerciseService 事务外调 gRPC、状态机跳级与多节点路由回退

**What to fix:** 移除 `ExerciseService.create()` 在 `@Transactional` 事务内同步调用 gRPC `createWorkspace`（以及 `start`/`advanceChallenge`/`end` 事务内调 Redis）的红线违规并补齐失败补偿清理；拒绝 `READY → ENDED` 跳级与 `ENDED` 后修改设置；修复 `SandboxRouter` 未知 `nodeId` 静默回退与多节点默认键覆盖/Channel 泄漏及 `HeaderInterceptor` 密钥 `toString()` 暴露。

**Blocked by:** 04

**Status:** done

**Source:** Standards & Spec review of ticket 04

## Acceptance Criteria
- [x] `ExerciseService.create()` 将 gRPC `createWorkspace` 移出 `@Transactional` 短事务边界，若 DB 写入失败补偿清理远端工作区；状态迁移不再在事务内调用外部 Redis（走 `afterCommit` 或独立短事务）
- [x] `ExerciseService.end()` 拒绝 `READY → ENDED` 非法状态迁移；`updateSettings()` 在 `ENDED` 后拒写并校验控制令牌
- [x] `SandboxRouter.resolveChannel` 遇到未知 `nodeId` 明确抛出含 `nodeId` 的异常（不再回退 `getFirst()`）；修复无 `nodeId@` 前缀多节点互相覆盖 `"default"` 导致 Channel 泄漏；`HeaderInterceptor` 覆写 `toString()` 脱敏 `rpcKey`
- [x] 修复 `ProblemCatalog.reload()` 并发读写 `LinkedHashMap` 的线程安全问题
- [x] 补齐确定性单测：非法状态迁移与 `ENDED` 后写被拒、1 节点与 2 节点亲和路由正确分发、节点不可达报明确错误（含 `nodeId`）
- [x] `mvn test` 通过

## References
- `backend/server/src/main/java/ai/codecraft/exercise/{ExerciseService,ExerciseStore,ExerciseController,ProblemCatalog}.java`
- `backend/server/src/main/java/ai/codecraft/sandbox/{SandboxRouter,SandboxGateway}.java`
- `backend/server/src/test/java/ai/codecraft/ExerciseTxRouterAndStateMachineTest.java`
- `backend/AGENTS.md`（事务边界核心红线、密钥脱敏）

## Comments
- 拆分纯 DB 短事务至 `ExerciseStore`（`@Repository` + `@Transactional`），移除 `ExerciseService` 上的 `@Transactional`，确保 `createWorkspace` 与 `redis.verifyControl/releaseControl/enqueueReport` 不再持有数据库连接；`create()` 在 DB 落库失败/并发超限时补偿调用 `sandbox.deleteWorkspace()`。
- `ExerciseService.end()` 与 `ExerciseStore.markEndedAndQueueReport()` 拒绝 `READY -> ENDED`；`ExerciseController`/`ExerciseService`/`ExerciseStore` 对 `updateSettings()` 增加 `ENDED` 拒写及 `X-Control-Token` 校验（同步更新 `frontend/src/lib/api.ts` 与 `WorkspaceView.vue` 透传 `controlToken`）。
- `SandboxRouter` 移除 `resolveChannel()` 的 `getFirst()` 回退、为多节点无 `nodeId@` 前缀分配唯一 `default-N`、拒绝重复显式 `nodeId` 并在构造失败时关闭已建 Channel、`HeaderInterceptor.toString()` 脱敏 `rpcKey`；`SandboxGateway` 在 gRPC 异常中透传 `nodeId`。
- `ProblemCatalog.reload()` 改为不可变快照原子替换（`volatile Map` + `Collections.unmodifiableMap(LinkedHashMap)`）。
- 验证：
  - 替身/确定性单测：`Push-Location backend\server; mvn test; Pop-Location`（0 Checkstyle 违规；77/77 通过，含 `ExerciseTxRouterAndStateMachineTest` 4/4、`ExerciseMaxUnfinishedTest` 1/1、`ExerciseLaunchTestInvariantsTest` 1/1、`TerminalControlKickTest` 2/2）；`Push-Location frontend; npm run typecheck; npm run lint; npm run test:unit; Pop-Location`（通过，4 个测试文件 13/13）。
  - 真实 Docker 测试：`mvn test` 内 `SchemaCascadeIntegrationTest` 6/6 在真实 PostgreSQL 17 容器（Flyway V1）下通过（含 `max-unfinished=1` 并发创建互斥验证）。
- 合入集成流收尾：与票 13 的控制权语义收敛——`end()` 保留控制租约（使 ENDED 后 `retryReport` 仍可校验持有者），仅 `delete()` 释放；`TabControlCasAndStaleTest` 改用 `ExerciseStore` 替身验证令牌门禁，`ExerciseTxRouterAndStateMachineTest` 同步为 `never().releaseControl`。
- 最终验证（2026-12-02，合并 feat 5daf209 后）：`cd backend/server && ./mvnw test` → 87/87 PASS；`node scripts/verify.mjs --docs` → 0 error / 26 docs。
