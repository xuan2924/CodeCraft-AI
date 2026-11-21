# 系统架构边界、防御机制与技术权衡指南

本文档汇聚并提炼自系统多轮全栈深度审计与架构终审结论。它不记录临时的演化流水账，而是作为**长效架构资产**，系统性回答三大核心问题：
1. **系统的本质是什么**：如何在不引入分布式事务、保持单节点高可用的前提下，建立坚不可摧的状态机？
2. **系统的边界在哪里**：为什么明确拒绝过度工程（Anti-Goals），哪些能力坚决不做？
3. **系统的深水区防御怎么实现**：如何应对跨数据库、文件系统、Docker 容器与外部大模型的未知副作用与故障恢复？

---

## 一、系统全貌与三分钟白板（Core Mental Model）

在面试或架构评审中，CodeCraft-AI 可以用“**三个事实所有者、两个提交点、五条绝对不变量**”在三分钟内完整白板推导。

```mermaid
flowchart TD
    subgraph Browser ["事实所有者 1：浏览器（交互与意图发起端）"]
        B1["草稿 (Drafts) / 会话状态"]
        B2["原意图幂等键 (Idempotency Key)"]
        B3["不拥有正式代码，不拥有权威评测结论"]
    end

    subgraph JavaPG ["事实所有者 2：Java + PostgreSQL（控制面与意图准入）"]
        J1["生命周期与授权校验 (Generation / StateVersion)"]
        J2["容量配额 (512 MiB 逻辑账本 / 轻重准入分流)"]
        J3["Copilot 任务族预算 (Family Budget 守恒账本)"]
        J4["未派发意图暂缓与对账 (Outbox Relay)"]
    end

    subgraph GoSandbox ["事实所有者 3：Go + 独占本地卷（数据面与执行事实）"]
        G1["不可变 CAS Blob 存储与提交树 (Blobs / Manifest)"]
        G2["物理文件原子 Rename 与目录 fsync"]
        G3["受限 Docker 容器执行 (只读根 / 非 root / 禁网 / 独立 tmpfs)"]
        G4["风险槽隔离 (slots_linux.go / 独占工作区)"]
    end

    B1 & B2 -->|"保存 / 提问 / 审批 / 停止意图"| J1
    J1 -->|"1. 提交意图 (Commit Intent)<br/>(同键同载荷幂等，异载荷冲突)"| J4
    J4 -->|"2. 原身份派发 (RPC / NodeEpoch 校验)"| G1
    G1 -->|"3. 提交物理文件 (Commit Files)<br/>(准备 blob -> manifest -> rename -> fsync)"| G2
    G2 -->|"4. 触发执行 / 物理清理"| G3
    G3 -->|"5. 权威执行证据回传"| G4
    G4 -->|"6. 核验身份后更新投影"| J1
```

### 1. 三个事实所有者（Fact Owners）

1. **浏览器（前端 Web IDE）**：
   - **拥有的事实**：编辑草稿（LocalStorage 保护）、当前交互焦点、意图发起时生成的客户端幂等键（Idempotency Key）。
   - **不拥有的事实**：**不拥有正式代码版本，不拥有测试与评分事实**。任何网络中断或 4xx 错误，前端保留原意图键重试，但永远不能伪造或断言后端代码已改变。
2. **Java + PostgreSQL（控制面）**：
   - **拥有的事实**：谁拥有操作权限、平台演练生命周期、512 MiB 存储配额准入、Copilot 任务族预算分配、Outbox 未派发任务的持久意图。
   - **不拥有的事实**：**不直接拥有磁盘物理文件，不包揽 Go 的物理执行细节**。Java 绝不试图跨网络 RPC 去做分布式事务；事务在本地提交后，通过发件箱异步派发或对账。
3. **Go 沙箱 + 独占卷（数据面与物理执行）**：
   - **拥有的事实**：哪个修订版本（`revision`）的物理文件真正落地、哪个 Docker 容器执行实例（`execution`）真正存在并产出了测试证据。
   - **不拥有的事实**：不管理业务租户、不负责大模型计费、不决定演练是否合法。

### 2. 两个物理提交点（Two Commit Points）

- **提交点 1：PG 提交意图（Intent Commit）**
  - 用户保存代码、触发测试、发起 Copilot 提问或点击停止，首先在 PG 事务内持久化为意图状态。
  - **幂等规则**：同一客户端幂等键携带相同载荷，幂等返回既有记录；携带不同载荷，立即拒绝冲突。未知结果先关断下游派发闸门再查，绝不把首次 `NotFound` 当作“未执行”证明。
