# 面试源码走读：一次演练，六条链路

> 基线：`5fcdc4a`。正文按六条业务链路组织，不按轮次拆分。故障时序、Git 修复故事和三层追问另见[《源码故障面试手册》](interview-failure-drills.md)。

**先记住一句话：** 这个系统最难的地方不是“让 AI 改代码”，而是浏览器、PostgreSQL、Go 工作区和模型供应商对“哪一次提交、哪一次执行、哪一次扣费”达成可验证的一致。每条链路都只回答三个问题：**谁拥有事实、正常路径怎么走、失败后凭什么恢复。**

**读法：** 只有 5 分钟，读 0.3 的六行表；有 30 分钟，按 1→6 顺序看“一句话 + 正常路径”；被追问时，直接看每节末尾的“最容易讲错的点”。

**结构：** 0 一页纸 → 1–6 六条链路 → 7 十倍负载 → 8 面试使用 → 附录 证据边界。

---

## 0. 一页纸

### 0.1 三个事实所有者

| 角色 | 拥有的事实 | 不拥有的事实 |
|---|---|---|
| 浏览器 | 编辑草稿、交互焦点、发起意图时生成的客户端幂等键 | 不拥有正式代码版本，不拥有测试与评分事实 |
| Java + PostgreSQL | 谁有权限、演练生命周期、存储配额、Copilot 任务族预算、Outbox 中尚未派发的持久意图 | 不直接拥有磁盘物理文件，不包揽 Go 的容器执行细节 |
| Go + 独占本地卷 | 哪个 `revision` 的物理文件真正落地、哪个 `execution` 容器真正存在并产出了测试证据 | 不管理业务租户，不负责大模型计费，不决定演练是否合法 |

这一定位决定了三端之间不做跨进程两阶段提交。Java 先在本地事务里提交“意图”，再通过 Outbox 或同步 RPC 派发；Go 只对带身份的物理写请求给出回执；写操作或付费调用的结果未知时，先保留未知状态，再对账。

### 0.2 两个提交点

1. **PG 提交意图。** 保存代码、发起测试、Copilot 提问、点击停止，先在 PostgreSQL 事务里落成意图状态。对带幂等键的变更操作，同一幂等键携带相同载荷，返回既有记录；携带不同载荷，直接冲突。未知结果先关下游闸门再查，不把第一次 `NotFound` 当成“没有执行”。
2. **Go 提交物理内容与执行。** 写临时 blob → 组装不可变 manifest 与历史回执 → 原子 `rename` → 父目录 `fsync` → 返回权威回执。测试任务在指定 revision 的副本上启动受限容器，捕获 Surefire 证据。

### 0.3 六条链路总览

| # | 用户看到的动作 | 权威事实在哪 | 核心不变量 | 失败后的第一反应 |
|---|---|---|---|---|
| 1 | 发布题包 → 分配节点 → 演练就绪 | 发布回执、准备回执、节点绑定 | 发布成功不等于节点能运行，创建返回不等于已就绪 | 重验产物、重算摘要、按 `instance`/`operation` 对账 |
| 2 | 保存文件 → Go 提交 | Go 的 `revision` 与文件 `contentSha256` | 幂等键、修订号、`gateEpoch` 三权分立 | 先关门，再查回执，不重派未知写 |
| 3 | 点击运行 → 权威测试 | Go 的执行证据，Java 的任务状态 | 只有 claim 成功才 Start，未知执行仍占槽 | 按原 `executionId` 查，不重复启动容器 |
| 4 | 模型接入与 Copilot | Java 的回合状态与预算，供应商的用量回执 | 先预留再调用，未知不重发，工具按原位置提交 | 恢复回合，不伪造另一份模型回复 |
| 5 | 打开 PTY | 一次性票据、Go 的终端附着与同步回执 | 换票 30 秒不是运行时限，同步先停后提交 | 区分“关日志窗口”和“取消执行” |
| 6 | 暂停、归档、删除 | 物理静止、冻结回执、删除回执 | 逻辑完成不等于物理完成 | 按回执与可达引用对账，不按日期猜 |

### 0.4 读前先分清核心标识

| 词 | 含义 | 它解决的问题 |
|---|---|---|
| `exercise` | 一场业务演练 | 业务生命周期，不因换工作区实例而改变 |
| `workspaceInstanceId` | 一次物理工作区实例 | 重新准备可以换实例，旧实例的迟到回执不能污染新实例 |
| `operationId` | 一次操作意图 | 区分“同一场演练里的多次准备/写入/删除” |
| `revision` | 工作区内容提交的单调序号 | 两个不同意图不能基于旧内容互相覆盖 |
| `gateEpoch` | 写入权限的代次 | 关门后，旧授权下的迟到写不能生效 |
| `hostEpoch` | 执行宿主的生命代次 | Go 重启或换宿主后，旧代次的执行请求不能注册 |

