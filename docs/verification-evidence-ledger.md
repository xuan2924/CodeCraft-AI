# 验证证据台账与诚实边界

本台账严格按 **运行环境真实度** 分三层记录本仓库的可复现证据，并将真实公网模型实验单独分列，避免把替身/脚本测试混说为公网大模型或真容器实测。

> **当前统一实跑口径（2026-11-22，生产代码基线 `69fe8d8`）**：已清理早期过时的旧字节与旧耗时口径。全量原始实跑明细见 [面试证据原始实验台账](experiments/interview-evidence-runlog.md)；面向简历与面试的多选卡片见 [后端 / Agent 面试简历证据菜单](interview-backend-agent-evidence.md)。

---

## 证据层级总览

| 证据层级 | 真实组件 | 替身 / 不覆盖范围 | 核心入口命令 |
|---|---|---|---|
| **Tier 1：真 Docker 端到端** | Linux Docker 引擎、PostgreSQL 17、Go 沙箱、Java 主服务、Seccomp/Cgroups（及归档 Playwright 浏览器烟雾） | 常规套件无外部公网模型；Wave 4 真模型实验见第四节独立单列 | `test-execution.mjs`、`validate-problem.mjs`、`test-tracer.mjs` |
| **Tier 2：隔离真 PG + 脚本化驱动 / WSL2 Linux** | 真实 PostgreSQL 17、Flyway 全量迁移、Copilot 状态机与持久夹具；WSL2 Linux ext4 上链接生产包的 Go 测试二进制（非生产 Go daemon） | `ModelCallDriver` 与部分 Engine/文件读取为确定性脚本或局部替身，不含公网 LLM 延迟与 HTTP 全过滤链 | 配置 `COPILOT_IT_JDBC_URL` 运行 `CopilotReplayEvalTest`、`CopilotPersistenceIT` 等；WSL2 执行 Go 测试二进制 |
| **独立单列：Wave 4 真模型实验** | 真实公网供应商（`deepseek-flash`）、真实 PG17、真实 Linux Go 存储、受限工具夹具 | 豁免测试内 `requireValid` 探针，**非全功能 E2E**；一期与二期工具口径不同、不合并 | `INTERVIEW_OUT_REL=<新登记目录> node scripts/test-tracer.mjs --workspace --boundary-only --copilot-tests --interview-live`（须指向新目录，不覆盖原样本） |
| **Tier 3：快速门禁 / 前端单测 / 静态契约** | Java Checkstyle 与单测/架构规则、Go 宿主单测与 Linux `go vet`、Vitest/JSDOM、Playwright Chromium IndexedDB 集成、Node 静态契约 | 默认 `verify.mjs --quick` 不连接外部 PG/Docker（Windows 下跳过 `*_linux_test.go` 及 2 项缺 PG 条件的 Java 用例：`CopilotReplayEvalTest`、`PublicationConcurrencyTest`）；`PYTHON_PYTEST` 无运行容器 | `CODECRAFT_QUICK_TIMEOUT_SECONDS=180 node scripts/verify.mjs --quick` |

---

## 一、提交切点与跨端机制实证

下表记录关键提交切点的验证对应关系（**非生产故障率统计**），严格区分 **本轮 `69fe8d8` 复跑** 与 **历史归档（基线 `c090b00` + 票 08 验证变更，归档提交 `4b2e3cc`）**：