- **提交点 2：Go 提交物理内容与执行（Content & Execution Commit）**
  - Go 接收到带身份的物理写请求：写入临时 blob → 组装不可变 manifest 树与历史回执 → 原子 `rename` 覆盖 → 父目录 `fsync` 落盘 → 返回权威回执。
  - 测试任务在确定修订的副本上启动受限 Docker 容器，捕获 Surefire 报告，产出物理证据。

### 3. 五条系统绝对不变量（Five Absolute Invariants）

1. **PG 提交意图，不提交 Go 文件**：文件内容发生变化才递增 `revision`；零变更写入只生成回执不递增版本。
2. **授权、内容与顺序三权分立**：
   - `generation`：决定当前操作页面代次与所有权；
   - `revision` + `contentSha256`：决定修改的是哪一份确切的代码内容；
   - `gateEpoch`：管迟到或跨节点失效的工作区写请求；
   - `hostEpoch`：管沙箱执行宿主节点的生命代次；
   - `stateVersion`：管 UI 投影事件的先后顺序。没有单一字段能替代其他字段。
3. **模型调用严格三段式**：
   - **段 1（事务内）**：预留费用与额度，持久化派发意图；
   - **段 2（事务外）**：发起外部 HTTP/SSE 模型网络调用；
   - **段 3（事务内）**：核对任务 owner，按实际 usage 结算；若调用超时或异常，记为 `UNKNOWN` 并锁定额度，**绝不自动重发未知收费调用**。
4. **意图停止、静默与物理清理分账**：
   - 数据库标记 `STOPPED` 仅代表“不再接受新任务与停止派发”；
   - 进程静默（PTY 挂起、容器终止）与磁盘物理清理是独立的异步清理流水线，物理未完成前槽位不释放。
5. **摘要、聊天与报告永不篡改执行事实**：
   - 模型提案不等于已应用；代码未保存不等于已进入测试；上一轮测试通过不代表新代码通过；面试报告的模型评分仅作为辅助参考，绝不覆盖 Surefire 容器判分的失败事实。

---

## 二、反过度工程与演进边界（Anti-Goals）

为了保证平台在单节点下的极高确定性与高吞吐，系统明确划定了以下**不做清单（Anti-Goals）**：

### 1. 为什么不重写 Copilot，不做通用工作流引擎？
- **取舍**：业务需要的是在结对编程演练中受控的“代码阅读 → 提案生成 → 人类审批 → 原子提交 → 增量测试”确定性闭环。
- **决策**：坚持应用自管持久化 Loop（[ADR-0001](adr/0001-copilot-application-owned-loop.md)）。SDK 仅适配网络协议，业务自管状态机。引入通用工作流引擎（如 Temporal）只会将简单的状态流转包装进复杂的中间件分布式黑盒中，徒增运维和排障成本。

### 2. 为什么不做全网通用公开判题平台？
- **取舍**：通用 Online Judge 需要对抗恶意利用系统调用的 C/C++ 内存破坏漏洞，需要极为苛刻的多租户硬隔离体系。
- **决策**：定位为**企业受邀结对演练与面试系统**。标准交付依托 Linux 内核原生能力（只读根目录、非 root 用户、Seccomp、Cgroups、禁止容器联网），将精力聚焦在副作用对账、确定性测试与结对提示上，而非无限扩充防御性反作弊基础设施。

### 3. 为什么坚持单节点（Java + Go + PG 同时钟域）优于过早分布式化？
- **取舍**：真实生产环境 90% 的面试与演练并发在单台 8 核/16 核 Linux 宿主机上即可完美消化。
- **决策**：默认部署仅需 1 个 Java、1 个 Go、1 个 PG。时钟完全同域（[ADR-0002](adr/0002-java-go-shared-linux-clock.md) / [ADR-0003](adr/0003-accept-shared-system-clock-risk.md)），利用 PG Outbox 替代外部消息队列，避免过早引入跨节点的时钟偏移、两阶段提交与分布式网络分区风险。S3 归档作为可选冷备，绝不放入交卷的核心关键路径。

### 4. 明确收紧与冻结的能力
- **收紧开发 Bash/PTY 准入**：停止任意命令自由执行，终端仅作为调试辅助，受 `SANDBOX_PTY_IDLE_TIMEOUT`（默认 30m）和互斥锁保护。
- **治理 CLI 慢流代理**：增设全局 8 / 单演练 2 的在途并发闸门，杜绝流式调用拖垮控制面 Tomcat 线程池。
- **禁止写入型子 Agent 蔓延**：子任务仅允许只读探索（`EXPLORE`），任何代码写入与提案必须回归到父任务的主通道由人类显式审批。

---

## 三、深水区跨端防御机制与落地实证

