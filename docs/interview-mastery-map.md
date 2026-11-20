# 3天速通 + 面试深挖图谱（Backend & Agent Engineering）

本文面向 **后端研发 / Agent 工程** 面试准备：用「先立边界、再拆状态机、最后看实证」的方式，把 CodeCraft-AI 梳理为可直接在 5 分钟项目介绍与 40 分钟深挖中讲透的技术资产。

---

## 一、五分钟项目总览（面试开场白骨架）

- **业务定位**：面向 AI 结对编程面试的工程演练与评估平台，核心分为两条主链路：
  1. **Agent Loop 控制面**（Java / Spring Boot / PostgreSQL / LangChain4j）：围绕持久化状态机驱动模型调用、只读并发窗口、只读探索子任务、`micro-compaction` + 摘要压缩、人类 Diff 审批、`Steer` 抢占与崩溃恢复。
  2. **工作区与执行数据面**（Go Sandbox / gRPC / Docker Engine / Linux Cgroups & Seccomp）：以 `workspaceInstanceId + revision + gateEpoch` 为权威锁点，隔离用户代码编辑、只读测试副本抓取、`mvn test` 无网容器执行、以及受限出网代理。
- **架构主轴文档**：[architecture.md](design/architecture.md)、[copilot-loop-and-tools.md](design/copilot-loop-and-tools.md)、[workspace-and-sandbox.md](design/workspace-and-sandbox.md)、[task-recovery-and-realtime.md](design/task-recovery-and-realtime.md)。

---

## 二、3天代码速通路线

| 天数 | 聚焦模块 | 必读源码入口 | 掌握目标（自检问题） |
| --- | --- | --- | --- |
| **Day 1** | **域边界与持久状态机** | [ExerciseService.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ExerciseService.java)、[OutboxRelay.java](../backend/server/src/main/java/ai/codecraft/infrastructure/tasks/OutboxRelay.java)、[OutboxStore.java](../backend/server/src/main/java/ai/codecraft/infrastructure/tasks/service/OutboxStore.java)、[WorkspaceWriteCoordinator.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceWriteCoordinator.java) | 为什么网络 RPC 不能放进 DB 事务？`end/stop` 为何只落意图异步唤醒？Outbox 怎样把“未派发暂缓（`Deferred`）”与“5 次进 `DEAD`”分账？ |
| **Day 2** | **Agent Loop、任务族预算与观测** | [CopilotRunner.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotRunner.java)、[CopilotContextPlanner.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotContextPlanner.java)、[CopilotExecutionStore.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotExecutionStore.java)、[CopilotFamilyBudget.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/repository/CopilotFamilyBudget.java)、[V74__copilot_family_budget_and_fair_queue.sql](../backend/server/src/main/resources/db/migration/V74__copilot_family_budget_and_fair_queue.sql) | 并发读（≤4）和 `EXPLORE` 安全点在哪里？`chargeId` 怎么做到 `可用+预留+结算+未知 == 初始` 且绝不重发未知调用？`runnable_sequence` 如何让短任务不被长任务插队？ |
| **Day 3** | **Go 沙箱隔离与有归属恢复** | [runner_linux.go](../backend/sandbox/internal/execution/runner_linux.go)、[slots_linux.go](../backend/sandbox/internal/execution/slots_linux.go)、[registry_linux.go](../backend/sandbox/internal/execution/registry_linux.go)、[mutation_linux.go](../backend/sandbox/internal/workspace/mutation_linux.go)、[egress.go](../backend/sandbox/internal/security/egress.go) | 首派如何从 `NodeStatus.hostEpoch` 免盘点起跑？为什么 `|active ∪ uncertain|` 能将 `container_create_unconfirmed` 隔离到单工作区而不堵全节点？Docker 容器隔离与防 DNS Rebinding 怎么做到？ |

---

## 三、六个高频深挖点（问题 → 实现锚点 → 追问话术）