| 切点 | 基线来源 | 自动化用例与实测边界 |
|---|---|---|
| **① PG 意图提交与暂缓** | 历史归档（`c090b00` + 票 08，`4b2e3cc`）+ 本轮 `69fe8d8` | `OutboxPersistenceIT` 含事务回滚/提交夹具；历史归档实跑 `OutboxTest` 与 `SystemTaskAdmissionTest` 七次暂缓及到期本地终止；本轮复跑 `SystemTaskAdmissionTest` 8/8，健康首派 `inventoryFor` 调用 `0` 次（mock 断言）。 |
| **② CAS 发布、去重与丢回执** | 本轮 `69fe8d8` + 历史归档（`4b2e3cc`） | 本轮 WSL2 ext4 用真实历史 worktree（`de38cff` vs `5b3e32d`）实测 16 个约 8 KiB 可变文件（+2 固定）× 8 次 `ApplyBatch` × 3 轮：0% 同内容不产生新修订；1/16 少量改动保留磁盘 `2,093,056 → 413,696 B`、`ApplyBatch` 中位 `41.591 → 8.998 ms`（GC 前每次读回 16 可变文件，GC 后逐相邻修订核对 diff 并读回末版一致；按 inode 计量，非累计写 IO）。丢回执重启恢复归档于 `4b2e3cc` 的 WSL `TestMutationProcessFailureRecovery` / `TestMutationReceiptSurvivesLostResponseAndRestart`。 |
| **③ 关门与迟到写** | 历史归档（`c090b00` + 票 08，`4b2e3cc`） | WSL `TestClosedGateFencesDelayedMutationAndStaleOpen`：拒绝旧 epoch 写入。 |
| **④ Create 未知与工作区隔离** | 本轮 `69fe8d8` | WSL2 `internal/execution` 定向 7 个顶层 PASS（0 SKIP，含风险槽/未知 Create 对账 5 项，另含静默观察与终端空闲超时 2 项）；跨版本 `645701b` vs `69fe8d8` 同故障注入（并发上限 4，A 注入可归属未知），无关工作区 B 受理通过由 `0/4` 升至 `4/4`，A 均 `4/4` 被拒，缺回执负对照两版均 `0/4` 停收（终态由夹具注入，非真容器跑完）。 |
| **⑤ Start 未知与退出清理** | 历史归档（`c090b00` + 票 08，`4b2e3cc`） | `TestRestrictedExecutionFencesDelayedStartAfterLostResponse`、`TestRegistryRecoveryRetriesCopyCleanupWithoutChangingTerminalOutcome`、`TestRegistryRecoveryPreservesEarlierTerminalOrTimeoutWhenStopped`（该次 WSL 轻量跑中涉及真 Docker 的子用例为 SKIP，真 Docker 执行以本轮 Tier 1 `test-execution.mjs` 为准）。 |
| **⑥ 模型派发后租约过期与迟到回写** | 本轮 `69fe8d8` | 隔离 PG17 复跑 `expiredDispatchedRequestIsInterruptedWithoutAnotherPaidCall` PASS：推进时钟 `+130s`，状态收敛 `INTERRUPTED / MODEL_RESULT_UNKNOWN`，保留 `1` 笔未知占用，原 worker 迟到 `completeModel` / `completeTool` 均返回 `false`，恢复后再次调度（`runner.run`）额外派发 `0` 次。 |
| **⑦ 副本 ENOSPC** | 历史归档（`c090b00` + 票 08，`4b2e3cc`） | WSL `TestCopyReceiptENOSPCLeavesNoPublishedOrStagedInput`：临时目录注入回执写入 ENOSPC，不发布副本、无暂存残留、原 manifest 字节未变；非真实满盘压测。 |

### 配套专项基准与控制面观测

| 专项项 | 基线来源 | 实测结果与边界 |
|---|---|---|
| **控制面异步受理** | 本轮 `69fe8d8` | `ControlPlaneAcceptanceTest` `2/2`：显式预热后的 `end` 与未单独预热的 `stop` 服务受理均 `<200 ms`，`end` 不触及设 3s 阻塞的 Go 替身（非 HTTP P95）。独立混合 `stop` 两段实测：真 PG 受理 `89.712 ms`、驱动协调器经替身网关移除独占容器至 PG `quiescent` 用 `282.579 ms`（总 `531.519 ms` 含中间查询）。 |
| **存储准入冷热分流** | 本轮 `69fe8d8` | `StorageCapacityServiceTest` `6/6`：`admit` 缓存健康 `0` 次实测、缺失 `1` 次；`admitHeavy` 在缓存健康这条成功路径仍调用 `measureStorage` `1` 次（超额回收后可再测）。 |
| **manifest 回执编码** | 本轮 `69fe8d8`（WSL2 amd64，10x） | `BenchmarkManifestReceiptHistory`：`1 / 100 / 5,000` 条回执分别为 `232 / 17,458 / 870,058 encoded-B`、`2,927 / 75,012 / 3,109,172 ns/op`（**仅 JSON 编码**，不含枚举或 `fsync`）。 |
| **PG17 配额查询计划** | 历史归档（`c090b00` + 票 08，`4b2e3cc`） | 新迁移空库预置 1 行配额，`EXPLAIN (ANALYZE, BUFFERS)`：`LockRows` 3 shared hits（`0.015 ms`），`databaseBytes` 的 `Append` 17 行 34 shared hits（`0.814 ms`，规划 `3.661 ms`）；无并发竞争，不代表大演练锁等待。 |