### 1. 跨 PG / 文件系统 / Docker 的未知副作用对账与恢复

#### 痛点与陷阱
当 Java 控制面下发任务给 Go，或 Go 启动 Docker 容器时，网络发生丢包或进程突然崩溃。如果将未找到的容器直接当成 `NotFound` 丢弃，迟到容器可能会在后台脏写磁盘；如果把单工作区异常上升为节点崩溃，则会导致全节点健康任务被连带阻塞。

#### 核心防御实现
- **槽位容量核算**：[`slots_linux.go`](file:///D:/hot/prototype/CodeCraft-AI/backend/sandbox/internal/execution/slots_linux.go)
  容量按 `|active ∪ uncertain|` 严格核算。任何无容器 ID 且未确认状态的执行（`container_create_unconfirmed`），被安全隔离在所属的工作区风险槽内，仅占用单槽配额，**绝不放大至整节点 `blocked = true`**。
- **并发与独立恢复**：[`recovery_linux.go`](file:///D:/hot/prototype/CodeCraft-AI/backend/sandbox/internal/execution/recovery_linux.go)
  `RecoverMonitored` 允许多工作区并发恢复，仅在发生写注册表物理故障（`registryFault`）或全局未知归属孤儿时才停收整节点。
- **免全盘扫描首派机制**：[`TestTaskCoordinator.java`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskCoordinator.java)
  健康任务首次派发时，通过 `SandboxWorkspaceGateway.executionHostEpoch` 直接获取沙箱节点的 `NodeStatus.hostEpoch`，**健康首派 0 次 `ListExecutions` 物理盘点**，消除高频执行下的盘点瓶颈。

### 2. 持久化 Agent Loop 任务族预算与调度

#### 痛点与陷阱
LLM 偶发死循环；两个工具 A/B 互相交替调用会重置单签名计数器；多子任务并发会霸占工作线程让正常用户排队饿死；模型收费调用失败后重试会导致重复扣费。

#### 核心防御实现
- **任务族全局守恒账本**：[`V74__copilot_family_budget_and_fair_queue.sql`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/resources/db/migration/V74__copilot_family_budget_and_fair_queue.sql) 与 [`CopilotFamilyBudget.java`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/java/ai/codecraft/modules/copilot/repository/CopilotFamilyBudget.java)
  根任务与所有派生子任务、压缩摘要、自动修复共享同一个家族预算（默认 12 次模型调用、32 工具步、15 分钟期限）。在 PG 事务内严格守恒：
  $$\text{可用额度} + \text{已预留额度} + \text{已结算额度} + \text{未知占用额度} == \text{初始总额度}$$
  任何网络超时的未知费用（`UNKNOWN`）直接记为未知占用，**永久锁定额度且绝不自动重发**。
- **4 轮滑动窗口拦截 A/B 空转**：[`CopilotExecutionStore.java`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotExecutionStore.java)
  不再仅比对相邻上一次签名，而是维护 4 轮签名窗口，彻底杜绝交替读同一批文件规避空转检测的漏洞。
- **安全点协作式让出与公平队列**：[`CopilotRunner.java`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/java/ai/codecraft/modules/copilot/service/CopilotRunner.java)
  同一 `root_task_id` 家族至多占用 1 个执行 worker；当完成一个批次的只读工具到达安全点且有其他家族排队时，自动触发 `yieldAfterBatch`，递增 `runnable_sequence` 并让出当前 worker，保证任务间公平调度。

### 3. 控制面线程解耦与序列化保护

#### 痛点与陷阱
全局 `ObjectMapper` 为了安全配置了反序列化深度与大小限制（4 KiB 单串、16 KiB 文档），导致大代码文件或包含大 Diff 的工具参数在反序列化时抛出 `StreamConstraintsException`；前端用中文拼接工具卡再靠正则猜测还原，极易出现错乱；HTTP 接口线程同步等待 Go 沙箱 RPC，沙箱抖动时迅速耗尽控制面线程。

#### 核心防御实现
- **专用有界工具 JSON 转换器**：[`ApplicationConfiguration.java`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/java/ai/codecraft/common/config/ApplicationConfiguration.java)
  为 Copilot 工具通道配置专用的 `copilotToolJson`（单串 128 KiB / 总文档 256 KiB），与全站基础反序列化规则隔离，彻底杜绝合法大代码提案被误杀。
- **强类型前后端投影**：
  前后端完全基于结构化的 `toolCalls` 和强类型结果通信，彻底废弃“中文拼接 + 正则匹配”的脆弱展示方案。
- **意图提交与异步唤醒彻底解耦**：[`ExerciseService.java`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/java/ai/codecraft/modules/workspace/service/ExerciseService.java) 与 [`TestTaskService.java`](file:///D:/hot/prototype/CodeCraft-AI/backend/server/src/main/java/ai/codecraft/modules/workspace/service/TestTaskService.java)
  用户点击 `end` 或 `stop` 时，数据库完成意图更新后立即向前端返回 200/202 成功响应，随后在事务外触发异步线程去调用 Go 实例清理，彻底消除沙箱网络波动对 HTTP 请求主线程的阻塞。

---

## 四、架构取舍与诚实边界（Honest Trade-offs）

在架构设计与面试中，最重要的是**实事求是地阐明系统的边界与代价**，不写虚假的“完美神话”：

| 领域 | 我们做到的事实 | 坦诚承认的代价与边界 |
|---|---|---|
| **CAS 存储准入** | 低水位轻量读写免除了 Go 层的扫描开销（[ADR-0006](adr/0006-exercise-storage-reservations.md)）。 | **不是 $O(1)$ 增量写入**。Go 仍需做整树校验，随着历史提交增多，manifest 重写成本依然呈线性增加；512 MiB 配额是逻辑账本，不是磁盘物理硬切分。 |
| **评测与防作弊** | 利用非 root、只读挂载、独立 tmpfs、无网络容器实现坚固的运行时隔离。 | **评测报告仅作为面试辅助参考**。Surefire 测试与候选代码处于同一 JVM 进程域，系统不标榜“不可作弊的权威天梯榜”，真实判分以受控单元测试通过与否为准。 |
| **外部模型收费** | 计费账本严格守恒，未知请求永不重发。 | **无法承诺供应商端的 Exactly-Once**。当外部大模型网关发生网络截断时，供应商可能已扣费，系统只能以牺牲单次调用为代价保护预算不穿透。 |
| **单节点宿主架构** | 架构极致简洁，零分布式开销，开发与演练体验极佳。 | **不支持跨多主机的透明热迁移**。单机硬件损坏需要依赖镜像冷备拉起，不承诺跨数据中心的主从无感切换。 |

---

## 五、高频面试攻防与技术辩护指南（Interview Playbook）

### Q1：你们既有 PostgreSQL 又有 Go 本地文件系统和 Docker，为什么不用分布式事务或 2PC 保证一致性？
> **答辩话术**：
> “在沙箱和编译执行场景中，引入 2PC 是一种反模式。文件系统和 Docker 容器本质上不支持 XA 事务，强行包装会导致极其脆弱的悬挂锁。
> 我们的做法是**事实所有者分治与单向对账**：
> 1. PG 只提交操作意图，不提交物理文件；
> 2. Go 通过带版本的不可变 CAS Blob 树和原子 `rename` 保证本地物理文件写入的要么全部成功、要么零残留；
> 3. 跨端全部依赖**客户端原幂等键 + 发件箱（Outbox）重试 + 状态机幂等回执**。任何阶段崩溃，恢复流程是‘先查物理事实，若无事实则关断旧代次闸门，最后由 PG 标记终止’，完全规避了分布式锁开销。”

### Q2：大模型经常出现死循环、幻觉乱调工具，你们怎么防止把系统搞崩或刷爆账单？
> **答辩话术**：
> “我们设计了四重刚性防御：
> 1. **任务族共享预算**：无论是主任务、自动摘要还是并发派生的探索子任务，全部在一个 PG 守恒账本（`copilot_family_budget`）中扣减，到达 12 次调用或 32 步立即熔断；
> 2. **未知调用绝不重发**：模型网络超时扣留额度记为 `UNKNOWN`，不盲目重发；
> 3. **4 轮滑动签名窗口**：对调用的工具名和参数哈希进行窗口分析，拦截 A/B 两个工具交替读取的死循环；
> 4. **并发读限制与安全点让出**：只读工具限制虚拟线程池并发数 ≤ 4，完成一批工具后必须到达 Checkpoint 让出 Worker，绝不让单个大任务霸占线程池。”

### Q3：如果 Go 节点在执行 Docker 测试时突然断电或被 Kill，重启后状态怎么恢复？会产生孤儿容器吗？
> **答辩话术**：
> “首先，Go 节点每次启动会自增 `hostEpoch`。Java 控制面感知到代次变更后，旧代次的任何迟到请求都会被自动丢弃。
> 其次，在 Go 节点恢复流程中，我们采用 `|active ∪ uncertain|` 风险槽隔离：未确认的容器执行仅挂起在其所属的工作区槽位中，不阻塞整个节点的其他健康任务；后台由独立的孤儿清理扫描协程（`orphans_linux.go`）根据容器元数据标签（`codecraft.task_id`）拉取并清理残留容器，完成物理回收后再释放槽位。”