此外还有三个常用标识：`generation` 管页面/操作代次，防止旧页面用旧授权继续操作；文件级 `contentSha256` 用来判断“内容有没有变”，前端据此消解伪冲突；`stateVersion` 用来给 UI 投影事件排序。它们不能互相替代。

### 0.5 谁负责哪部分

| 部分 | 依赖与配置证据 | 运行边界 |
|---|---|---|
| 浏览器 | [package.json](../frontend/package.json)：Vue 3.5.45、Vue Query 5.106.1、Monaco 0.57.0、xterm 6.0.0；Node 24.9.0 / npm 11.6.0 | [Vite 的 `localServer.proxy`](../frontend/vite.config.ts) 将 `/api` 和 WebSocket 升级转给 Java。编辑缓冲不是工作区提交，任务日志也不是终端输入。 |
| Java 控制面 | [pom.xml](../backend/server/pom.xml)：Java 21、Spring Boot 3.5.16、MyBatis 3.0.5、Flyway、LangChain4j 1.23.0 | 同一服务内按领域分包，不是一域一微服务。[`ModelSdkClientFactory.create`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/ModelSdkClientFactory.java#L31-L54) 只选择模型协议，不替应用管理工具循环。 |
| Go 执行面 | [go.mod](../backend/sandbox/go.mod)：Go 1.26.0、toolchain 1.26.5、Docker SDK 28.5.2；[WorkspaceStorage](../backend/proto/workspace.proto#L8-L57) | Java gRPC 1.85.1 / Go gRPC 1.85.0；Go 管私有卷与执行登记。`WatchTask` 是订阅，`AttachTerminal` 是双向流，`ApplyBatch` 与 `QueryMutation` 是不同 RPC。 |
| 部署与验证 | [compose.yaml](../compose.yaml)、[application.yml](../backend/server/src/main/resources/application.yml)、[CI 工作流](../.github/workflows/tracer.yml) | PostgreSQL 镜像按 digest 固定；Redis 7.4.2、RabbitMQ 4.1.4 和 MinIO 是可选部署。默认 PG 限流、本地异步、本地实时通知。PR 快检、定时 smoke、手动 heavy 不等同，更不是生产 CD。 |

---

## 1. 题包发布 → 分配节点 → 演练就绪

**一句话：** 发布验证的是“产物 + 可执行性”，数据库记录的是“管理回执”，节点准备是“另一次带实例身份的操作”；三件事不能互相代替。

### 正常路径

1. **先验证，再复制私有快照。** [`publish-problem.mjs`](../scripts/publish-problem.mjs#L14-L45) 先重新验证，再复制私有快照；[`publicationFromSnapshot`](../scripts/publication-contract.mjs#L7-L45) 对发布输入重新计算摘要。可执行题还要核对本机 daemon、镜像 ID、平台、资源限制，以及 initial/reference 的验收摘要。Challenge 单独验证。静态 Python 分支只产出 `static-contract-only`，不能说跑过 pytest。
2. **数据库记的是管理回执。** 管理入口 [`ProblemService.publish`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ProblemService.java#L30-L35) 对原始 artifact 字节求 SHA-256；[`AdminProblemStore.publish`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/AdminProblemStore.java#L46-L57) 按管理员与 `Idempotency-Key` 认领，并把 key 绑定到版本。同样 JSON 只改空白，管理请求指纹也会变。从本地文件启动时走 [`publish(Path)`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ProblemService.java#L25-L28)：先校验、直接发布，不经过这条管理员回执链。
3. **发布不等于节点能运行。** [`ExerciseTransactionService.create`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ExerciseTransactionService.java#L57-L88) 在事务内检查旧回执、未结束演练数量和题目资格，写 `PREPARING`、操作记录与预算。[`SandboxNodeRepository.candidates`](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/SandboxNodeRepository.java#L25-L32) 只筛出已加载该题包 digest 的节点；[`SandboxRoutingStore.bind/select`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/SandboxRoutingStore.java#L19-L35) 按固定顺序锁候选行，重查后按健康状态和剩余空位选择。
4. **准备回执必须对得上身份。** [`WorkspacePreparationWorker.reconcile`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspacePreparationWorker.java#L40-L96) 在事务外发 RPC；[`PreparationReceiptValidator.matches`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/PreparationReceiptValidator.java#L8-L18) 比对实例、操作、题包、镜像、平台和初始 revision。返回后再次校验授权，才推进准备结果。HTTP 创建接口返回的是操作，不承诺同步就绪。

### 为什么这样设计

- **发布回执与准备回执是两种证明。** 前者证明“管理员提交了哪份 artifact”，后者证明“某个工作区实例确实按这份题包准备好了”。把它们合成一个“成功”状态，就无法区分“产物已入库”和“节点还没加载镜像”。
- **三个 ID 各管一件事。** `exercise` 标识业务演练，`instance` 标识物理工作区，`operation` 标识一次意图。重新准备可以换实例而保留演练；迟到的旧实例回执不得让新实例变成 `READY`。
- **节点选择只对新演练负责。** 为新演练选择健康节点，不等于为已有活工作区做透明迁移。已有演练绑定某个节点和卷之后，节点失联就显式不可用，不会换一台空白节点假装成功。

### 最容易讲错的点

| 说法 | 为什么不准确 |
|---|---|
| “发布成功，所以演练可以启动。” | 发布只证明产物与管理回执；节点是否加载了题包、是否有空位，是分配阶段的事。 |
| “创建接口返回 200，所以工作区已就绪。” | 返回的是 `operation`，准备是异步推进的；要看准备回执和演练状态。 |
| “Python 题发布成功，所以 pytest 跑过了。” | 当前静态分支只做契约验证，没有 Python 执行容器。 |
| “旧实例的迟到回执可以推进新实例。” | 回执校验包含 `instance` 与 `operation`，旧回执对不上新实例。 |
| “节点挂了就换一台重跑。” | 已有活工作区绑定原节点和原卷；换节点会丢代码或破坏单调修订号。 |

### 追问

**Q：为什么要 exercise、instance、operation 三个 ID？**
A：它们分别标识业务演练、物理工作区和一次意图。重新准备能换实例而保留演练；迟到的旧回执不得让新实例变成 `READY`。这也是“为新演练选择健康节点”不等于“为已有活工作区做透明迁移”的原因。

**Q：发布回执和准备回执分别证明什么？**
A：发布回执证明管理员提交的 artifact 摘要与版本绑定；准备回执证明某个实例、某次操作、某份题包、某个镜像和平台真的准备好。前者不能替代后者。

**Q：为什么准备 RPC 要放在事务外？**
A：网络 RPC 的耗时和结果不可控，不能把数据库事务挂在外部调用上。事务内只落意图和预算，RPC 在事务外发，结果再回写；结果未知就保留未知状态，交给对账。

**Q：节点失联后为什么不自动迁移？**
A：工作区文件树、历史回执和执行登记都在该节点的私有卷上。自动换节点会让新节点从空白卷开始，既可能丢代码，也会让 `revision` 失去连续性。系统选择显式不可用，而不是静默给出一个“看起来成功”的新工作区。

---

## 2. 保存文件 → Go 提交 → 丢响应后的对账

**一句话：** 保存的难点不是“写文件”，而是“写请求可能已经到达，也可能没有；回执可能丢失，旧权限可能迟到”。所以先确认意图，再关门，再对账。

### 正常路径：白板只画四步

1. 旧 `Apply` 还在路上。
2. 查询暂无回执。这只是一次观察，它可能先于原始 `Apply` 到达。
3. 关闭旧 epoch，持久关门。
4. 再查一次，确认已提交还是未提交。

### 源码怎么走

- [`WorkspaceWriteCoordinator.mutate/drive/confirm`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceWriteCoordinator.java#L44-L138)：先 claim 再发 `Apply`；明确业务拒绝与未知结果分开处理。对于已经派发但缺回执的操作，不重置 dispatch 位；推进关门、验证 epoch，再处理未决写入。
- [`applyBatchLocked`](../backend/sandbox/internal/workspace/mutation_linux.go#L34-L165)：同一个 request ID 先比指纹；再检查 gate、授权有效期和 `expectedRevision`。相同内容的 `UPDATE` 可以成功，且 `revision` 不增加。[`publish`](../backend/sandbox/internal/workspace/service_linux.go#L620-L673) 发布包含新树身份和回执的提交：staging 同步、rename、父目录同步。
- **三个机制不能互换。** 幂等键防同一意图重复处理；`revision` 防两个不同意图基于旧内容互相覆盖；`gateEpoch` 防旧权限在门关闭后仍生效。这一保证用“部分操作必须等对账”的可用性作交换。

### 为什么“查不到”不能直接重试

第一次 `QueryMutation` 返回空，只能说明“此刻没有看到回执”，不能证明“原来的 `Apply` 不会在之后提交”。如果直接重发，可能出现两种坏结果：

- 原请求其实已经提交，重发造成重复副作用；
- 原请求没提交，但重发基于了更新的内容，覆盖别人后来的修改。

所以顺序必须是：**先持久关门，阻断旧 epoch 的迟到写；再查回执；查不到才按未提交处理。** 第一次查询可以发生，但它只用于观察，不能拿它做裁决。这也是 `WorkspaceWriteCoordinator` 在“已派发但缺回执”时不重置 dispatch 位的原因。

### 前端对应的问题是“迟到的成功”

- [`editorBuffer.committed/observe`](../frontend/src/workspace/editorBuffer.ts#L17-L41) 只把当时提交的文本设为新基线，不覆盖等待期间继续输入的字符。整个工作区 `revision` 变了、但文件 `contentSha256` 没变时，可以推进基线而不丢编辑。
- [`drafts.putDraft/sealDraftsForLogout`](../frontend/src/workspace/drafts.ts#L71-L139) 在 IndexedDB 事务中校验 writer epoch、账号封印与演练删除标记。这是本机草稿保护，不是云同步。

### 撤销 r5 对 A 的修改，会不会抹掉 r6 对 B 的修改？

不会。 [`PreviewWorkspaceHistory`](../backend/sandbox/internal/workspace/history_linux.go#L57-L96) 在当前树上只反做该操作涉及的路径；A 在 r5 之后被改过就报冲突，B 保留。`ROLLBACK` 才是“当前树与目标整树比较”。[`WorkspaceHistoryService.restore/admit`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceHistoryService.java#L66-L105) 会重做预览、校验指纹、保护选中的变更记录，再走正常写入门禁；它不是倒拨 `revision`，也不是行级合并。

### 最容易讲错的点

| 说法 | 为什么不准确 |
|---|---|
| “查询没回执，就是没执行。” | 查询是一次观察，可能早于原始 `Apply`；必须先用关门阻断迟到写。 |
| “用同一个 request ID 重发就绝对安全。” | 同 ID 同载荷才会返回原回执；同 ID 换载荷会冲突。 |
| “`revision` 没变，说明什么都没写。” | 相同内容的 `UPDATE` 可以成功且不增加 `revision`。 |
| “撤销就是回滚到旧 revision。” | `UNDO` 只反做该操作涉及的路径；`ROLLBACK` 才是整树比较。 |
| “草稿在 IndexedDB 里，所以多端同步了。” | 那是本机草稿保护，有 writer epoch、账号封印和删除标记，不是云同步。 |

---

## 3. 点击运行 → 权威测试 → 带证据的报告

**一句话：** 测试不是“跑一下命令”，而是“在指定 revision 的副本上执行、用 execution ID 认领、用证据分类、用快照恢复”。

### 正常路径

1. [`taskApi.startTest`](../frontend/src/workspace/taskApi.ts#L98-L102) 带 `revision` 和 `target` 发起请求。
2. [`TestTaskStore.accept`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskStore.java#L102-L145) 校验 owner、期限、gate、槽位与容量，登记 execution。
3. [V63 的 `enqueue_test`](../backend/server/src/main/resources/db/migration/V63__outbox_events.sql#L35-L52) 在同一事务里写 Outbox。
4. [`TestTaskCoordinator.observe`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskCoordinator.java#L136-L181) 只有 claim 成功才调用 Go `StartTest`。
5. Go [`StartTest`](../backend/sandbox/internal/workspace/task_linux.go#L22-L104) 用指定版本的副本执行。
6. Java 保存快照，并通过 SSE 把日志和结果推给浏览器。

### 四个关键边界

**1. 消息确认丢了，为什么不启动两个容器？**

[`OutboxRepository.claim/begin/finish`](../backend/server/src/main/java/ai/codecraft/infrastructure/tasks/OutboxRepository.java#L12-L50) 用短租约、`SKIP LOCKED` 和消费 token 控制领取。MQ 的 ACK 不能保证外部副作用恰好一次；已派发的测试按原 `executionId` 查询，而不是再发一次 `StartTest`。Go [`occupiedSlotsLocked/capacityBusy`](../backend/sandbox/internal/execution/slots_linux.go#L27-L37) 把不确定的执行也计入占用。**任务结束、容器已清、槽位可还，是三个判断。**

**2. 为什么不看 `BUILD SUCCESS` 或只看退出码？**

[`classifyReport`](../backend/sandbox/internal/execution/evidence.go#L162-L210) 核对预期 suite、唯一 case 集合、计数、skip 和退出码。Java [`TestTaskCoordinator.confirm`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskCoordinator.java#L182-L208) 再确认题包与证据，并区分 XML 与编译诊断。开发终端的一段输出不是验收证据。

**3. 断线重连要重跑测试吗？**

不要。 [`useTaskStream.recover/flush`](../frontend/src/workspace/useTaskStream.ts#L28-L102) 按序号去重、合批；遇到断档或积压查 `GET` 快照，不重复 `POST`。慢客户端的缓冲有上限；`flush` 每条日志都复制并重算长度，历史很长时仍有 CPU 成本。

**4. 模型能不能给平台故障判零分？**

不能。[`EvaluationReportValidator.validate`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/EvaluationReportValidator.java#L30-L82) 要求四维评分、真实证据 ID、正确类型与精确加总。验证不可用时，正确性和总分必须为空；引用有效也不等于主观判断必定公允。

### 最容易讲错的点

| 说法 | 为什么不准确 |
|---|---|
| “`BUILD SUCCESS` 就是测试通过。” | 验收看的是权威 Surefire 证据与预期 suite，不是构建日志。 |
| “退出码 0 就是通过。” | 退出码要与报告计数、case 集合、skip 一起核对。 |
| “断线了重新跑一遍最稳。” | 重跑会多花一次执行成本，也可能绕开原 execution 的对账；应查快照续传。 |
| “模型说 0 分就是 0 分。” | 平台故障不计为代码失败；验证不可用时正确性与总分必须为空。 |
| “日志就是证据。” | 日志是操作输出；权威证据是受控测试产物。 |

---

## 4. 模型接入与 Copilot：什么可以重放，什么不能

**一句话：** 模型调用是“先付费、后拿结果”的外部副作用；能重放的是本地状态推进，不能重放的是已派发但结果未知的付费请求。本节只回答两件事：**哪些调用可以重放，哪些状态必须收敛。**

**先记三句话：** ① 付费调用先预留，未知不重发；② 本地回合按 `turn + toolPosition` 推进；③ 子任务与预算按家族管理，安全点才让出。

### 接入检查：先证明“这个配置还能用”

[`ModelCheckService.requireValid`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckService.java#L47-L63) 按 owner 和配置版本验证；[`start`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckService.java#L120-L147) 发起新检查时要确认费用，并分别复用基础能力与工具能力的成功证据。新检查的 30 分钟复用窗口不是所有使用资格的 TTL；`requireValid` 查的是仍保留的同版本成功证据，它也不是实时健康探测。

### 付费边界：未知结果不自动再发

[`ModelCheckRunner.run`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckRunner.java#L49-L88) 验随机文本、含 nonce 的工具调用、工具返回的随机回执。正常收到响应后先记用量再验内容，所以答案错误也可能产生费用。[`ModelCheckExecutionStore.begin`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckExecutionStore.java#L41-L75) 先记派发及价格快照；[`recoverExpired`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCheckExecutionStore.java#L110-L124) 把过期或放弃的请求收敛为终态，不自动再发。

[`ModelCostCalculator.calculate`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelCostCalculator.java#L13-L24) 按普通输入、缓存命中、输出分别估价；缺价或必要计数不可靠时返回空金额，而不是零。价表覆盖范围见 [`ModelPriceCatalog.quote`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/ModelPriceCatalog.java#L49-L71)。没有供应商账单，就不要说“实际扣款”。

### 工具执行：按持久化位置推进，不按内存重放

[`CopilotRunner.run`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotRunner.java#L54-L154) 以持久化的 turn、assistant message 和 `toolPosition` 推进；[`executeReads`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotRunner.java#L171-L205) 把连续可重读工具聚成最多四路并发，并按原位置提交。挂起等审批后可以继续旧工具批次；已发模型请求结果未知，则按 [`CopilotExecutionStore.recover`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotExecutionStore.java#L511-L531) 收敛，不伪造另一份回复。

模型提议修改并不等于获得落盘权限：[`CopilotProposalPreparation.exactEdit`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotProposalPreparation.java#L89-L124) 拒绝歧义/重叠匹配并处理换行，最后仍回到第 2 节的写入门禁。

### 安全点：什么时候可以让出

- 连续只读工具最多聚合成一个窗口，窗口内最多四路并发；`EXPLORE` 委派最多三个。
- 整个窗口在启动前一次性登记准入并持久化工具槽位；执行中每 100ms 轮询租约/停止标记。
- **只有当前窗口的全部 `completeTool` 落库后**，外层循环才检查 `steerAtBoundary`，避免把一组 `tool_calls` 与 `tool_results` 在半途撕裂。
- 若还有未决外部副作用（`proposals.applying`、`tests.waiting`、`commands.waiting`、`delegations.pending`），`supersedeOldBatch` 拒绝抢占，直到外部状态收敛。

### 任务族预算：把“一个任务”扩成“一个家族”

根任务、派生子任务、压缩摘要（含一次有界格式修复）共享同一个家族预算：默认 12 次模型调用、32 个工具步、15 分钟期限（[`CopilotProperties`](../backend/server/src/main/java/ai/codecraft/modules/copilot/config/CopilotProperties.java#L11-L15)）。[`V74`](../backend/server/src/main/resources/db/migration/V74__copilot_family_budget_and_fair_queue.sql#L1-L24) 与 [`CopilotFamilyBudget`](../backend/server/src/main/java/ai/codecraft/modules/copilot/repository/CopilotFamilyBudget.java#L1-L45) 在 PostgreSQL 事务里守恒：

```text
可用额度 + 已预留 + 已结算 + 未知占用 == 初始总额度
```

超时或网络异常导致的未知费用记入 `UNKNOWN_OCCUPIED`，永久锁定额度且不自动重发。`chargeId` 让每一次调用都能从 `RESERVED` 收敛到 `SETTLED` 或 `UNKNOWN_OCCUPIED`，不会出现“扣了钱但没有账”的状态。

同一个 `root_task_id` 家族至多占用一个执行 worker；完成一批只读工具到达安全点、且其他家族在排队时，[`yieldAfterBatch`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotExecutionStore.java#L461-L470) 递增 `runnable_sequence` 并让出 worker。这样短任务不会被长任务一直插队。

### 多 Agent 能不能保证三倍加速？

不能这样讲。 [`CopilotDelegationStore.startBatch`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotDelegationStore.java#L59-L88) 允许批量受理最多三个 `EXPLORE`，并绑定原工具位置；[`recover`](../backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotDelegationStore.java#L109-L118) 负责收敛挂起的子任务；[`CopilotTaskRepository.queued/claim`](../backend/server/src/main/java/ai/codecraft/modules/copilot/repository/CopilotTaskRepository.java#L79-L96) 另按根任务家族决定运行资格。**“建了三个子任务”不等于“同时向供应商发三次请求”，更不是吞吐实测。**

### 量化边界：脚本回放能说明什么

在确定性脚本回放里，四路并行读把模型轮次从 5 轮压到 2 轮，累计请求字节 `98,285 B → 39,054 B`；`EXPLORE` 把父任务末次请求从 `16,948 B` 降到 `4,005 B`，但按任务族全量统计，总请求反而增加 `+9,439 B`（`68,538 B → 77,977 B`，模型调用 4 → 8 次）。所以不能把“单次父上下文变短”说成“总成本下降”，必须用任务族账本与单族 1-worker 调度守住总预算与公平性。

这些数字来自 [`CopilotReplayEvalTest`](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotReplayEvalTest.java#L17-L38) 与 [`CopilotPersistenceIT.familyEval`](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotPersistenceIT.java#L1763-L1829)：真实 Runner、ToolExecutor 与隔离 PostgreSQL 容器，模型驱动是脚本替身；统计的是本地请求信封字节和估算 token，不是供应商账单或公网延迟。

### 最容易讲错的点

| 说法 | 为什么不准确 |
|---|---|
| “模型调用超时了，重发一次就行。” | 超时可能已经产生费用；未知结果记 `UNKNOWN_OCCUPIED`，不自动重发。 |
| “答案错了就不该收费。” | 正常收到响应后先记用量再验内容；答案错误也可能产生费用。 |
| “没有价格就是零元。” | 缺价或计数不可靠时返回空金额，不是零。 |
| “建了三个子任务，所以三倍加速。” | 子任务受家族预算、worker 资格和安全点约束，不等于并发供应商请求。 |
| “父上下文变短，所以总成本下降。” | `EXPLORE` 回放里父消息变短，但家族总请求反而增加。 |
| “模型提案就是已写入。” | 提案只是意图；仍要走审批与第 2 节的写入门禁。 |

---

## 5. 打开 PTY：票据、连接、文件同步是三次不同确认

**一句话：** 换票、附着、同步是三个动作；任何一个成功都不能推出另外两个也成功。

### 换票

[`TerminalStore.issue/consume/authorize`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TerminalStore.java#L43-L80) 受理开发命令并保存票据摘要；兑换截止取 `min(now+30s, task.notAfter)`。[`TicketHandshake.beforeHandshake`](../backend/server/src/main/java/ai/codecraft/modules/workspace/config/TerminalWebSocketConfiguration.java#L43-L64) 检查 Origin、session、单个 `ticket.` 子协议和无 query；[`TerminalRepository.consume`](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/TerminalRepository.java#L12-L22) 用条件 UPDATE 只消费一次。**30 秒是换票期限，不是终端运行时限。**

### 附着

[`TerminalGateway.Bridge`](../backend/server/src/main/java/ai/codecraft/modules/workspace/stream/TerminalGateway.java#L95-L163) 输入/输出队列各 32 帧，用虚拟线程连接 WebSocket 与 gRPC；Go [`AttachTerminal`](../backend/sandbox/internal/workspace/terminal_linux.go#L114-L165) 只附着已受理的任务。用户要求提交时，[`SyncTerminal`](../backend/sandbox/internal/workspace/terminal_linux.go#L68-L108) 先验原 gate 并写同步意图，再停止执行；[`synchronizeCommandLocked`](../backend/sandbox/internal/workspace/command_storage_linux.go#L289-L340) 区分进程静止与已选同步。**关掉只读日志窗口和断开 PTY 不能共用一个“取消”语义。**

### 票据已消费但附着失败的空档

票已消费，但 [`afterConnectionEstablished`](../backend/server/src/main/java/ai/codecraft/modules/workspace/stream/TerminalGateway.java#L54-L66) 注册 bridge 失败时直接关 socket；[`abandoned`](../backend/server/src/main/java/ai/codecraft/modules/workspace/repository/TerminalRepository.java#L27-L28) 查的是**未消费**票。不能靠该扫描证明“立即还槽”。改进方向是为“已消费未附着”设可恢复期限，注入注册失败，验证最终停的是原 task 而不是新会话。

### CLI 代理不能当成任意反向代理

[`ProxyTokens.issue/verify`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/security/ProxyTokens.java#L17-L48) 用进程密钥签发，验签后仍查活授权；[`LlmProxyService.tryAcquire/forwardGranted`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/service/LlmProxyService.java#L39-L99) 用本 JVM 的计数器限流（全局 8 / 单演练 2 在途），并覆盖模型名。水平扩 Java 副本时，签名信任与并发额度都需要重新定义。

### 最容易讲错的点

| 说法 | 为什么不准确 |
|---|---|
| “票 30 秒有效，所以终端只能跑 30 秒。” | 30 秒是换票期限；运行时限由授权、空闲和总时长等条件决定。 |
| “关掉日志窗口就是停止终端。” | 只读观察窗口和 PTY 附着是不同语义；取消执行要走 stop/sync。 |
| “sync 返回 202，文件已经提交。” | 202 只表示已请求收敛；要查原 command 的静默、同步和 revision 投影。 |
| “票被消费了，扫描一定能回收。” | `abandoned` 只查未消费票；已消费未附着需要单独的恢复期限。 |
| “CLI 代理可以转发任意请求。” | 它是固定目的地、有模型名覆盖和在途闸门的受控代理。 |

---

## 6. 暂停、归档、删除：不要把逻辑完成说成物理完成

**一句话：** “状态已改”与“磁盘已清”是两件事；暂停要等静止，冻结不等于远端备份，删除回执也不等于对象桶已回收。

### 停表时间

[`ExercisePauseStore.confirmPause/confirmResume`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ExercisePauseStore.java#L93-L127) 等门关闭、无未决写入、相关任务静止，才用确认时刻计算剩余时间；恢复成功再生成新的 deadline。**若点击即停表而执行还在跑，相当于白送计算时间。**

### 回收历史不是按日期删文件

单场存储预算是 512 MiB 的逻辑账本（[`StorageProperties`](../backend/server/src/main/java/ai/codecraft/modules/workspace/config/StorageProperties.java#L7-L11)），不是给每个工作区切一块 512 MiB 磁盘；需要 Go 计量时仍按目录扫描。

[`WorkspaceMaintenanceCoordinator.collect`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/WorkspaceMaintenanceCoordinator.java#L25-L47) 提交预期 `revision` 和需保留的版本；Go [`CollectWorkspace`](../backend/sandbox/internal/workspace/collection_linux.go#L38-L167) 验证可达引用（含命令的 base hashes），先把待回收项 rename 为 `gc-*` 并同步目录，再实际清理。**先记录回收决定，再删除内容**，崩溃后不会把半删的提交误认成损坏的活权威。

### 冻结不等于已经远端备份

Go [`Freeze`](../backend/sandbox/internal/workspace/freeze_linux.go#L57-L78) 在未配置 archive 时也能冻结；已配置但上传失败，则不会发布该次冻结门。[`frozenArchive.save/HydrateFrozen`](../backend/sandbox/internal/workspace/archive_linux.go#L149-L221) 先写 blob 后写 manifest，恢复时校验目标卷及冻结身份。这里有可信 RPC 的恢复能力，不能据此宣称 Java 已自动迁移活演练并切流。

### 删除回执的范围

[`DeletionCoordinator.drive`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/DeletionCoordinator.java#L29-L48) 逐实例查完成回执；Go [`DeleteWorkspace`](../backend/sandbox/internal/workspace/deletion_linux.go#L17-L107) 先同步墓碑，再停止执行、清本地负载并保留墓碑。**它不发送对象桶 DELETE。** 要承诺归档到期回收，应按活 manifest 标记可达 blob，再设宽限期，不能按某一个演练删共享 SHA。

### 最容易讲错的点

| 说法 | 为什么不准确 |
|---|---|
| “点了暂停，计时立刻停止。” | 要等门关闭、无未决写入、任务静止，才用确认时刻停表。 |
| “冻结成功，所以远端已有备份。” | 未配置 archive 也能冻结；配置了上传失败则不会发布冻结门。 |
| “删除回执到了，对象桶也清了。” | 删除回执只覆盖工作区本地负载；对象桶需要按 manifest 可达性单独回收。 |
| “按演练删共享 SHA 就行。” | 共享 blob 可能被其他版本引用；要按活 manifest 标记可达，再设宽限期。 |

---

## 7. 十倍负载时先测什么

不要先报“支持多少并发”。先看源码里可证的成本，再设计能证伪的测量。

| 负载 | 源码中可证的成本 | 验证/演进，不把假设写成成绩 |
|---|---|---|
| 登录与限流 | [`SlidingWindowRepository.lock`](../backend/server/src/main/java/ai/codecraft/infrastructure/ratelimit/SlidingWindowRepository.java#L13-L16) 用固定 advisory lock；[Redis 版本](../backend/server/src/main/resources/ratelimit/sliding-window.lua#L3-L25) 对单个 hash 执行 `HGETALL` | 固定请求速率、增加活跃桶数，比较锁等待、Lua 耗时和登录 p99。优化时保留多维度记账语义。 |
| 小文件编辑、热门版本读取 | [`applyBatchLocked`](../backend/sandbox/internal/workspace/mutation_linux.go#L77-L153) 对当前树读 blob、验内容；[`WorkspaceImmutableCache.read`](../backend/server/src/main/java/ai/codecraft/modules/workspace/gateway/WorkspaceImmutableCache.java#L20-L51) 锁外加载，所以相同 miss 可能并发回源 | 测“一行编辑读取的总字节”和“同 key 并发 miss 对应的 RPC 数”；前者复用未变 manifest，后者考虑合并在途读，不缓存授权。 |
| 恢复或清理 | [`TestTaskCoordinator.recover`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskCoordinator.java#L52-L62)、[`DeletionCoordinator.recover/drive`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/DeletionCoordinator.java#L22-L46) 逐项推进，慢节点影响同轮后续任务 | 看最老未决操作年龄，而不是 HTTP 受理耗时；按节点限并行，保留同实例顺序与原操作 ID。 |

---

## 8. 怎么用这份材料准备面试

- **后端岗**：优先讲第 2 节“查不到为什么还要关门”，再讲第 3 节的 Outbox 与 execution 对账。
- **AI 岗**：优先讲第 4 节“哪一步可以续、哪一步不应重发”，以及任务族预算、安全点和未知费用。
- **全栈岗**：优先讲第 5 节“终端同步为何要停机”，或第 2 节的多标签页草稿与迟到成功。
- **讲边界**：写清本人负责的部分；代码里的 permit、队列、连接数是准入上限，不是吞吐成绩；没有跑过的压测、没有账单的模型调用，不要报成实测结果。

---

## 附录：本文结论的验证边界

以下是两轮分析当时的定向记录，基线相同，测试有重叠，不累加成覆盖率，也不代表本文编辑时重新运行。

| 轮次 | 实际执行 | 不能据此声称 |
|---|---|---|
| 第一轮 | `editorBuffer.test.ts` 6 项；`problem-contract.test.mjs`、`publication-contract.test.mjs` 17 项通过 | 不是运行真实浏览器和权威判题容器。 |
| 第二轮 | Java 71（终端、历史、反馈、模型检查/代理等），前端 27（7 文件），Node 发布契约 17，共 115 项通过 | 不含真实供应商、Docker PTY、MinIO 或端到端演练。 |

第三轮的定向验证与“不能声称”的边界，见[《源码故障面试手册》的证据账本](interview-failure-drills.md#附录证据账本哪些结果可以报)。