---

## 二、Tier 1：真实 Docker 端到端实证

| 验证项 | 来源与耗时 | 核心结果与边界 |
|---|---|---|
| **Copilot 跨端崩溃恢复**<br>`node scripts/test-tracer.mjs --workspace --boundary-only --copilot-recovery` | 本轮 `69fe8d8`<br>exit `0` / 外层 `232s`（IT `110.4s`） | [`CopilotCrashRecoveryIT`](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotCrashRecoveryIT.java) `1/1` PASS（0 SKIP/FAIL）。验证 Go 已提交但 Java 落业务回执前/后崩溃不重放、流式中断后原 `fixture-stream` 仅调用 `1` 次、Java+Go 双重启后原 `execution` 对账收敛 `STOPPED` 且 `starts` 仅 `1` 条；模型端为本地可控替身，不代表真实未知扣费。 |
| **工作区硬崩溃恢复**<br>`node scripts/test-tracer.mjs --workspace --boundary-only --workspace-recovery-only` | 本轮 `69fe8d8`<br>exit `0` / 外层 `176s`（IT `64.67s`） | [`WorkspaceCrashRecoveryIT`](../backend/server/src/test/java/ai/codecraft/modules/workspace/WorkspaceCrashRecoveryIT.java) `1/1` PASS（0 SKIP/FAIL）。两次硬崩溃均校验子 JVM exit `137`，恢复原 `ApplyBatch` 修订 `1` 与原 `StartTest` 执行且无重派。两套恢复夹具通过 [`RecoveryChildRuntime.java`](../backend/server/src/test/java/ai/codecraft/testfixture/RecoveryChildRuntime.java) 暂存 classpath 并等待 PG `sandbox_node` 探活租约。 |
| **Go 沙箱安全与执行全套**<br>`node scripts/test-execution.mjs` | 本轮 `69fe8d8`<br>exit `0` / `114s` | **63 个顶层 PASS**、`0` FAIL、`1` SKIP（`TestExecutionCrashWorker` 子进程入口夹具，未计为 PASS）。覆盖 `NetworkMode: "none"`、只读根、`CapDrop: ALL`、Seccomp、资源与日志 1 MiB 截断、超时强杀 `137`、Egress 防 SSRF 代理及孤儿清理；不以通过数推导安全保证或吞吐。 |
| **多文件题包双阶段自检**<br>`node scripts/validate-problem.mjs problems/sliding-window-rate-limiter/1.0.0 ...` | 本轮 `69fe8d8`<br>exit `0` / `46s` | `base` 初始模板预期失败 `7/9`、参考解答 `9/9` 通过；`challenge` 初始模板预期失败 `12/14`、参考解答 `14/14` 通过；0 error/skip，isolation / log-overflow / deadline `137` 均符合预期。属于题包自检，**不是**模型解题成绩。 |
| **Playwright 浏览器烟雾与认证边界** | 历史归档（本轮未重跑） | `--smoke --identity --workspace` exit `0`（`3 passed / 18.6s`）；`--identity --boundary-only` exit `0`，[`IdentityIT`](../backend/server/src/test/java/ai/codecraft/modules/identity/IdentityIT.java) `22/22` PASS（`70.55s`）。 |

---

## 三、Tier 2：确定性任务族回放与读前写对照（本轮 `69fe8d8`，脚本驱动）

隔离 PG17 + 脚本化 `ModelCallDriver`（0 外部付费调用，见 [CopilotReplayEvalTest.java](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotReplayEvalTest.java) 与 [replay.json](experiments/stage1/replay.json)）。字节为本地请求信封与持久响应，**不是** HTTP 流量，估算 Token **不是**账单：

