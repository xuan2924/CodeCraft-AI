# 07: Copilot 安全点让出与任务族入队序号公平调度

**What to build:** Copilot 调度器按 `rootTaskId` 任务族管理 worker 并发与排队公平性：同一任务族在同一时刻至多占用 1 个 Copilot worker，当父任务等待人工审批（`WAITING_APPROVAL`）、等待测试（`WAITING_TEST`）或等待子任务（`WAITING_CHILD`）时立即释放 worker（占用数为 0）；所有可运行任务族按单调递增的入队序号（`runnable_sequence`）排序领取，正在运行的长任务在完成当前完整工具批次或到达持久挂起安全点时，若队列中存在更早排队的其他可运行任务族，主动交还 worker 并分配新序号排至队尾（绝不强行抢占已发往供应商的在途 HTTP 模型调用）。

**Blocked by:** 06: Copilot 任务族持久预算账本与 chargeId 事务预留结算

**Status:** ready-for-agent

- [x] 任务进入 `WAITING_APPROVAL`、`WAITING_TEST`、`WAITING_COMMAND` 或 `WAITING_CHILD` 挂起态时，立即释放所持有的 Copilot worker 线程，挂起期间占用的 worker 数量为 0
- [x] 在默认 2 个 worker 的配置下，同一 `rootTaskId` 任务族（即使父任务一次发起最多 3 个 `EXPLORE` 只读子任务）同一时刻至多占用 1 个 worker，不会把池中所有 worker 独占锁死；更新 `evalExplore` 测试以匹配生产 2-worker 调度契约
- [x] 当 2 个长任务占满全部 2 个 worker 时，新插入的第 3 个短任务进入排队；任一长任务跑完当前轮次的完整工具批次到达安全点后，立即交还 worker 并排入队尾，使短任务在下一安全点优先获得 worker 执行，不被旧长任务的下一轮 turn 插队

## Comments

- PostgreSQL 17 验证：默认双 worker 协调器收敛三个同族 EXPLORE 子任务；派发中和半批次不让出，完整批次后短任务排在旧任务之前。
- V74 移除物理外键，预算与 charge 纳入 Copilot 占用计量；演练清理显式先删 charge，再删预算与任务。过期清理及 LogicalReferencesTest 通过。
- Windows quick 在 CI 的 180 秒硬上限下 62.92 秒通过；性能目标为 30 秒。
