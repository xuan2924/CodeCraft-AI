# 面试源码走读：一次演练，六条链路

基线：`5fcdc4a`。这是第一、二轮读码的复习笔记。先沿每节的箭头打开源码，再合上文件回答末尾的追问。第三轮的故障时序、Git 前后对比和三层追问见[故障面试手册](interview-failure-drills.md)。

**开场白：**“候选人可以让 AI 修改代码并在隔离环境中测试。难点是浏览器、数据库、工作区和模型供应商看到的不是同一个提交点。浏览器断线后，可以重新取任务快照；Java 没收到写入回执时，不能直接再写；供应商响应丢失时，不能假设没花钱。”三种恢复策略分别见下文 2、3、4 节。

## 谁负责哪部分

| 部分 | 依赖/配置证据 | 运行边界 |
|---|---|---|
| 浏览器 | [package.json](../frontend/package.json)：Vue 3.5.45、Vue Query 5.106.1、Monaco 0.57.0、xterm 6.0.0；Node 24.9.0 / npm 11.6.0 | [Vite 的 `localServer.proxy`](../frontend/vite.config.ts) 将 `/api` 和 WebSocket 升级转给 Java。编辑缓冲不是工作区提交，任务日志也不是终端输入。 |
| Java 控制面 | [pom.xml](../backend/server/pom.xml)：Java 21、Spring Boot 3.5.16、MyBatis 3.0.5、Flyway、LangChain4j 1.23.0 | 同一服务内按领域分包，不是一域一微服务。[`ModelSdkClientFactory.create`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/ModelSdkClientFactory.java#L31-L54) 选择模型协议，不替应用管理工具循环。 |
| Go 执行面 | [go.mod](../backend/sandbox/go.mod)：Go 1.26.0、toolchain 1.26.5、Docker SDK 28.5.2；[WorkspaceStorage](../backend/proto/workspace.proto#L8-L57) | Java gRPC 1.85.1 / Go gRPC 1.85.0；Go 管私有卷与执行登记。`WatchTask` 是订阅，`AttachTerminal` 是双向流，`ApplyBatch` 与 `QueryMutation` 是不同 RPC。 |
| 部署与验证 | [compose.yaml](../compose.yaml)、[application.yml](../backend/server/src/main/resources/application.yml)、[CI 工作流](../.github/workflows/tracer.yml) | PostgreSQL 镜像按 digest 固定；Redis 7.4.2、RabbitMQ 4.1.4 和 MinIO 是可选部署。默认 PG 限流、本地异步、本地实时通知。PR 快检、定时 smoke、手动 heavy 不等同，更不是生产 CD。 |

## 1. 题包发布 → 分配节点 → 演练就绪

1. **验证的到底是哪份代码？** [`publish-problem.mjs`](../scripts/publish-problem.mjs#L14-L45) 先重新验证，再复制私有快照。[`publicationFromSnapshot`](../scripts/publication-contract.mjs#L7-L45) 对发布输入重新算摘要；可执行题还核对本机 daemon、镜像 ID、平台、资源限制及 initial/reference 的验收摘要。Challenge 单独验证。静态 Python 分支是 `static-contract-only`，不能说跑过 pytest。
2. **进数据库的是另一种回执。** 管理入口 [`ProblemService.publish`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ProblemService.java#L26-L48) 对原始 artifact 字节求 SHA-256；[`AdminProblemStore.publish`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/AdminProblemStore.java#L46-L57) 按管理员与 key 认领并绑定版本。同样 JSON 换空白也会改变管理请求指纹。文件启动入口先校验、直接发布，不经过这条管理员回执链。
3. **发布不等于节点能运行。** [`ExerciseTransactionService.create`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ExerciseTransactionService.java#L57-L88) 在事务内检查旧回执、未结束数量和题目资格，写 `PREPARING`、操作及预算。[`SandboxNodeRepository.candidates`](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/SandboxNodeRepository.java#L25-L32) 过滤已加载该 digest 的节点；[`SandboxRoutingStore.bind/select`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/SandboxRoutingStore.java#L19-L35) 按固定顺序锁候选，重查后按健康状态和剩余空位选择。
4. [`WorkspacePreparationWorker.reconcile`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspacePreparationWorker.java#L40-L96) 在事务外发 RPC；[`PreparationReceiptValidator.matches`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/PreparationReceiptValidator.java#L8-L18) 比对实例、操作、题包、镜像、平台、初始 revision；返回后再校验授权，才推进准备结果。HTTP 创建返回操作，不承诺同步就绪。

**追问：为什么要 exercise、instance、operation 三个 ID？** 它们分别标识业务演练、物理工作区和一次意图。重新准备能换实例而保留演练；迟到的旧回执不得让新实例变成 READY。也因此，为新演练选择健康节点，不等于为已有活工作区做透明迁移。

## 2. 保存文件 → Go 提交 → 丢响应后的对账

**白板只画四步：旧 Apply 在路上 → 查询暂无回执 → 关闭旧 epoch → 再查。** 第一次查询只是一次观察，它可能先于原始 Apply 到达。

- [`WorkspaceWriteCoordinator.mutate/drive/confirm`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceWriteCoordinator.java#L44-L138)：先 claim 再发 Apply；明确业务拒绝与未知结果分开处理。对于已派发而缺回执的操作，不重置 dispatch 位；推进关门，验证 epoch，再处理未决写入。
- [`applyBatchLocked`](../backend/sandbox/internal/workspace/mutation_linux.go#L34-L165)：同 request ID 先比指纹，另行检查 gate、授权有效期和 expected revision。相同内容 UPDATE 可成功且 revision 不增加。[`publish`](../backend/sandbox/internal/workspace/service_linux.go#L620-L673) 发布包含新树身份和回执的提交，staging 同步、rename、父目录同步。
- **三个机制不能互换。** 幂等键防同一意图重复处理；revision 防两个不同意图基于旧内容互相覆盖；epoch 防旧权限在门关闭后仍生效。这一保证用“部分操作必须等对账”的可用性作交换。
- **前端的对应问题是迟到的成功。** [`editorBuffer.committed/observe`](../frontend/src/workspace/editorBuffer.ts#L17-L41) 只把当时提交的文本设为新基线，不覆盖等待期间继续输入的字符；整个工作区 revision 变了，但文件 hash 没变，可以推进基线而不丢编辑。[`drafts.putDraft/sealDraftsForLogout`](../frontend/src/workspace/drafts.ts#L71-L139) 则在 IndexedDB 事务中校验 writer epoch、账号封印与演练删除标记。这是本机草稿保护，不是云同步。

**再问：撤销 r5 对 A 的修改，会不会抹掉 r6 对 B 的修改？** [`PreviewWorkspaceHistory`](../backend/sandbox/internal/workspace/history_linux.go#L57-L96) 在当前树上仅反做该操作涉及的路径；A 被后续改过就报冲突，B 保留。ROLLBACK 才是当前树与目标整树比较。[`WorkspaceHistoryService.restore/admit`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceHistoryService.java#L66-L105) 重做预览、校验指纹、保护选中的变更记录，再走正常写入门禁；不是倒拨 revision，也不是行级合并。

## 3. 点击运行 → 权威测试 → 带证据的报告

[`taskApi.startTest`](../frontend/src/workspace/taskApi.ts#L98-L102) 带 revision 和目标 → [`TestTaskStore.accept`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskStore.java#L102-L145) 校验 owner、期限、gate、槽位与容量，登记 execution → [V63 的 `enqueue_test`](../backend/server/src/main/resources/db/migration/V63__outbox_events.sql#L35-L52) 同事务入 outbox → [`TestTaskCoordinator.observe`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskCoordinator.java#L136-L181) 只有 claim 成功才 Start → Go [`StartTest`](../backend/sandbox/internal/workspace/task_linux.go#L22-L104) 用指定版本副本执行 → Java 快照与 SSE 返回浏览器。

| 追问 | 回答及证据 |
|---|---|
| 消息确认丢了为什么不启动两个容器？ | [`OutboxRepository.claim/begin/finish`](../backend/server/src/main/java/ai/codecraft/infrastructure/tasks/OutboxRepository.java#L12-L50) 用短租约、`SKIP LOCKED` 和消费 token 控制领取；不能凭 MQ ACK 保证外部副作用恰好一次。已派发的测试按原 execution ID 查。Go [`occupiedSlotsLocked/capacityBusy`](../backend/sandbox/internal/execution/slots_linux.go#L27-L37) 把不确定的执行也计入占用。任务结束、容器已清、可以还槽是三个判断。 |
| 为什么不看 `BUILD SUCCESS` 或只看退出码？ | [`classifyReport`](../backend/sandbox/internal/execution/evidence.go#L162-L210) 核对预期 suite、唯一 case 集合、计数、skip 和退出码。Java [`TestTaskCoordinator.confirm`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskCoordinator.java#L182-L208) 确认题包和证据，区分 XML 与编译诊断。开发终端的一段输出不是验收证据。 |
| 断线重连要重跑测试吗？ | [`useTaskStream.recover/flush`](../frontend/src/workspace/useTaskStream.ts#L28-L102) 按序号去重、合批，遇到断档或积压查 **GET 快照**，不重复 POST。慢客户端的缓冲有上限；`flush` 每条日志复制和重算长度，历史很长时仍有 CPU 成本。 |
| 模型能不能给平台故障判零分？ | [`EvaluationReportValidator.validate`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/EvaluationReportValidator.java#L30-L82) 要求四维评分、真实证据 ID、正确类型与精确加总。验证不可用时正确性和总分须为空；引用有效不等于主观判断必定公允。 |

## 4. 模型接入与 Copilot：什么可以重放，什么不能？

**接入检查** → [`ModelCheckService.start/requireValid`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckService.java#L47-L63) 按 owner 和配置版本验证；[发起新检查](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckService.java#L120-L147) 要确认费用，分别复用基础和工具能力。新检查的 30 分钟复用窗口不是所有使用资格的 TTL；`requireValid` 查的是仍保留的同版本成功证据。它也不是实时健康探测。

**付费边界** → [`ModelCheckRunner.run`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckRunner.java#L49-L88) 验随机文本、含 nonce 的工具调用、工具返回的随机回执。正常收到响应后先记用量再验内容，答案错误也可能产生费用。[`ModelCheckExecutionStore.begin/recoverExpired`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckExecutionStore.java#L76-L124) 先记派发及价格快照；未知结果不自动再发。[`ModelCostCalculator.calculate`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCostCalculator.java#L13-L24) 按普通输入、缓存命中、输出分别估价，缺价或必要计数不可靠返回空金额而不是零；价表覆盖范围见 [`ModelPriceCatalog.quote`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelPriceCatalog.java#L49-L71)。没有供应商账单就不要说“实际扣款”。

**实际工具执行** → [`CopilotRunner.run/executeReads`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotRunner.java#L54-L154) 以持久化的 turn、assistant message 和 toolPosition 推进；连续可重读工具最多四路执行，按原位置提交。挂起等审批后可继续旧工具批次；已发模型请求结果未知则按 [`CopilotExecutionStore.recover`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotExecutionStore.java#L511-L531) 收敛，不伪造另一份回复。模型提议修改并非获得落盘权限：[`CopilotProposalPreparation.exactEdit`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotProposalPreparation.java#L89-L124) 拒绝歧义/重叠并处理换行，最后仍回到第 2 节的门禁。

**追问：多 Agent 能否保证三倍加速？** [`CopilotDelegationStore.startBatch/recover`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotDelegationStore.java#L59-L98) 允许批量受理最多三个 EXPLORE 并绑定原工具位置；[`CopilotTaskRepository.queued/claim`](../backend/server/src/main/java/ai/codecraft/modules/copilot/repository/CopilotTaskRepository.java#L79-L96) 另按根任务家族决定运行资格。“建了三个子任务”不是“同时向供应商发三次请求”，更不是吞吐实测。

## 5. 打开 PTY：票据、连接、文件同步是三次不同确认

[`TerminalStore.issue/consume/authorize`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TerminalStore.java#L43-L80) 受理开发命令并保存票据摘要，兑换截止取 `min(now+30s, task.notAfter)`；[`TicketHandshake.beforeHandshake`](../backend/server/src/main/java/ai/codecraft/modules/workspace/config/TerminalWebSocketConfiguration.java#L43-L64) 检查 Origin、session、单个 ticket 子协议和无 query；[`TerminalRepository.consume`](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/TerminalRepository.java#L12-L22) 条件 UPDATE 一次消费。30 秒是换票期限，不是终端运行时限。

[`TerminalGateway.Bridge`](../backend/server/src/main/java/ai/codecraft/modules/workspace/stream/TerminalGateway.java#L95-L163) 输入/输出队列各 32 帧，用虚拟线程连接 WebSocket 与 gRPC；Go [`AttachTerminal`](../backend/sandbox/internal/workspace/terminal_linux.go#L114-L165) 只附着已受理的任务。用户要求提交时，[`SyncTerminal`](../backend/sandbox/internal/workspace/terminal_linux.go#L68-L108) 先验原 gate 并写同步意图，再停止执行；[`synchronizeCommandLocked`](../backend/sandbox/internal/workspace/command_storage_linux.go#L289-L340) 区分进程静止与已选同步。关掉只读日志窗口和断开 PTY 不能共用一个“取消”语义。

**反问实现的空档：**票已消费，但 [`afterConnectionEstablished`](../backend/server/src/main/java/ai/codecraft/modules/workspace/stream/TerminalGateway.java#L54-L66) 注册 bridge 失败时直接关 socket；[`abandoned`](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/TerminalRepository.java#L27-L28) 查的是未消费票。不能靠该扫描证明立即还槽。改进是为“已消费未附着”设可恢复期限，注入注册失败，验证最终停的是原 task 而非新会话。

CLI 代理也不能当成任意反向代理：[`ProxyTokens.issue/verify`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/security/ProxyTokens.java#L17-L48) 用进程密钥签发，验签后仍查活授权；[`LlmProxyService.tryAcquire/forwardGranted`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/LlmProxyService.java#L39-L99) 用本 JVM 的计数器限流并覆盖模型名。水平扩 Java 副本时，签名信任与并发额度都需要重新定义。

## 6. 暂停、归档、删除：不要把逻辑完成说成物理完成

- **停表时间。** [`ExercisePauseStore.confirmPause/confirmResume`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ExercisePauseStore.java#L93-L127) 等门关闭、无未决写入和相关任务静止，才用确认时刻算剩余时间；恢复成功再生成新 deadline。若点击即停表而执行还在跑，相当于白送计算时间。
- **回收历史不是按日期删文件。** [`WorkspaceMaintenanceCoordinator.collect`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceMaintenanceCoordinator.java#L25-L47) 提交预期 revision 和需保留的版本；Go [`CollectWorkspace`](../backend/sandbox/internal/workspace/collection_linux.go#L38-L167) 验证可达引用（含命令的 base hashes），先 rename 为待回收项并同步目录，再实际清理。
- **冻结不等于已经远端备份。** Go [`Freeze`](../backend/sandbox/internal/workspace/freeze_linux.go#L57-L78) 在未配置 archive 时也能冻结；已配置但上传失败则不会发布该次冻结门。[`frozenArchive.save/HydrateFrozen`](../backend/sandbox/internal/workspace/archive_linux.go#L149-L221) 先写 blob 后写 manifest，恢复校验目标卷及冻结身份。这里有可信 RPC 的恢复能力，不能据此宣称 Java 已自动迁移活演练并切流。
- **删除回执的范围。** [`DeletionCoordinator.drive`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/DeletionCoordinator.java#L29-L48) 逐实例查完成回执；Go [`DeleteWorkspace`](../backend/sandbox/internal/workspace/deletion_linux.go#L17-L107) 先同步墓碑，再停止执行、清本地负载并保留墓碑。它不发送对象桶 DELETE。要承诺归档到期回收，应按活 manifest 标记可达 blob，再设宽限期，不能按某一个演练删共享 SHA。

## 十倍负载时先测什么？

| 负载 | 源码中可证的成本 | 验证/演进，不把假设写成成绩 |
|---|---|---|
| 登录与限流 | [`SlidingWindowRepository.lock`](../backend/server/src/main/java/ai/codecraft/infrastructure/ratelimit/SlidingWindowRepository.java#L13-L16) 用固定 advisory lock；[Redis 版本](../backend/server/src/main/resources/ratelimit/sliding-window.lua#L3-L25) 对单个 hash 执行 `HGETALL` | 固定请求速率、增加活跃桶数，比较锁等待、Lua 耗时和登录 p99。优化时保留多维度记账语义。 |
| 小文件编辑、热门版本读取 | [`applyBatchLocked`](../backend/sandbox/internal/workspace/mutation_linux.go#L77-L153) 对当前树读 blob、验内容；[`WorkspaceImmutableCache.read`](../backend/server/src/main/java/ai/codecraft/modules/workspace/gateway/WorkspaceImmutableCache.java#L20-L51) 锁外加载，所以相同 miss 可能并发回源 | 测“一行编辑读取的总字节”和“同 key 并发 miss 对应的 RPC 数”；前者复用未变 manifest，后者考虑合并在途读，不缓存授权。 |
| 恢复或清理 | [`TestTaskCoordinator.recover`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskCoordinator.java#L52-L62)、[`DeletionCoordinator.recover/drive`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/DeletionCoordinator.java#L22-L46) 逐项推进，慢节点影响同轮后续任务 | 看最老未决操作年龄而不是 HTTP 受理耗时；按节点限并行，保留同实例顺序与原操作 ID。 |

**简历取舍：**后端岗优先讲第 2 节“查不到为什么还要关门”；AI 岗讲第 4 节“哪一步可以续、哪一步不应重发”；全栈岗讲第 5 节“终端同步为何要停机”或第 2 节的多标签页草稿。写清本人负责的部分，不以代码限额充当压测成绩。继续练习：[底层故障与连环追问](interview-failure-drills.md)。