| 回放场景 | 读窗口 / 峰值并发 | 模型调用 / 工具步 | 末次父消息 B | 全族累计请求 / 响应 B | 估算 Token | 用量未知 / 总调用 |
|---|---:|---:|---:|---:|---:|---:|
| A 串行读（`A_serial`） | 4 / 1 | 5 / 4 | 21,947 | 98,285 / 654 | 32,164 | 5/5 |
| A 并行读（`A_parallel`） | 1 / 4 | 2 / 4 | 21,779 | 39,054 / 489 | 12,898 | 2/2 |
| B 主任务（`B_main`） | 3 / 1 | 4 / 3 | 16,948 | 68,538 / 509 | 22,619 | 4/4 |
| B Explore（`B_explore`） | — | 8 / 6 | 4,005 | 77,977 / 1,215 | 26,537 | 8/8 |

- **预算与墙钟**：四族均预算守恒、预算内完成 `4/4`；本轮单次墙钟 `A_serial=1,954 ms`、`A_parallel=942 ms`（读替身固定 `80 ms`，不含公网延迟；批次由脚本指定，非模型规划效果）。
- **Explore 局部偏差**：末次父消息由 `16,948 B` 降至 `4,005 B`，但全族累计请求反增 `+9,439 B`、模型调用由 `4` 增至 `8`。
- **Micro-Compaction 配对消融**（`CopilotContextPlannerTest#pairedMicro`）：长轨迹 5 次投影关/开累计输入 `70,305 / 59,685 B`（估算 Token `23,360 / 19,784`）；短轨迹 2 次投影均为 `21,243 B`（估算 `7,214`）；仅比较同一历史规划输出，非公网模型质量实验。
- **读前写两路径对照**（`CopilotPersistenceIT#writeWithFileEvidenceAfterAnotherRevision` 参数化 `2/2` PASS，与 `StorageCapacityServiceTest` `6/6` 同命令合计 `8/8` PASS）：读 A/B 后推进修订并重读 A、直接 `write B`：① 只改 A 时未变 B 额外模型重读 `0` 次且审批应用 `1` 次；② 外部真改 B 时旧摘要触发 `CONFLICT`、`0` 提案、`0` 覆盖。
- **恢复与防护观测**：`askRounds = 3`、`revisedWritesApplied = 1`、`recoveredRevisionConflicts = 0`、`steerInterruptions = 1`；A/B 交替空转在第 `5` 次调用后触发 `NO_PROGRESS`（剩余额度 `7`）。

---

## 四、独立单列：Wave 4 真实公网模型记录（真实供应商 / 真实存储 / 受限工具夹具，非全功能 E2E）

使用真实供应商（`deepseek-flash`）、真实 PG17、真实 Linux Go 存储与受限工具夹具（豁免测试内 `requireValid` 探针，**不叫全功能 E2E**）。一期与二期分别独立事前登记、工具口径不同，**严格分列、不合并样本**：