### 1. 工具并发窗口与 Steer 抢占安全点（Agent Loop）
- **核心矛盾**：模型单轮常输出多个只读工具（`read`/`grep`/`list`）或探索委派（`EXPLORE`），串行慢；但用户随时可能发 `Steer` 指令或 `Stop` 请求，不能等整批乱序副作用失控。
- **实现机制**：
  - [CopilotRunner.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotRunner.java#L103-L142)：在 `TOOLS` 状态循环里先尝试聚合连续最多 **3 个 `MAIN` 通道的 `EXPLORE` 委派**（[`executeExplorations`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotToolExecutor.java#L67-L73)）；否则聚合连续最多 **4 个可重读的只读工具**（`rereadable()`）进入 [`executeReads`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotRunner.java#L171-L204) 虚拟线程池并发执行。
  - **配额与安全点**：整个窗口在启动前由 `capacity.admit(...)` 一次性登记准入并持久化工具槽位；`executeReads` 每 `100ms` 轮询租约/停止标记；**只有当当前窗口全部 `completeTool` 落库后**，外层循环才检查 [`steerAtBoundary`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotExecutionStore.java#L97-L112)，避免在单个只读批次半途撕裂消息序列。
  - 若存在未决外部副作用（`proposals.applying`、`tests.waiting`、`commands.waiting`、`delegations.pending`），`supersedeOldBatch` 明确拒绝抢占（#L102-#L112），直到外部状态收敛。
- **面试追问应答**："为什么只读窗口上限设 4、`EXPLORE` 上限设 3，还要加任务族预算和安全点让出？" → 存储预扣与 `steer` 对齐需要明确窗口边界；`4` 路并行读在脚本回放中把模型轮次从 `5` 轮压到 `2` 轮（累计请求 `98,285 B → 39,054 B`）。而对于 `EXPLORE`，虽然父任务末次请求字节从 `16,948 B` 降至 `4,005 B`，按任务族全量统计总请求反而增加 `+9,439 B`（`68,538 B → 77,977 B`，模型调用 4 → 8 次），所以不能把单次父上下文变短说成“总成本下降”，必须用 `V74` 任务族账本与单族 1-worker 安全点调度守住总预算与公平性（详见 [verification-evidence-ledger.md](verification-evidence-ledger.md)）。

### 2. 上下文微压缩（Micro-Compaction）与消息配对不变量（Context Engineering）
- **核心矛盾**：长对话中 `read_file`/`grep` 的返回体积膨胀最快，直接全量丢给模型会撑爆上下文或触发全量摘要；但如果直接删截工具结果，容易破坏模型要求的 `AiMessage(tool_calls)` ↔ `ToolExecutionResultMessage` 严格配对。
- **实现机制**：
  - [CopilotContextPlanner.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotContextPlanner.java#L118-L143)：`completeUnits` 按工具调用批将消息切分为不可拆分的原子单元，确保重放或摘要裁剪永不把一组 `tool_calls` 与其 `tool_results` 劈开。
  - [CopilotContextPlanner.java#L75-L116](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotContextPlanner.java#L75-L116)：对超出 `recentUnits` 保留窗口、且属于 `rereadable` 工具的历史结果，触发 `project(..., 512)` 微压缩——把大块源码/搜索输出裁剪为带 `code: "CONTEXT_EVIDENCE_TRUNCATED"`、`sourceMessageId` 与 `readTool: "read_evidence"` 指针的短凭证，同时累加 `microSavedBytes` 落盘；在 `CopilotContextPlannerTest#pairedMicro` 配对消融中，同一长轨迹 5 次投影累计输入从 `70,305 B` 降至 `59,685 B`，而短轨迹 2 次投影维持 `21,243 B` 不变，证明只裁剪旧可重读单元且不误伤短任务。
  - **不可信输入隔离**（#L203-L213）：题目项目指令与 Skill 指南均以 `UserMessage` 身份前置注入，显式阻止被当作系统提示词提权。

### 3. Revision 冲突门禁与跨进程故障对账（Distributed Systems & Recovery）
- **核心矛盾**：AI 写提案、人工点保存、Go 沙箱执行异步并发；同时 Java 服务进程可能在发出 RPC 前、等待响应期间或写回 DB 前任意时刻崩溃。
- **实现机制**：
  - **规划版本与按文件读证据防陈旧**（[CopilotToolExecutor.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotToolExecutor.java#L45-L56)、[CopilotProposalPreparation.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotProposalPreparation.java)）：极简工具 schema 不强迫模型手写版本号，由执行器在调用前比对可选旧参并注入当前 `planningRevision`，同时校验被覆盖或局部修改的目标文件是否已在当前修订下被模型真实读取过；若期间文件被外部修改或未读目标文件即盲写，立即返回 `REVISION_CONFLICT` 引导模型先读目标文件再改。该恢复链路的精确 SQL 证据定义见 [V68__telemetry_retry_evidence.sql](../backend/server/src/main/resources/db/migration/V68__telemetry_retry_evidence.sql#L22-L34)（仅当冲突后成功重读且同参数工具无二次冲突完成重试才计入 `recovered_revision_conflicts`）。
  - **跨服务未知副作用收敛与隔离**（[WorkspaceWriteCoordinator.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceWriteCoordinator.java)、[CopilotExecutionStore.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotExecutionStore.java)、[slots_linux.go](../backend/sandbox/internal/execution/slots_linux.go)、[OutboxConsumer.java](../backend/server/src/main/java/ai/codecraft/infrastructure/tasks/OutboxConsumer.java)）：DB 事务内绝不持有 gRPC 网络调用；RPC 异常先标 `unknown` / `PENDING_RECONCILIATION`，随后 `drive(...)` 先调沙箱 `closeGate` 推进 `GateEpoch` 阻断旧时代延迟写入，再反查 `QueryMutation` 收敛是"已提交"还是"未提交"。对于 `TestTaskCoordinator`，首派直接从绑定节点 `NodeStatus` 取 `hostEpoch` 免去物理盘点；Go `Runner` 将可归属的未知副作用（如 `container_create_unconfirmed`）记入 `uncertain` 占 1 槽并仅隔离对应工作区（无 ID 的 `NotFound` 不自动解锁），而 Outbox 对尚未派发的依赖等待走 `OutboxDeferredException` 暂缓 5 秒，避免消耗 5 次 `DEAD` 毒消息计数。
  - **端到端与切点证明**：[CopilotCrashRecoveryIT.java](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotCrashRecoveryIT.java) 与 [WorkspaceCrashRecoveryIT.java](../backend/server/src/test/java/ai/codecraft/modules/workspace/WorkspaceCrashRecoveryIT.java) 真实强杀子 JVM 并检验崩溃点不重复写磁盘；另有 10 个确定性提交切点映射及真实 PG17 `copilot_family_budget` 守恒证明（详见 [verification-evidence-ledger.md](verification-evidence-ledger.md)）。

### 4. Go 沙箱内核隔离、幂等写与防 SSRF 出网代理（Infrastructure & Security）
- **执行隔离**（[runner_linux.go](../backend/sandbox/internal/execution/runner_linux.go#L404-L442)）：评测容器强制 `NetworkMode: "none"`、`ReadonlyRootfs: true`、`CapDrop: ["ALL"]`、`no-new-privileges:true`、内置 Seccomp 配置、`noexec` 的 `/work` 与 `/tmp` tmpfs、非 root UID `10001:10001`，并以只读 volume subpath 挂载目标测试快照。
- **沙箱存储一致性**（[mutation_linux.go](../backend/sandbox/internal/workspace/mutation_linux.go#L25-L59)、[testcopy_linux.go](../backend/sandbox/internal/workspace/testcopy_linux.go#L40-L90)）：`ApplyBatch` 按 `RequestId + Fingerprint` 保证幂等与篡改拒绝，并在终端占有工作区时拒绝并发写（`TerminalBusy`）；`PrepareTestCopy` 校验 `GateEpoch` 与 `ExpectedRevision` 一致后才发布不可变运行副本。
- **防 DNS Rebinding 代理**（[egress.go](../backend/sandbox/internal/security/egress.go#L15-L70)）：针对需要联网下载依赖的命令通道，仅允许精确 `domain:80/443` 白名单（禁止通配符），单次解析 IP 后校验禁止所有私网/环回/保留网段及非公网 IPv6 地址，再直连已校数字 IP，避免二次解析劫持。

### 5. 多语言契约解耦与多文件工程题设计（Platform Engineering）
- **语言契约与 Fail-Closed**：[ProblemLanguage.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ProblemLanguage.java) 将题目语言拆为 `JAVA_MAVEN`（可沙箱执行）与 `PYTHON_PYTEST`（静态契约发布验证）；[ProblemRepository.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/ProblemRepository.java#L22-L32) 与 [ProblemTransactionService](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/AdminProblemStore.java#L41-L46) 拦截不可执行版本进入启动流程（`EXECUTION_UNSUPPORTED`），前端 `/practice` 同步禁用启动并标明“仅静态契约”。
- **幂等发布闭环**：[AdminProblemController.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/controller/AdminProblemController.java#L30-L48) 与 [AdminProblemStore.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/AdminProblemStore.java#L33-L62) 通过 `problem_publish_receipt(actor_id, request_key, fingerprint, version_id)`（见 [V66](../backend/server/src/main/resources/db/migration/V66__problem_publish_receipts.sql)、[V67](../backend/server/src/main/resources/db/migration/V67__static_publications_and_receipt_results.sql)）区分同 key 同包重放与同 key 异包冲突（`IDEMPOTENCY_CONFLICT`），由 [PublicationConcurrencyTest.java](../backend/server/src/test/java/ai/codecraft/modules/workspace/service/PublicationConcurrencyTest.java) 验证并发竞态原子性。
- **新增多文件工程题**：`problems/sliding-window-rate-limiter/1.0.0`（多文件：`QuotaKey.java` / `Rule.java` / `SlidingWindow.java`，含 `challenge/` 进阶动态规则热更新与优先级预留、以及初始根目录与包级分层 `AGENTS.md` 引导）。

### 6. Agent 可观测账本与确定性回放基准（Evaluation & Telemetry）
- **零双写开销遥测（读时关联聚合）**：[V65__copilot_telemetry.sql](../backend/server/src/main/resources/db/migration/V65__copilot_telemetry.sql) 与 [V68__telemetry_retry_evidence.sql](../backend/server/src/main/resources/db/migration/V68__telemetry_retry_evidence.sql) 仅在原有 checkpoint 表扩展固定列，并用普通 SQL 视图 `CREATE OR REPLACE VIEW copilot_task_telemetry` 配合 `CROSS JOIN LATERAL` 对 `turn`、`tool`、`delegation` 按索引分别聚合——确保“一轮调用 4 个工具仍只计 1 次模型请求”且 Chat Token 不混入 Summary 轮次。之所以用普通视图而非物化视图，是因为单场演练的轮次与工具行数在百行量级，索引下按需读时聚合仅亚毫秒级，既避免事务内双写记账开销，又没有物化视图 `REFRESH` 的数据陈旧与锁表问题。
- **多租户权限前置**：[CopilotTelemetryService.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotTelemetryService.java#L20-L28) 先 `REPEATABLE_READ` 下执行 `exercises.find(session, exercise)` 校验会话归属再查账本，防越权读取（见 [CopilotTelemetryServiceTest.java](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotTelemetryServiceTest.java)）。
- **确定性对照评测**：[CopilotReplayEvalTest.java](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotReplayEvalTest.java) 穿过默认双 worker `CopilotCoordinator`、任务族预算账本与 PostgreSQL 评测脚本化 `ModelCallDriver`，给出并行读 vs 串行读、Explore 末次父消息变化与全任务族累计开销对比、micro-compaction 长/短轨迹配对消融及 Steer/Ask 重试计数（详见 [verification-evidence-ledger.md](verification-evidence-ledger.md)）。

---

## 四、七大后端高频考点面经对照表（现状 / 面试直答话术）

| 考点 | 代码锚点与真实机制 | 面试时可以直接这样回答 |
| --- | --- | --- |
| **高可用与卷亲和** | [SandboxNodeRepository.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/SandboxNodeRepository.java)（15s 租约 + `storageId` 绑定）、[SandboxRoutingStore.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/SandboxRoutingStore.java)、[node_linux.go](../backend/sandbox/internal/workspace/node_linux.go) | “演练的工作区文件树和执行历史落盘在有状态的本地卷上。新开演练时 Java 按健康租约和剩余槽位挑选节点并持久绑定 `storageId`；一旦绑定，如果该节点失联，系统宁可对这场演练返回不可用，也绝不自动切去另一台空白节点冒充成功，防止静默丢代码或破坏单调修订号。” |
| **故障恢复与防重复扣费** | [OutboxStore.java](../backend/server/src/main/java/ai/codecraft/infrastructure/tasks/service/OutboxStore.java)（`defer` 暂缓 vs 5 次 `DEAD`）、[CopilotFamilyBudget.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/repository/CopilotFamilyBudget.java)（`chargeId` 守恒）、[slots_linux.go](../backend/sandbox/internal/execution/slots_linux.go)（`active ∪ uncertain`） | “恢复先按**是否已产生外部派发**分账：Go 离线或槽满时未派发任务走 `OutboxDeferredException` 暂缓 5 秒，不消耗 5 次 `DEAD` 机会，过 `notAfter` 直接在 PG 本地终止；一旦模型调用记入 `DISPATCHED` 或 Go 发起 `ContainerCreate` 后结果未知，绝不自动重发——模型占额永久转为 `UNKNOWN_OCCUPIED` 保证 `可用+预留+结算+未知 == 初始`，Go 对已知归属的未确认执行记入 `uncertain` 占 1 槽锁单工作区，无 ID 的 `NotFound` 等迟到容器回收后才释放，只有未知归属或坏注册表才锁整节点。” |
| **数据一致性** | [V63__outbox_events.sql](../backend/server/src/main/resources/db/migration/V63__outbox_events.sql)（同事务触发器）、[StorageCapacityStore.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/StorageCapacityStore.java) | “Java 的 Postgres 与 Go 的文件系统不做跨进程两阶段提交，而是靠‘同库事务写 Outbox + 操作前预留配额 + 单调序号后置对账’：写磁盘前先在数据库扣住最大预留量，Go 靠 `gateEpoch` 和 `revision` 拦截迟到或乱序写，完成后再用带 `meterEpoch` 和单调序号的快照释放已收敛预留，旧快照绝不会覆盖新账本。” |
| **全链路幂等性** | [useCommand.ts](../frontend/src/api/useCommand.ts)、[OutboxConsumer.java](../backend/server/src/main/java/ai/codecraft/infrastructure/tasks/OutboxConsumer.java)、[mutation_linux.go](../backend/sandbox/internal/workspace/mutation_linux.go) | “幂等分两层：消息层即使 Broker 重复投递，消费者也会在 Postgres 里抢 `outbox_consumption` 的 5 分钟租约与 token，已完成或租约内的重复投递直接跳过；业务层上，前端在超时未知（含 `WorkspacePage` 的 `wasUnresolved` 保护）时固定用原 `Idempotency-Key` 核对，Go 沙箱按 `RequestId + Fingerprint` 直接返回已提交的历史回执，换参重放则直接报冲突。” |
| **水平扩展与隔离** | [SandboxRoutingStore.java](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/SandboxRoutingStore.java)、[slots_linux.go](../backend/sandbox/internal/execution/slots_linux.go)、[terminal_linux.go](../backend/sandbox/internal/execution/terminal_linux.go) | “水平扩展按演练粒度分片：多节点下 Java 通过 `NodeStatus.hostEpoch` 直接首派免盘点，不再每次为拿代次触发 Go 全盘扫描；同一台 Go 节点内部不仅隔离终端与回收，连 `container_create_unconfirmed` 等可控异常也按 `uncertain` 隔离到单工作区，4 槽里其余 3 槽仍可正常服务其他候选人。” |
| **限流与差异化降级** | [RedisSlidingWindowRateLimiter.java](../backend/server/src/main/java/ai/codecraft/infrastructure/ratelimit/RedisSlidingWindowRateLimiter.java)、[LlmProxyService.java](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/LlmProxyService.java)（`8/2` 在途并发闸门）、[TransientTaskStreamHub.java](../backend/server/src/main/java/ai/codecraft/infrastructure/stream/TransientTaskStreamHub.java) | “不同链路选了相反的降级策略，同时把**频率限流和在途并发**分开治理：Redis 限流器异常时故意失败关闭防计数归零被打穿；容器 CLI 代理除频率限制外，入口再用全局 8 / 单演练 2 在途并发闸门硬顶慢流，防止 16 条长 SSE 占死 Tomcat 请求线程；相反，Copilot 瞬态流式预览允许丢帧降级，因为权威状态有 PG 检查点保底。” |
| **关键工程取舍** | [ModelCredentialCipher.java](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/security/ModelCredentialCipher.java)、[CopilotContextPlanner.java](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotContextPlanner.java)、[mutation_linux.go](../backend/sandbox/internal/workspace/mutation_linux.go) | ① **密钥环直接加密 vs 信封 DEK**：API Key 仅 `<4KB`，`AES-GCM` 微秒级加解密配合 AAD 与后台 CAS 逐行重加密即可，省去双层密钥表；② **SSE 快照 vs 游标**：Copilot 状态用最新快照收敛，测试输出是追加日志才用 `?after=` 游标续传；③ **本地字节预算 vs 供应商 Token**：跨多厂商模型在本地用 UTF-8 字节做确定性硬上限与微压缩触发线，计费严格按供应商 `tokenUsage` 回执结算。 |

---

## 五、诚实边界（被问“还有哪些没做 / 已知限制”直接答）

1. **`PYTHON_PYTEST` 当前仅为静态契约验证**：库表支持存储无执行镜像的静态发布包，管理员页与选题页均显式提示并阻断启动，目前未接通真实 Python pytest 容器运行时。
2. **`CopilotReplayEvalTest` 为确定性脚本基线，非真实公网 LLM 评测**：报告标题显式标注 `DETERMINISTIC_SCRIPTED_BASELINE`，验证的是平台 Loop 编排、DB 事务与上下文规划器的性能与不变量，不包含外部大模型服务商网络延迟或自然语言推理准确率。
3. **跨进程崩溃恢复测试对子 JVM 冷启动与节点探活租约的依赖**：在 Windows Docker bind-mount 场景下，[CopilotCrashRecoveryIT](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotCrashRecoveryIT.java) 与 [WorkspaceCrashRecoveryIT](../backend/server/src/test/java/ai/codecraft/modules/workspace/WorkspaceCrashRecoveryIT.java) 若直接从挂载盘扫描类路径，仅启动阶段即耗约 50s 且 HTTP `/api/internal/status == 200` 并不代表后台调度器已完成 `sandbox_node` 租约探测；现已由 [RecoveryChildRuntime.java](../backend/server/src/test/java/ai/codecraft/testfixture/RecoveryChildRuntime.java) 在容器本地文件系统暂存 classpath 并真实校验 `sandbox_node` 租约后运行通过（不篡改租约表、不放宽超时）。需要注意的是：**全量无界实测（显式传入 `node scripts/verify.mjs --all` 或 `--heavy`；不传参数默认为 `--quick`）与公网付费模型 `copilot-browser` E2E 仍按明确环境门控跳过或按需手动触发**，详见 [verification-evidence-ledger.md](verification-evidence-ledger.md)。
