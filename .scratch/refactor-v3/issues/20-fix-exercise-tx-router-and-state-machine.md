# 20: 修复 ExerciseService 事务外调 gRPC、状态机跳级与多节点路由回退

**What to fix:** 移除 `ExerciseService.create()` 在 `@Transactional` 事务内同步调用 gRPC `createWorkspace`（以及 `start`/`advanceChallenge`/`end` 事务内调 Redis）的红线违规并补齐失败补偿清理；拒绝 `READY → ENDED` 跳级与 `ENDED` 后修改设置；修复 `SandboxRouter` 未知 `nodeId` 静默回退与多节点默认键覆盖/Channel 泄漏及 `HeaderInterceptor` 密钥 `toString()` 暴露。

**Blocked by:** 04

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 04

## Acceptance Criteria
- [ ] `ExerciseService.create()` 将 gRPC `createWorkspace` 移出 `@Transactional` 短事务边界，若 DB 写入失败补偿清理远端工作区；状态迁移不再在事务内调用外部 Redis（走 `afterCommit` 或独立短事务）
- [ ] `ExerciseService.end()` 拒绝 `READY → ENDED` 非法状态迁移；`updateSettings()` 在 `ENDED` 后拒写并校验控制令牌
- [ ] `SandboxRouter.resolveChannel` 遇到未知 `nodeId` 明确抛出含 `nodeId` 的异常（不再回退 `getFirst()`）；修复无 `nodeId@` 前缀多节点互相覆盖 `"default"` 导致 Channel 泄漏；`HeaderInterceptor` 覆写 `toString()` 脱敏 `rpcKey`
- [ ] 修复 `ProblemCatalog.reload()` 并发读写 `LinkedHashMap` 的线程安全问题
- [ ] 补齐确定性单测：非法状态迁移与 `ENDED` 后写被拒、1 节点与 2 节点亲和路由正确分发、节点不可达报明确错误（含 `nodeId`）
- [ ] `mvn test` 通过

## References
- `backend/server/src/main/java/ai/codecraft/exercise/{ExerciseService,ProblemCatalog}.java`
- `backend/server/src/main/java/ai/codecraft/sandbox/{SandboxRouter,SandboxGateway}.java`
- `backend/AGENTS.md`（事务边界核心红线、密钥脱敏）

## Comments
