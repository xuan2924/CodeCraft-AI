# CodeCraft-AI 后端 / Agent 面试简历证据菜单

> **基线与门禁**：生产代码 `69fe8d8`（2026-11-22，零生产逻辑改动，仅新增验证测试与实验档案）；最新收口门禁 `CODECRAFT_QUICK_TIMEOUT_SECONDS=180 node scripts/verify.mjs --quick` 退出码 `0`（`56.98s`，Java 573 项含 2 项缺 PG 条件跳过）。
> **原始证据溯源**：[原始实验台账](experiments/interview-evidence-runlog.md) · [Stage 1](experiments/stage1/) · [Stage 2](experiments/stage2/) · [Wave 4 二期](experiments/stage3-wave4v2/)。
> **总口径红线**：全文数字均为受控实验/测试环境实测，**不代表线上生产指标、真实供应商账单或普遍解题率**；所有失败、跳过与不可判定项均如实保留。

---

## 一、30 秒速查总表与按岗位选卡

### 1. 全卡片速查

| 编号（原 runlog 编号） | 主题 | 适合岗位 | 核心实测抓手 | 证据层级 |
|---|---|---|---|---|
| **[01](#核心卡-01agent-任务族全量预算守恒与批量只读窗口runlog-卡-1)**（卡 1） | 任务族预算守恒 + 批量只读 | Agent Infra / 综合 | Explore 父消息 `-76%` 但全族 `+9,439 B`（`4→8` 次）；四读窗口 `4→1`、峰值 `1→4` | Tier 2（PG17 + 脚本） |
| **[02](#核心卡-02跨端未知副作用恢复与防重派runlog-卡-2)**（卡 2） | 未知副作用恢复 + 防重派 | 后端 / Agent 通用 | PG 拨钟未知占 `1`、重调度额外派发 `0`、迟到回写全拒；真进程强杀 IT 两条均 `1/1` | Tier 2 + Tier 1（真 Docker） |
| **[03](#核心卡-03go-执行故障域收缩与首派免全盘扫描runlog-卡-3)**（卡 3） | Go 工作区风险槽隔离 | 后端 / Go / 基础设施 | 同故障注入无关工作区 B 通过率 `0/4 → 4/4`；缺回执负对照均安全停收；首派 `inventoryFor=0` | Tier 2（WSL2 跨版本 + mock） |
| **[04](#核心卡-04go-沙箱-cas-内容寻址存储内核runlog-卡-4)**（卡 4） | Go CAS 存储内核 | 后端 / Go / 存储 | `de38cff → 5b3e32d` 同盘 1/16 改动保留磁盘 `-80.2%`（`2,093,056 → 413,696 B`）、中位 `41.591 → 8.998 ms` | Tier 2（WSL2 ext4 真实 worktree） |
| **[05](#核心卡-05agent-可恢复上下文投影与真模型回读实证runlog-卡-7)**（卡 7） | 可恢复 Micro-Compaction | Agent Infra | 离线长轨迹 `-15.1%` / 短轨迹零扰动；真模型 `B4-on` 回读后 SHA256 `1/1`，但 ON 总输入高于 OFF | Tier 2 + Wave 4 真模型 |
| **[06](#核心卡-06agent-工具读前写正确性runlog-卡-8)**（卡 8） | 读前写文件级 SHA 基线 | Agent Harness / 综合 | 只改 A 时未变 B 额外模型重读 `0`；外部真改 B 时旧摘要严格 `CONFLICT`（`0` 覆盖） | Tier 2（PG17 两路径） |
| **[备选 A](#备选-a控制面异步受理与存储准入)** | 控制面异步受理与配额分流 | 高并发 Web 后端 | `end`/`stop` 受理 `<200 ms`；混合 `stop` 受理 `89.712 ms` / 驱动至 PG 确认 `282.579 ms`（含容器移除）；`admit` 热缓存 `0` 实测 | 单测 + 混合夹具 |
| **[备选 B](#备选-b容器沙箱安全隔离与真题包自检)** | 容器隔离与题包双阶段自检 | 云沙箱 / 安全平台 | `test-execution.mjs` `63` 顶层 PASS + `1` SKIP；`sliding-window-rate-limiter` `base 9/9` + `challenge 14/14` | Tier 1（真 Docker） |
| **[备选 C](#备选-c独立机制追问小卡)** | 观察去写放大 / Steer / 空转 | 面试深挖加分项 | `Runner.observe` 静默假 daemon 请求 `1` 次；Steer 失效旧审批；A/B 空转第 `5` 次停 | WSL2 + PG17 |

### 2. 按目标岗位一键拼装（建议每份简历挑 3~4 条）

| 投递方向 | 推荐选卡 | 选卡逻辑 |
|---|---|---|
| **纯后端 / 基础设施 JD** | **02 + 03 + 04**（可换入备选 A） | 未知副作用恢复 + 故障爆炸半径隔离 + CAS 存储内核，直击分布式可靠性与底层 IO |
| **Agent Infra / AI Harness JD** | **01 + 02 + 05 + 06** | 任务族成本账本 + 未知计费防重 + 上下文折叠双向实证 + 读前写基线正确性 |
| **后端 + Agent 综合 JD** | **01 + 02 + 04 + 06** | 兼顾 Go/PG 系统工程厚度与 Agent Harness 正确性设计 |
| **云沙箱 / 安全隔离平台 JD** | **02 + 03 + 04 + 备选 B** | 突出受限容器隔离、风险槽边界与双阶段真容器评测闭环 |

> **选卡防重复原则**：同一份简历避免连续放两条都只强调“节省字节”的表述。同时选 **01** 与 **05** 时，01 主讲**“全任务族计量抓出局部指标失真”**，05 主讲**“可恢复上下文折叠在真实回读任务中的窗口/成本权衡”**。

---

## 二、核心 6 张简历证据卡

### 核心卡 01｜Agent 任务族全量预算守恒与批量只读窗口（runlog 卡 1）

#### 简历直贴版
> 设计自管 Agent Loop 的 PostgreSQL 任务族硬预算账本（`V74`，统管主任务、子任务与自动摘要）及 4 路只读并发窗口；隔离 PG17 确定性回放验证 4/4 任务族预算守恒，识破 3 路 `EXPLORE`“末次父消息缩至 `4,005 B` 但全族请求反增 `+9,439 B`（调用 `4→8`）”的局部计量偏差，4 路只读并发将执行窗口由 `4→1`、峰值并发由 `1→4`（模型调用 `5→2`、本地累计信封 `98,285→39,054 B`）。

#### 核心问题与机制
- **痛点**：只看父任务上下文长度会误判子任务“更省钱”；多子任务还会抢占线程池导致其他任务饥饿。
- **机制**：`V74` 建立任务族硬预算账本，在事务内守恒扣减全部主/子任务与摘要调用；同时约束单 `root_task_id` 至多占 `1` worker，整批工具完成的安全点触发 `yieldAfterBatch` 让出调度权，并发只读窗口上限设为 `4`。

#### 实测对照表（隔离 PG17 + 脚本 `ModelCallDriver`，0 外部付费调用，见 [replay.json](experiments/stage1/replay.json)）

| 对照组 | 读窗口 / 峰值并发 | 任务族模型调用 / 工具步 | 末次父消息 B | 全族累计请求 B | 预算守恒 |
|---|---:|---:|---:|---:|---|
| 4 读串行（`A_serial`） | 4 / 1 | 5 / 4 | 21,947 | 98,285 | 是 |
| 4 读并发（`A_parallel`） | **1 / 4** | **2 / 4** | 21,779 | 39,054 | 是 |
| 3 路主任务（`B_main`） | 3 / 1 | 4 / 3 | 16,948 | 68,538 | 是 |
| 3 路 Explore（`B_explore`） | — | **8 / 6** | **4,005** | **77,977（+9,439）** | 是 |

#### 面试口述与追问要点
- **30 秒开场**：先讲反例——3 路 Explore 让父消息从 `16,948 B` 降到 `4,005 B`，但全族累计请求反而涨了 `9,439 B`、调用从 `4` 变 `8`。所以必须按任务族记账并限制单族 worker 占用，四读窗口 `4→1` 作为执行器批量消费能力的佐证。
- **2 分钟追问**：展开 `V74` 预算守恒公式、单族 1-worker 约束与 `yieldAfterBatch` 安全点公平调度。

#### 防翻车红线与实现锚点
- **绝不说错**：四读 `5→2` 由脚本决定是否批量发 tool_calls，证明的是**执行器能安全消费批量只读窗口**，**不证明**模型规划变聪明、账单或公网延迟下降（读替身固定等待 `80 ms`，本轮单次墙钟 `1,954 / 942 ms` 不含公网耗时）。
- **实现 / 证据锚点**（Commit 仅证明项目演进，面试按本人实际职责引用）：`b756715`（只读批执行）、`5b5ce05`（任务族预算账本）、`c090b00`（单族 1-worker 公平调度）、`dd2abf2`（全任务族回放口径修正）。

---

### 核心卡 02｜跨端未知副作用恢复与防重派（runlog 卡 2）

#### 简历直贴版
> 针对模型派发失联、Go 已提交后 Java 落回执崩溃与 Java/Go 双重启导致的未知副作用风险，构建 PG 意图提交 + 三段式模型调用（预留 → 事务外请求 → 结算/锁定未知）+ 过期 worker 栅栏拒绝机制；PG17 租约推进验证保留 `1` 笔未知占用、重调度额外派发 `0` 次、迟到写回全拒；真 Docker + PG + 子 JVM 强杀 IT（`CopilotCrashRecoveryIT`、`WorkspaceCrashRecoveryIT`）均 `1/1` 通过且零副作用重放。

#### 核心问题与机制
- **痛点**：网络断连或进程硬崩后，控制面无法得知外部模型或下游 Go 是否已执行成功；盲目重试会双扣费或覆写代码。
- **机制**：事务内先预留额度并落盘派发记录，事务外调外部依赖，回调时核验 worker 归属；失联/过期收敛为 `MODEL_RESULT_UNKNOWN`，在该任务族生命周期内保留 `UNKNOWN_OCCUPIED` 占用且不自动释放重发，同时拒绝原 worker 迟到写回。

#### 两层实证对照表（严格分列，不混说拨钟与杀进程）

| 证据层级 | 实跑用例与日志 | 观测事实 |
|---|---|---|
| **Tier 2：PG17 状态机拨钟** | `expiredDispatchedRequestIsInterruptedWithoutAnotherPaidCall`（[java.txt](experiments/stage1/java.txt)） | 派发记录建立后测试时钟 `+130s`：状态收敛为 `INTERRUPTED / MODEL_RESULT_UNKNOWN`；未知占用 `1`，旧 worker 迟到 `completeModel` / `completeTool` 均返回 `false`，恢复后再次调度（`runner.run`）对 driver 额外派发 `0` 次。 |
| **Tier 1：真 Docker + PG + 子 JVM 硬崩溃** | `CopilotCrashRecoveryIT`（exit 0，外层 `232s` / IT `110.4s`，[copilot-recovery.txt](experiments/stage2/copilot-recovery.txt)）<br>`WorkspaceCrashRecoveryIT`（exit 0，外层 `176s` / IT `64.67s`，[workspace-recovery.txt](experiments/stage2/workspace-recovery.txt)） | `CopilotCrashRecoveryIT` `1/1` PASS：Go 已提交但 Java 落业务回执前/后崩溃均核对原操作与修订不重放；流式中断后原 `fixture-stream` 在 [model-calls.txt](experiments/stage2/receipts/model-calls.txt) 仅 `1` 条；Java/Go 双重启后原 `execution` 对账为 `STOPPED` 且 `starts.txt` 仅 `1` 条（[result.json](experiments/stage2/receipts/result.json)）。`WorkspaceCrashRecoveryIT` `1/1` PASS：两次 JVM exit `137` 硬崩后恢复原 `ApplyBatch` 修订 `1` 与原 `StartTest` 执行且无重派。 |

#### 面试口述与追问要点
- **30 秒开场**：明确区分 PG 意图提交与 Go 物理提交两个切点；模型调用走三段式，派发后失联宁可中断并锁定该笔额度，也绝不自动重发未知付费请求。
- **2 分钟追问**：按时序画出“派发落库 → 租约失效/杀 JVM → 恢复对账 → 旧 worker 迟到 `completeModel`/`completeTool` 被栅栏拒绝”。

#### 防翻车红线与实现锚点
- **绝不说错**：这是特定提交切点下的架构不变量验证，**不等于**分布式系统全场景 `exactly-once`，也**不承诺**线上零重复或外部供应商端从未双扣；`CopilotCrashRecoveryIT` 杀子 JVM 并推进已死亡 worker 租约，模型端为本地可控替身而非真实扣费。
- **实现 / 证据锚点**（Commit 仅证明项目演进，面试按本人实际职责引用）：`5b5ce05`（`UNKNOWN_OCCUPIED` 守恒账本）、`4b2e3cc`（提交点故障矩阵）。

---

### 核心卡 03｜Go 执行故障域收缩与首派免全盘扫描（runlog 卡 3）

#### 简历直贴版
> 重构 Go 沙箱故障隔离粒度，由原先单工作区未确认容器即整节点停收改为 `|active ∪ uncertain|` 容量核算与工作区级风险槽隔离（`slots_linux.go`）；WSL2 跨版本同故障注入对照（并发上限 `4`，A 注入可归属未知）中，无关工作区 B 受理通过率由旧版 `645701b` 的 `0/4` 升至 HEAD `69fe8d8` 的 `4/4`，缺回执负对照两版均安全停收（`0/4`）；健康首派优先读 PG 租约 `hostEpoch`，单测 mock 断言 `inventoryFor` 为 `0` 次。

#### 核心问题与机制
- **痛点（分属两个独立演进点）**：
  1. 在 `645701b` 之前的更早版本中，健康首派测试会调用带分页的 `inventoryFor` 查询库存；`645701b` 已将首派改为复用 `executionHostEpoch`；
  2. 在 `645701b` 版本中，Go 沙箱一旦出现任一未确认执行仍将整节点置为 `blocked=true` 停收；`645701b` 对 HEAD `69fe8d8` 的风险槽 `0/4 → 4/4` 对比验证的是这一步的故障域收缩。
- **机制**：
  - 在可证实归属、节点健康且有余槽时，仅将未确认执行隔离在所属工作区风险槽中（占 1 槽），不阻塞无关工作区；证据丢失、写注册表故障或盘点失败等仍触发整节点停收（fail-closed）。
  - 健康首派经 `SandboxWorkspaceGateway.executionHostEpoch` 优先读取 PG 节点租约中最近探活的 `hostEpoch`（无路由表时回退直连 RPC）。

#### 跨版本实测对照表（WSL2 Linux，真实 `register/persist/finished/query`，见 [夹具](experiments/stage1/risk_linux_test.go.txt) · [旧版](experiments/stage1/risk-pre.txt) · [新版](experiments/stage1/risk-now.txt)）

| 基线版本 / 故障注入 | 注入后 `Capacity()` 已用/上限；`ready` | 故障工作区 A 被拒/尝试 | 无关工作区 B 注册/尝试；读回完成/尝试 |
|---|---|---:|---|
| 旧版 `645701b`（可归属未知） | `0/4`；`false`（整节点停收） | 4/4 | **0/4；0/4** |
| HEAD `69fe8d8`（可归属未知） | `1/4`；`true`（单槽隔离） | 4/4 | **4/4；4/4** |
| 两版负对照（缺回执、归属不明） | `0/4`、`1/4`；**均 `false`** | 均 4/4 | **均 0/4；0/4** |

- **配套验证**：WSL2 `internal/execution` 定向合计 `7` 个顶层 PASS（0 SKIP，[slots.txt](experiments/stage1/slots.txt)：含风险槽/未知 Create 对账 5 项，另含静默观察与终端空闲超时 2 项）；Java `SystemTaskAdmissionTest` 8/8 通过，健康首派 `inventoryFor` 为 `0` 次（mock 断言）。

#### 面试口述与追问要点
- **30 秒开场**：先讲爆炸半径问题，再用 `0/4 → 4/4` 正向对照 + `0/4` 缺回执负对照证明“能证实归属才局部隔离，无法证实仍 fail-closed 停收整节点”。
- **2 分钟追问**：拆解 `|active ∪ uncertain|` 去重口径、无容器 ID 的 `NotFound` 永不自动解锁直至迟到容器回收，以及为何仅健康首派可复用租约 `hostEpoch`。

#### 防翻车红线与实现锚点
- **绝不说错**：跨版本对照中 B 的终态由夹具注入并经真实注册表读回，**不是** 4 个真实 Docker 容器跑完；节点仍有并发总上限，证据丢失、盘点失败或写注册表故障仍整节点停收；`inventoryFor=0` 是健康首派 mock 断言，**不代表**故障恢复路径无需盘点。
- **实现 / 证据锚点**（Commit 仅证明项目演进，面试按本人实际职责引用）：`26adfba`（`active ∪ uncertain` 容量核算与工作区隔离）、`6f13abe`（双注册表丢失保留节点级停收路径）。

---

### 核心卡 04｜Go 沙箱 CAS 内容寻址存储内核（runlog 卡 4）

#### 简历直贴版
> 将 Go 沙箱工作区存储由全树重写升级为实例级 CAS Blob 池（`blobs/<sha256>` + 含 `manifest.json` 的 `stage-*` 目录原子 `rename` 至 `commit-*`）；WSL2 同 ext4 真实历史 worktree 对照（`de38cff` vs `5b3e32d`，16 个约 8 KiB 可变文件 + 2 固定文件 × 8 次提交 × 3 轮，GC 后逐相邻修订 diff 与末版读回一致）中，1/16 少量改动保留磁盘由 `2,093,056 B` 降至 `413,696 B`（约 `-80.2%`），`ApplyBatch` 中位耗时由 `41.591 ms` 降至 `8.998 ms`。

#### 核心问题与机制
- **痛点**：旧存储每次提交重写整棵 `commit-*/tree/` 目录，多修订保留时磁盘迅速膨胀且无变更保存也会重复落盘。
- **机制**：文件按 SHA-256 去重存入实例级 `blobs/`，仅将含 `manifest.json` 的 `stage-*` 目录原子 `rename` 到 `commit-*`；同时用基准测试量化回执历史线性增长代价，明确后续分片边界。

#### 真实历史 worktree 同盘 A/B 实测（WSL2 ext4，每格 24 次顺序 `ApplyBatch`，见 [夹具](experiments/stage1/cas_linux_test.go.txt) · [`de38cff`](experiments/stage1/cas-old.txt) · [`5b3e32d`](experiments/stage1/cas-new.txt)）

| 每次修改可变文件数（16 可变 + 2 固定） | 保留修订数 | `de38cff → 5b3e32d` 保留磁盘 B（inode 去重） | `de38cff → 5b3e32d` `ApplyBatch` 中位数 ms |
|---|---:|---:|---:|
| 0/16（同内容 UPDATE，不产生新修订） | 1 | `245,760 → 233,472` | `43.542 → 7.432` |
| **1/16（少量改动）** | **9** | **`2,093,056 → 413,696`**（约 `-80.2%`） | **`41.591 → 8.998`** |
| 16/16（全量改动） | 9 | `2,093,056 → 1,953,792` | `43.732 → 34.494` |

- **回执编码线性代价基线**（`BenchmarkManifestReceiptHistory`，WSL2 amd64，10x，[manifest.txt](experiments/stage1/manifest.txt)）：`1 / 100 / 5,000` 条回执分别为 `232 / 17,458 / 870,058 encoded-B`、`2,927 / 75,012 / 3,109,172 ns/op`（仅 JSON 编码，不含枚举或 `fsync`）。
- **正确性校验**：GC 前每次提交读回全部 16 个可变文件，GC 后逐相邻修订核对 diff 并读回末版，全部一致。

#### 面试口述与追问要点
- **30 秒开场**：讲清为何用本地 CAS Blob + `stage-* → commit-*` 目录原子 `rename` 替代整树拷贝（也不引入嵌入式 SQLite 避免双状态分裂），再报 1/16 改动的 `-80.2%` 保留磁盘数据。
- **2 分钟追问**：主动抛出现有代价——`manifest.json` 随回执历史线性增长（5,000 条编码 `3.1 ms`），并讲清楚 `ADR-0006` 不是 $O(1)$ 增量写入。

#### 防翻车红线与实现锚点
- **绝不说错**：保留磁盘按目录 inode 去重累加 `st_blocks × 512`，**不是**累计写 IO 量，也**不证明**零写 IO（`manifest.json` 与回执仍会写入）；延迟为先旧后新单机顺序 RPC、未控制 OS Page Cache，**不报告**并发吞吐、线上 P95 或普遍提速；写入越分散去重收益越小。
- **实现 / 证据锚点**（Commit 仅证明项目演进，面试按本人实际职责引用）：`5b3e32d`（本地 CAS Blob 池、细粒度锁与可选 S3 冻结归档）、`4b2e3cc`（修正 `ADR-0006` 非 $O(1)$ 声明与回执编码基准）。

---

### 核心卡 05｜Agent 可恢复上下文投影与真模型回读实证（runlog 卡 7）

#### 简历直贴版
> 设计可恢复微压缩上下文投影（`CopilotContextPlanner`），先对早期单元内合格且超 `512 B` 的只读结果折叠为保留 `call_id`/消息 ID 的可回读指针，再判是否触发自动摘要；确定性消融验证长轨迹累计输入降 `15.1%`（`70,305 → 59,685 B`）、短轨迹零扰动；真模型 `deepseek-flash` 两期独立强制回读对照中，ON 均真实触发 `read_evidence`（二期 `B4-on` 回读后 SHA256 精确匹配 `1/1`），且两期 ON 累计输入均高于同期 OFF，据此将其定位于“保上下文窗口上限”而非无条件降本。

#### 核心问题与机制
- **痛点**：长轨迹工具结果易撑爆上下文；粗暴截断会破坏 `tool_call` 配对或丢失关键只读证据。
- **机制**：先对早期完整单元内合格且超过 `512 B` 的可回读只读结果执行指针折叠（保留原 `call_id` 与消息 ID 供 `read_evidence` 按需回读，不折最近轮次与有副作用写操作），再评估 `automaticNeeded`。

#### 确定性消融 + 真模型两期独立实证（一期与二期工具 schema 口径不同，严格分列、不合并）

| 实验类型 | 对照组 | 调用轮次 / 回读 `read_evidence` | 累计输入（脚本为本地信封 B；真模型为供应商真实 `input_tokens`） | 关键观测 |
|---|---|---|---|---|
| 确定性规划消融（[replay.json](experiments/stage1/replay.json)） | 短轨迹 OFF → ON<br>长轨迹 OFF → ON | 2 次投影<br>5 次投影 | `21,243 → 21,243 B`（估 `7,214 → 7,214`）<br>`70,305 → 59,685 B`（估 `23,360 → 19,784`） | 短轨迹零扰动；无需回读的长轨迹输入字节降 ~15.1% |
| Wave 4 一期 `deepseek-flash`（13 工具规划，[stage2/live/](experiments/stage2/live/)） | `B1 ON` / `B4 ON`<br>`B2 OFF` / `B3 OFF` | **6 轮 / 1 次**<br>**5 轮 / 0 次** | **21,634 / 21,649**（PG 估 `22,468 / 22,485`）<br>**18,897 / 18,865**（PG 估 `19,711 / 19,667`） | 中间轮折叠生效（如 B1 Turn 3 `3,437` vs B2 `3,898`），ON 组均值高约 `+14.6%`；因判题 `exit 2` 内容**不可判定** |
| Wave 4 二期 `deepseek-flash`（4 工具出站，[stage3-wave4v2/live/](experiments/stage3-wave4v2/live/)） | `B1 ON` / `B4 ON`<br>`B2 OFF` / `B3 OFF` | **7 轮 / 1 次**；**6 轮 / 1 次**<br>**5 轮 / 0 次**；**5 轮 / 0 次** | **16,578 / 13,786**<br>**12,364 / 12,288** | 4 次 `judgeExit=0` 均有效：`B1 ON` `0/1`（含 `edit INVALID_ARGUMENTS`）、`B2 OFF` `1/1`、`B3 OFF` `1/1`、`B4 ON` **`1/1` 精确匹配**；ON 累计输入高于同期 OFF |

- **本小样本动态估算观测**（见一期 [B1-on.json](experiments/stage2/live/B1-on.json)）：`B1 ON` 首轮冷启动本地估算 `3,948` vs 真实 `2,836`；接入首轮 usage 后，Turn 2~6 估算与真实 `input_tokens` 较为接近（如 Turn 3 `3,419` vs `3,437`、Turn 4 `3,580` vs `3,639`、Turn 6 `3,904` vs `3,862`）。**仅作本小样本单次观测，不外推为普遍校准精度。**

#### 面试口述与追问要点
- **30 秒开场**：微压缩不是“开了就省钱”的银弹——不回读的长轨迹离线消融降了 `15.1%`，但一旦真实任务需要早期细节（如二期 `B4-on`），模型虽能经 `read_evidence` 恢复并通过 `1/1` SHA256 校验，两期各自的 ON 样本均观测到额外回读且累计输入高于同期 OFF（各调用路径不完全相同，未单独量化回读贡献）。
- **2 分钟追问**：说明如何保留 `call_id` 协议完整性、为何不折写操作，以及动态校准系数 `0.5~3.0` 夹限的作用。

#### 防翻车红线与实现锚点
- **绝不说错**：两期各自的 ON 样本均观测到额外回读且累计输入高于同一期 OFF，**各调用路径不完全相同，未单独量化回读贡献**（不把共现当已分离因果）；**“可恢复原文”不等于“当前模型视图无损”**；`0.5~3.0` 是夹限非精度；二期 `B1 ON` `0/1` 仅说明字节不等且含 `edit INVALID_ARGUMENTS`，**不归因于微压缩**，不外推正确率、质量因果或账单节省，也不追认一期不可判定结果。
- **实现 / 证据锚点**（Commit 仅证明项目演进，面试按本人实际职责引用）：`dd2abf2`（`pairedMicro` 配对消融与全族回放口径）。

---

### 核心卡 06｜Agent 工具读前写正确性（runlog 卡 8）

#### 简历直贴版
> 现行 `write` / `edit` 工具不要求模型手填修订号，由服务端统一维护任务级 `planningRevision` 与 `V72` 文件级 `path + contentSha256` 读前写基线；隔离 PG17 受控两路径对照验证：仅改无关文件 A 时未变文件 B 额外模型重读为 `0` 且审批写入成功；外部真实改写 B 时，即便已知最新全局修订，旧摘要仍严格返回 `CONFLICT`（`0` 提案、`0` 覆盖）。

#### 核心问题与机制
- **痛点**：按全局 `revision` 失效会导致改文件 A 后被迫重读未变文件 B；若放松校验又会在外部修改 B 时发生静默覆盖。
- **机制**：服务端下沉 `planningRevision` 与 `V72` 文件级 `path + contentSha256` 观察基线，将“允许无关文件免重读”与“严格拦截过期文件写”解耦。

#### 两路径可控对照表（`CopilotPersistenceIT#writeWithFileEvidenceAfterAnotherRevision` 参数化 `2/2` PASS，同命令合跑 `StorageCapacityServiceTest` `6/6` 合计 `8/8` PASS、0 SKIP，见 [paired-final.txt](experiments/stage1/paired-final.txt)）

| 路径场景 | 前置状态 | 额外模型重读 B 次数 | 工具结果与落地状态 |
|---|---|---:|---|
| ① 仅修改无关文件 A | 读 A/B → 推进修订 → 重读 A（`planningRevision=2`）→ 直接 `write B` | **0** | 审批后应用 `1` 次，临时文件内容等于提议 |
| ② 外部真实改写文件 B | 同上前置条件（已知全局修订 2，但持有 B 的旧 `contentSha256`） | **0** | 工具严格返回 **`CONFLICT`**，`0` 提案、`0` 应用，B 外部内容未变 |

#### 面试口述与追问要点
- **30 秒开场**：把并发写校验拆成两层——服务端管全局 `planningRevision` 与文件级 `contentSha256` 观察基线，既不让模型手填易错版本号，又能区分“无关文件变更”与“目标文件真冲突”。
- **2 分钟追问**：说明工作区级修订递增规则（零变更不递增），并分别对比 IDE 的 `editorBuffer`（前端编辑器草稿防伪冲突）与服务端 `path + contentSha256`（Agent 写入基线）的职责边界；本 PG 对照仅验证后者，不含浏览器或前端路径。

#### 防翻车红线与实现锚点
- **绝不说错**：必须区分**“模型额外重读 B”**（0 次）与**“服务端核验读”**；文件级 baseline **不是分布式锁**，不声称所有并发写绝对无冲突；该测试工作区为本地替身，**不是**线上冲突率或 Go 文件写全链路，也不拿合成用例冒充自然任务成功率。
- **实现 / 证据锚点**（Commit 仅证明项目演进，面试按本人实际职责引用）：`cd1e30f`（`V72` 文件级 `path + contentSha256` 读前写基线）。

---

## 三、Wave 4 真实公网模型（`deepseek-flash`）两期全貌与面试答法

> **实验纪律**：两期均事前登记、零重采替换；密钥仅用于指定供应商的 HTTPS 鉴权头，不进入模型上下文、日志、归档或明文数据库，隐藏测试与参考解答绝不进入模型。因二期收窄了出站工具 schema，**两期严格分列、绝不合并统计**。

### 1. 两期配置、规模与合规总览

| 维度 | Wave 4 一期（原样保留） | Wave 4 二期（夹具修复后独立登记） |
|---|---|---|
| 登记与目录 | [wave4-registration.md](experiments/stage2/wave4-registration.md) · [stage2/live/](experiments/stage2/live/) | [wave4v2-registration.md](experiments/stage3-wave4v2/wave4v2-registration.md) · [stage3-wave4v2/live/](experiments/stage3-wave4v2/live/) |
| 公开题包输入 | `problems/sliding-window-rate-limiter/1.0.0`（初始 6 文件汇总 SHA256 `c354e23d...`） | 同左（一期 `stage2/` 文件前后清单 SHA 完全一致） |
| 认证预检（`/models`） | 初次旧进程变量 `401`（`250 ms`，[preflight](experiments/stage2/provider-preflight.json)）保留；刷新 Windows User 变量后 `200`（`218 ms`，含 `deepseek-flash`，[preflight-user](experiments/stage2/provider-preflight-user.json)） | 刷新 Windows User 变量直检 `200`（`204 ms`，[preflight](experiments/stage3-wave4v2/provider-preflight.json)） |
| 工具 schema 与估算口径 | `CopilotToolCatalog` 声明 `14` 工具，`schemas("MAIN")` 过滤 `propose_changes` 后 PG 规划实际 `13` 工具 | 同左（`plannerTools=13`）；测试夹具将出站收窄为 `4` 工具（`wireTools=["read","edit","write","read_evidence"]`）。`wire估I` = 对 4 工具实际出站请求的未校准本地估算；`PG估I` = 对 13 工具规划请求的估算（后续可按 usage 校准），两者分列不混同 |
| 6 轮推理与 SDK `input / output / total tokens` | **24 次推理**，SDK `input / output / total` = `86,745 / 2,554 / 89,299 tokens`（不含 2 次目录 GET，非账单） | **25 次推理**，SDK `input / output / total` = `58,104 / 2,631 / 60,735 tokens`（不含目录 GET，非账单） |
| 隐私与密钥扫描 | `dbLeak=false / artifactLeak=false`（[privacy.json](experiments/stage2/live/privacy.json)） | `dbLeak=false / artifactLeak=false`（[privacy.json](experiments/stage3-wave4v2/live/privacy.json) · [archive-audit.txt](experiments/stage3-wave4v2/archive-audit.txt)） |

### 2. 两期 4A / 4B 结果分列

| 任务 | Wave 4 一期结果 | Wave 4 二期结果 |
|---|---|---|
| **4A（2 轮，公开 base 9/9 闭环）** | **未取得闭环**：`A1`/`A2` 首响应（SDK `input 2,850`）被工具白名单拦截为 `MODEL_INVALID_RESPONSE`（0 工具、`rev0`、原模板 `base 2/9`），当时未记具体工具名或路径；PG 记 `UNKNOWN_OCCUPIED`、turn token `null`（不填 `0`）。 | **仍未取得闭环**：收窄 4 工具后两轮首响应调用 `read` 但触发 `rejectedKind=path_not_allowed`（精确路径未存，不推断），0 工具、`rev0`、原模板 `base 2/9`；SDK `input / output / total tokens` 为 `1,544 / 89 / 1,633` 与 `1,544 / 93 / 1,637`，PG 各记 `1` 笔 `UNKNOWN_OCCUPIED`。 |
| **4B（4 轮，`ON/OFF/OFF/ON` 强制回读）** | 4 轮均提交 `rev1`，ON 各回读 `1` 次（输入 `21,634 / 21,649`）、OFF 各 `0` 次（`18,897 / 18,865`）。因 Windows `ProcessBuilder` 传 `sh -c` 引号缺陷，判题容器 4 次 `exit 2`（离线控制实验复现并改直接 `sha256sum` 通过，[judge-control.txt](experiments/stage2/judge-control.txt)），原内容未留存，4 项正确性**不可判定**。 | 无网络、只读 Alpine 容器执行 `sha256sum` 计算实测摘要，由宿主测试夹具与期望摘要 `857b0dc6...` 比对，4 次 **`judgeExit=0` 全部有效**：`B1 ON` `0/1`（`2a20eab2...`，含 `edit INVALID_ARGUMENTS`，输入 `16,578`）、`B2 OFF` `1/1`（`12,364`）、`B3 OFF` `1/1`（`12,288`）、`B4 ON` `1/1`（`13,786`）；回读 `1/0/0/1`，无宽度 `>1` 并读窗口。 |

### 3. 面试官问“跑过真实模型吗？”的 60 秒答法
> “跑过两期独立事前登记的 `deepseek-flash` 受控实验（一期 24 次、二期 25 次真实推理，全程隔离账号/工作区并通过 DB 与产物零密钥泄露扫描），但我不把不完美的实验包装成解题成功：
> 1. **4A 公开限流器闭环两期都未跑通**——一期暴露 13 个工具 schema 且首响应被白名单拦截，具体工具名与路径当时未记；二期收窄为 4 工具后才精确定位到 `read + path_not_allowed`，两期均停在初始模板 `2/9`。这说明白名单路径与暴露工具说明必须完全对齐，后续另登记实验验证；
> 2. **4B 强制回读实验在二期拿到了干净判定**——一期先定位并修复了 Windows `sh -c` 判题容器引号 bug，二期 4 次直接 `sha256sum` 全部 `judgeExit=0`，`B4-on` 经折叠与 `read_evidence` 恢复后实现了 `1/1` 字节级精确匹配，但两期 ON 均观测到额外回读且累计输入高于同期 OFF，直接印证了微压缩适合守窗口上限而非无条件省钱。”

---

## 四、按 JD 换入的备选证据池

### 备选 A｜控制面异步受理与存储准入
> 适用岗位：高并发 Web / 控制面稳定性 JD

- **已实跑证据**：
  - `ControlPlaneAcceptanceTest` `2/2`：显式预热后的 `end` 与未单独预热的 `stop` 服务受理均 `<200 ms`，Go 替身设 3s 阻塞下 `end` 调 Go `0` 次。
  - 独立混合 `stop` 两段实测（[stop.txt](experiments/stage1/stop.txt)）：真 PG 受理 `89.712 ms`（容器仍在跑），显式驱动协调器经替身网关 `docker rm -f` 至 PG `quiescent` 用 `282.579 ms`（总 `531.519 ms` 含中间查验）。
  - `StorageCapacityServiceTest` `6/6`：`admit` 缓存健康 `0` 次 measure、缺失 `1` 次；`admitHeavy` 在缓存健康这条成功路径仍调用 `measureStorage` `1` 次。
- **面试边界**：`<200 ms` 是服务层断言非 HTTP P95；混合 `stop` 是单次夹具观测，非调度分布或 Go 真实清理耗时；配额源码方法名为 `admit / admitHeavy`（非 `admitLight`），缓存缺失或超额回收路径均可能再次触发实测。

### 备选 B｜容器沙箱安全隔离与真题包自检
> 适用岗位：云沙箱 / 评测平台 / 安全隔离 JD

- **已实跑证据**：
  - `node scripts/test-execution.mjs`（exit `0`，`114s`，[execution.txt](experiments/stage2/execution.txt)）：`63` 个顶层 PASS、`0` FAIL、`1` SKIP（`TestExecutionCrashWorker` 子进程入口夹具）。
  - `node scripts/validate-problem.mjs problems/sliding-window-rate-limiter/1.0.0 ...`（exit `0`，`46s`，[validation.txt](experiments/stage2/validation.txt)）：`base` 模板 7/9 预期失败、参考 9/9 通过；`challenge` 模板 12/14 预期失败、参考 14/14 通过；isolation / log-overflow / deadline `137` 均通过。
- **面试边界**：仅选单项已验证安全/隔离属性陈述；**绝不把** `63 PASS + 并发闸门数 + 题包通过数` 相加当作安全性证明或系统吞吐；题包自检**不是**模型解题成绩。

### 备选 C｜独立机制追问小卡
> 适用岗位：面试深挖加分项
- **`Runner.observe` 去写放大**（[slots.txt](experiments/stage1/slots.txt)）：`TestQuietObservationsDoNotPollDockerOrRewriteResults` 的 command/pty 分支静默期假 daemon 请求均仅 `1` 次、版本保持 `1`，新增输出后递增为 `2`。
- **`Steer` 纠偏**（[java.txt](experiments/stage1/java.txt)）：旧审批失效且不写，先配对未启动工具再重规划。
- **4 轮 A/B 空转拦截**（[java.txt](experiments/stage1/java.txt)）：两种参数交替在第 `5` 次调用后触发 `NO_PROGRESS`，剩余额度 `7`（注意：“4 项签名窗口”不等于第 4 次调用立即停止）。

---

## 五、全量原始证据与门禁溯源索引

- **总实验记录**：[docs/experiments/interview-evidence-runlog.md](experiments/interview-evidence-runlog.md)
- **Stage 1（Wave 1 + Wave 2）**：
  - 确定性回放与规划消融：[replay.json](experiments/stage1/replay.json) · [java.txt](experiments/stage1/java.txt)
  - 读前写两路径对照：[paired-final.txt](experiments/stage1/paired-final.txt)（含早期夹具错误自查 [paired.txt](experiments/stage1/paired.txt)）
  - Go 风险槽跨版本对照：[risk_linux_test.go.txt](experiments/stage1/risk_linux_test.go.txt) · [risk-pre.txt](experiments/stage1/risk-pre.txt) · [risk-now.txt](experiments/stage1/risk-now.txt) · [slots.txt](experiments/stage1/slots.txt)
  - Go CAS 真实 worktree A/B：[cas_linux_test.go.txt](experiments/stage1/cas_linux_test.go.txt) · [cas-old.txt](experiments/stage1/cas-old.txt) · [cas-new.txt](experiments/stage1/cas-new.txt) · [manifest.txt](experiments/stage1/manifest.txt)
  - 控制面两段 `stop`：[stop.txt](experiments/stage1/stop.txt)
- **Stage 2（Wave 3 + Wave 4 一期）**：
  - Tier 1 崩溃恢复与隔离：[wave3-status.txt](experiments/stage2/wave3-status.txt) · [copilot-recovery.txt](experiments/stage2/copilot-recovery.txt) · [workspace-recovery.txt](experiments/stage2/workspace-recovery.txt) · [execution.txt](experiments/stage2/execution.txt) · [validation.txt](experiments/stage2/validation.txt)
  - 真模型一期登记、预检与 6 轮实跑：[wave4-registration.md](experiments/stage2/wave4-registration.md) · [provider-preflight.json](experiments/stage2/provider-preflight.json) · [provider-preflight-user.json](experiments/stage2/provider-preflight-user.json) · [stage2/live/](experiments/stage2/live/) · [judge-control.txt](experiments/stage2/judge-control.txt) · [privacy.json](experiments/stage2/live/privacy.json)
- **Stage 3（Wave 4 二期，独立登记）**：
  - 登记、预检、6 轮实跑与隐私审计：[wave4v2-registration.md](experiments/stage3-wave4v2/wave4v2-registration.md) · [provider-preflight.json](experiments/stage3-wave4v2/provider-preflight.json) · [stage3-wave4v2/live/](experiments/stage3-wave4v2/live/) · [privacy.json](experiments/stage3-wave4v2/live/privacy.json) · [archive-audit.txt](experiments/stage3-wave4v2/archive-audit.txt)
- **最终门禁收口**：[stage3-wave4v2/quick-final.txt](experiments/stage3-wave4v2/quick-final.txt)（`CODECRAFT_QUICK_TIMEOUT_SECONDS=180 node scripts/verify.mjs --quick`，exit `0`，`56.98s`，Java 573 项含 2 项缺 PG 条件跳过；一期收口存档见 [stage2/quick-final.txt](experiments/stage2/quick-final.txt)，`67.22s`）。
