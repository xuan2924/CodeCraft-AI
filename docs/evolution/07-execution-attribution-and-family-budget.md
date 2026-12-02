# 阶段 7：执行归属隔离、任务族预算与控制面解耦

> 文档状态：HISTORICAL（历史记录，不描述现行实现）｜ 基线：v2（2026-11）


## 解决的核心问题

通过全栈代码审计与提交切点复盘，定位并修复四类阻碍高可靠与可验证交付的深层问题：
1. **控制面线程与反序列化脆弱性**：主 `ObjectMapper`（4 KiB 单串 / 16 KiB 文档）误杀合法 Copilot 工具报文，前端靠中文拼接 + 正则猜回工具卡；`end` / `stop` HTTP 线程同步等待 Go RPC；CLI 流式代理按频率而非在途并发限流；Outbox 暂缓派发 5 次即打入 `DEAD`；Fork 会话继承同 ID 消息引发评测取证重复键异常。
2. **Go 执行故障隔离粒度过粗**：首派测试为取 `hostEpoch` 调用全量盘点 `ListExecutions`；任一工作区未确认执行或清理失败即将整节点 `blocked = true`，且 `r.running == true` 阻塞其他工作区的独立恢复。
3. **Copilot 缺乏跨子任务与摘要的家族硬预算**：相邻签名对比可被 A/B 交替读取绕过；三路 `EXPLORE` 子任务可抢占默认双 worker 调度；缺少不可重发未知调用的守恒账本。
4. **验证口径与文档偏差**：Explore 仅看末次父消息字节（`16,948 B → 4,005 B`）掩盖全任务族总开销上升；`ADR-0006` 误称低水位准入为 $O(1)$；`ModelCheckRetentionService` 30 天清理可能删掉当前配置的唯一证明。

## 关键架构选择与修复

1. **协议边界与控制面解耦**：
   - 新增专用有界 `copilotToolJson`（256 KiB）隔离工具载荷，内部直接传递强类型 `ToolOutcome`；前后端消息投射结构化 `toolCalls` / `toolResult` 删除正则猜测；`ReportEvidenceCollector` 按原始 `message.id()` 全局去重并在模型派发前校验证据 ID 唯一性。
   - `ExerciseService.end/recoveryEnd` 与 `TestTaskService.stop/recoveryStop` 提交意图后立即返回并异步唤醒，不阻塞 HTTP 线程；前端 `WorkspacePage.vue` 在 `UNKNOWN` 后遇 4xx 保留原幂等键。
   - `LlmProxyService` 增设**全局 8 / 单演练 2** 在途并发闸门与 1 秒间隔鉴权；`OutboxConsumer` 对 `OutboxDeferredException` 仅释放暂缓 5 秒（不累计毒消息次数），过期未派发任务直接在 PG 本地终止。
   - `FeedbackStore.reply` 通过 `IdentityTransactionService.authorizeAdministratorForOwner` 按 UUID 序锁双方用户，消除与 `resetPassword` 的死锁环；`ModelCheckRepository` 排除当前生效配置最新 `SUCCEEDED` 证明。
2. **Go 有归属执行恢复与工作区隔离（`slots_linux.go` / `registry_linux.go`）**：
   - 首派通过 `SandboxWorkspaceGateway.executionHostEpoch` 直读绑定节点 `NodeStatus.hostEpoch`，**健康首派 0 次全量盘点**。
   - `RecoverMonitored` 改为按 `r.active[id]` 判重允许并发恢复；容量按 `|active ∪ uncertain|` 核算，已知归属的未确认执行仅占 1 槽并隔离所属工作区（无容器 ID 的 `NotFound` 永不自动解锁直至迟到容器回收），仅未知归属、坏记录或写注册表故障（`registryFault`）才停收整节点。
3. **Copilot 任务族持久预算与公平调度（`V74` / `CopilotFamilyBudget`）**：
   - 根任务及其委派子任务、自动摘要与修复共享 `copilot_family_budget`（默认 12 次模型调用、32 工具步、15 分钟期限）；`reserveCharge` 与 `closeCharge` 在 PG 事务内原子维护 `可用 + 已预留 + 已结算 + 未知占用 == 初始额度`，`UNKNOWN_OCCUPIED` 永不退费不重发；4 轮签名窗口拦截 A/B 交替只读空转。
   - 同一 `root_task_id` 至多占 1 worker，挂起占 0 worker；完成整批工具到达安全点且存在他族排队时，`yieldAfterBatch` 释放 worker 并递增 `runnable_sequence` 排回队尾。

## 关键代码入口

- 控制面与隔离：`ApplicationConfiguration.java`、`OutboxStore.java`、`WorkspaceOutboxHandler.java`、`LlmProxyService.java`、`FeedbackStore.java`、`ModelCheckRepository.java`
- Go 有归属恢复：`TestTaskCoordinator.java`、`SandboxWorkspaceGateway.java`、`slots_linux.go`、`registry_linux.go`、`recovery_linux.go`、`orphans_linux.go`
- 任务族预算与调度：`V74__copilot_family_budget_and_fair_queue.sql`、`CopilotFamilyBudget.java`、`CopilotExecutionStore.java`、`CopilotCompactionExecution.java`、`CopilotRunner.java`
- 评测与证据：`CopilotReplayEvalTest.java`、`CopilotPersistenceIT.java`、`CopilotContextPlannerTest.java`、`verification-evidence-ledger.md`