| 维度 | Wave 4 一期（原样保留） | Wave 4 二期（夹具修复后独立登记） |
|---|---|---|
| **台账与登记** | [台账 Wave 4](experiments/interview-evidence-runlog.md#wave-4登记与认证) · [事前登记](experiments/stage2/wave4-registration.md) · [stage2/live/](experiments/stage2/live/) | [台账 Wave 4 二期](experiments/interview-evidence-runlog.md#wave-4-二期夹具修复后独立登记) · [二期登记](experiments/stage3-wave4v2/wave4v2-registration.md) · [stage3-wave4v2/live/](experiments/stage3-wave4v2/live/) |
| **规模与 SDK `input / output / total tokens`** | 6 轮 **24 次推理**，SDK `input / output / total` = `86,745 / 2,554 / 89,299 tokens`（不含 2 次 `/models` GET，非账单） | `GET /models` `200`（`204 ms`），6 轮 **25 次推理**，SDK `input / output / total` = `58,104 / 2,631 / 60,735 tokens`（不含目录 GET，非账单） |
| **工具 schema 与估算口径** | 生产目录 14 工具声明，`MAIN` 过滤 `propose_changes` 后 PG 规划实际 `13` schema | `plannerTools=13`，测试夹具将出站收窄为 `4` 工具（`read/edit/write/read_evidence`）；`wire估I` 为 4 工具实际出站未校准估算，`PG估I` 为 13 工具规划估算（后续可按 usage 校准） |
| **隐私与密钥审计** | 独占 DB 内存 dump 与归档扫描无泄露（`dbLeak=false / artifactLeak=false`） | 独占 DB 逻辑 dump 与归档扫描无泄露（`dbLeak=false / artifactLeak=false`） |
| **4A（2 轮，限流器公开 base）** | 两轮首响应遭工具白名单拦截 `MODEL_INVALID_RESPONSE`（0 工具、`rev0`、原模板 2/9），PG 记 `UNKNOWN_OCCUPIED`、turn token `null`，**未取得解题闭环**。 | 两轮首响应调用 `read` 触发 `rejectedKind=path_not_allowed`（精确路径未存，不推断），0 工具、`rev0`、原模板 `base 2/9`，PG 各记 1 笔 `UNKNOWN_OCCUPIED`，**仍未取得公开 base 9/9 解题闭环**。 |
| **4B（4 轮，`ON/OFF/OFF/ON`）** | `ON` 真实 `input_tokens` `21,634 / 21,649`、回读各 `1`；`OFF` `18,897 / 18,865`、各 `0`；均提交 `rev1`。Windows `sh -c` 引号缺陷致判题四次 `exit 2`（离线改 `sha256sum` 通过，原内容未留存），4 项正确性**不可判定**（不计答错、未重采）。 | 直接 `sha256sum` 判题四次 `judgeExit=0` 全部有效，按 `B1-on / B2-off / B3-off / B4-on`：摘要判定 **`0/1`、`1/1`、`1/1`、`1/1`**（期望 `857b0dc6...`，`B1-on` 实测 `2a20eab2...` 且含 `edit INVALID_ARGUMENTS`），回读 `1 / 0 / 0 / 1`，无宽度 `>1` 并读窗口，真实 `input_tokens` `16,578 / 12,364 / 12,288 / 13,786`。小样本不外推解题率、压缩质量因果或账单节省，**不追认一期不可判定结果**。 |

---

## 五、Tier 3：快速门禁、持久化全套与前端验证

### 1. 快速收口门禁（本轮 `69fe8d8` 二期后复跑）
- 命令：`CODECRAFT_QUICK_TIMEOUT_SECONDS=180 node scripts/verify.mjs --quick`
- 结果：退出码 `0`，耗时 **`56.98s`**（超 30s 软目标但在 180s 门限内；详见 [stage3-wave4v2/quick-final.txt](experiments/stage3-wave4v2/quick-final.txt)，一期收口存档 `67.22s` 见 [stage2/quick-final.txt](experiments/stage2/quick-final.txt)）。
- 覆盖范围：Java Checkstyle（`0` 违规）、单测与架构规则（`573` 项含 `2` 项缺 PG 条件跳过）、Go 宿主单测与 Linux 编译/`vet`、Node 静态契约测试（总计 `37` 项）与前端 `typecheck` / `lint` / `test:unit`。

### 2. 历史全量 Failsafe 持久化套件与前端集成（阶段四/六归档，本轮未全量重跑）

| 套件 | 归档结果 | 说明 |
|---|---|---|
| `CopilotPersistenceIT` | 共 `164` 项（`157` PASS + `7` 项在线模型条件 SKIP） | 0 失败 / 0 错误 |
| `ModelConnectionPersistenceIT` | 共 `34` 项（`32` PASS + `2` 项在线模型条件 SKIP） | 0 失败 / 0 错误 |
| 其余 Failsafe 持久化套件 | `OutboxPersistenceIT` `4/4`、`LlmProxyPersistenceIT` `12/12`、`ProviderPresetRetirementIT` `1/1`、`SkillPersistenceIT` `1/1`、`CommandPersistenceIT` `14/14`、`ReportTimelinePersistenceIT` `2/2`、`WorkspaceRetentionPersistenceIT` `10/10`、`CopilotConversationMigrationIT` `1/1`、`CopilotExploreMigrationIT` `1/1` | 0 失败 / 0 错误；`PYTHON_PYTEST` 静态发布竞态通过 `PublicationConcurrencyTest` 证明 fail-closed |
| 前端组件 / UI / 集成 / 构建 | `npm --prefix frontend run test:unit` / `test:ui` / `test:integration` / `build` | 基于可控 fixture 与 Vue Router 验证；`/admin/operations` 未单写 Playwright E2E；`copilot-browser` 需在线模型凭证显式门控 |
