# 面试证据实验：原始记录

> 文档状态：HISTORICAL（历史记录，不描述现行实现）｜ 基线：v2（2026-11）


**Wave 1～3 已执行。Wave 4 单独登记：认证/模型目录请求不计为模型推理。** 2026-11-22，本机时间 UTC+8。生产代码基线 `69fe8d8f6788df3e98be416d2cfab6385d17e9c9`，后续只新增测试/实验材料。Windows 10.0.26100.7171；WSL2 Ubuntu 24.04.4、Linux 6.18.33.2-microsoft-standard-WSL2，`/tmp` 为 ext4；Docker Desktop Engine 29.4.0；独占 PostgreSQL 17.12；Temurin JDK 21.0.11、Go 1.26.5 windows/amd64（交叉编译 Linux/amd64，**在 WSL 执行**）、Node 24.9.0。Stage 1 不需要模型凭证，**外部模型请求为 0**。

## Wave 1：脚本模型 + 真 PG，Go 故障域

- **卡 1/7：** [当次 JSON](stage1/replay.json)，[Maven 原始日志](stage1/java.txt)。四读串行/批量均成功，均 4 工具步；窗口 **4→1**，峰值 **1→4**，任务族模型驱动调用 **5→2**，本地累计请求 **98,285→39,054 B**。本轮单次墙钟 1,954/942 ms；读替身固定等待 80 ms，脚本指定批次，不是公网延迟或模型规划效果。Explore 末次父消息 **16,948→4,005 B**，但全族 **68,538→77,977 B**（+9,439 B）、调用 **4→8**。四族均预算守恒且预算内完成；均无 provider usage。长轨迹 5 次规划的开关对照 **70,305→59,685 B**，短轨迹 2 次 **21,243→21,243 B**，非解题质量实验。
- **卡 2：** `expiredDispatchedRequestIsInterruptedWithoutAnotherPaidCall` 独立跑通（也包含在 replay 内，不重复计为不同故障）。派发记录已建立，测试时钟 +130s：任务 `INTERRUPTED/MODEL_RESULT_UNKNOWN`；未知占用 1，旧 worker 的 `completeModel/completeTool` 均 false，重启 runner 后对 driver 的额外派发 0。是 PG 状态机断言，不是杀 JVM 或真扣费。
- **卡 8：** [两路径日志](stage1/paired-final.txt)，新增 `writeWithFileEvidenceAfterAnotherRevision(false/true)`。同一脚本先读 A/B，在测试工作区替身推进修订，再读 A 让 PG 中的 `planningRevision` 到 2；不重读 B，直接发不带 revision 的 `write B`。① 只改 A：B 初读 1、额外模型读 B 0，审批后应用 1 次，临时文件内容等于提议；② 同时外部改写 B 的真实临时文件：同样已知新全局 revision，旧摘要仍使工具返回 `CONFLICT`，0 提案、0 应用，外部内容未变。**区分模型重读与服务端核验读**；不是线上冲突率，也不是 Go 文件写全链路。
- **卡 3：** [WSL 既有用例](stage1/slots.txt)，7 个顶层 PASS、0 SKIP/FAIL。其中 active 与 uncertain 同 execution 不重复计数、跨工作区并发、丢 Create 后迟到容器对账均有对应断言；Engine 为替身。Java `SystemTaskAdmissionTest` 8/8，健康首派对 `inventoryFor` 为 0 次，不意味着恢复时也不用扫描。

**同一风险注入，真实旧版/HEAD**：[夹具](stage1/risk_linux_test.go.txt) · [旧](stage1/risk-pre.txt) · [新](stage1/risk-now.txt)。并发限额 4、A 先保留一槽，注入未知 Create；分别向同一 A 和无关 B 各提交 4 个新请求。用真实 register/persist/finished/query，B 的终态由夹具注入并读回，**不是 4 个实际容器跑完**。负对照故意不落原始执行记录使节点不能证实归属。各版本 2/2 子用例 PASS、0 SKIP/FAIL。

| 版本 / 注入 | 注入后 `Capacity()` 已用/上限；ready | A 被拒/尝试 | B 注册/尝试；可读完成回执/尝试 |
|---|---|---:|---|
| `645701b` 可归属 | 0/4；false | 4/4 | 0/4；0/4 |
| `69fe8d8` 可归属 | 1/4；true | 4/4 | 4/4；4/4 |
| `645701b` / HEAD 缺回执 | 0/4、1/4；均 false | 均 4/4 | 均 0/4；0/4 |

旧版 reported 0 是旧计量语义，不代表没有风险。结论只在可证实归属、有余槽时成立。

## Wave 2：CAS、异步受理与小卡

**卡 4：** [夹具](stage1/cas_linux_test.go.txt) · [`de38cff` 原始样本](stage1/cas-old.txt) · [`5b3e32d` 原始样本](stage1/cas-new.txt)。WSL ext4 同盘上的独立历史 worktree，分别加入同一测试。原始题包 2 个固定文件 + 16 个内容不同的约 8 KiB 文本文件。每组 8 次 ApplyBatch，独立工作区重复 3 次，均 PASS（每版 9 个负载子用例，0 SKIP/FAIL）。0% 组发送一个相同内容的 UPDATE 而非空请求；有变化组保留初始修订和全部 8 个新修订。每次提交读回全部 16 个可变文件，GC 后复核每个相邻修订 diff 的路径、前后内容以及最终读回。

| 每次修改的可变文件 | 保留修订 | 旧→新保留磁盘 B | 旧→新 ApplyBatch 中位数 ms |
|---|---:|---:|---:|
| 0/16 | 1 | 245,760 → 233,472 | 43.542 → 7.432 |
| 1/16 | 9 | 2,093,056 → 413,696 | 41.591 → 8.998 |
| 16/16 | 9 | 2,093,056 → 1,953,792 | 43.732 → 34.494 |

保留字节按 workspace 实例目录的 inode 去重，累加 `st_blocks × 512`（含目录/元数据文件），各组三次字节相同；不是累计写入量。延迟每格 24 次单机顺序 RPC（含提交，排除验证和 GC）；顺序先旧后新，未控制 OS 缓存，不报告吞吐、线上分位或普遍提速。写入越分散，去重收益越小。

`BenchmarkManifestReceiptHistory`：[原始日志](stage1/manifest.txt)，每规模固定 10 次，无测试失败；1/100/5,000 个回执分别 232/17,458/870,058 encoded-B、2,927/75,012/3,109,172 ns/op。**仅 JSON 编码**，不含枚举、fsync 或 ApplyBatch。

**控制面与配额：** `ControlPlaneAcceptanceTest` 2/2，预热后 end 与 stop 服务受理分别满足 <200 ms 阈值；end 未触及设置为阻塞 3s 的 Go 替身。另用[两段 stop 观测](stage1/stop.txt)：真 PG 受理 stop 用 89.712 ms；返回后确认独占 Alpine 容器仍在运行；显式驱动真实协调器，经替身网关调用 `docker rm -f` 到 PG 确认 quiescent 用 282.579 ms。总计 531.519 ms（含中间 inspect/查询）；单次混合夹具，不是调度等待分布、Go 的真实清理时延或 HTTP P95。`StorageCapacityServiceTest` 新增冷热对照后 6/6：`admit` 缓存健康 0 次 measure，缺失 1 次，额度拒绝后可回收再测；`admitHeavy` 即使缓存健康也实测 1 次。调用计数是替身观测。

**备选 C：** WSL `TestQuietObservationsDoNotPollDockerOrRewriteResults` 的 command/pty 两分支各 1 次假 daemon 请求；静默 tick 后版本仍 1，新增输出后版本 2。PG `steerInvalidatesOldApprovalAndPairsUnstartedToolsBeforeReplanning` 旧审批无效且不写；`repeatedIdenticalToolsWithoutProgressStopWithoutAFixedNormalRoundLimit` 两种参数交替，**4 项签名窗口不等于第 4 次调用停止**：本脚本总计 5 次调用后 NO_PROGRESS，剩余额度 7。见 [Java](stage1/java.txt) 与 [Go](stage1/slots.txt)。

### 命令、退出码与清理

Maven 在 `backend/server` 运行，`mvn -B -ntp "-Dtest=$selection" test`。先启动只绑定 loopback 的独立 `postgres:17`：`docker run -d --rm --name cc-pi-stage1-ev69 -e POSTGRES_USER=fixture -e POSTGRES_HOST_AUTH_METHOD=trust -p 127.0.0.1::5432 postgres:17`；`docker port ... 5432` 本次映射 46149，`COPILOT_IT_JDBC_URL=jdbc:postgresql://127.0.0.1:46149/postgres`；不对共享库使用此配置。`selection` 及验收：

1. `CopilotReplayEvalTest,CopilotContextPlannerTest,SystemTaskAdmissionTest,ControlPlaneAcceptanceTest,StorageCapacityServiceTest,CopilotPersistenceIT#expiredDispatchedRequestIsInterruptedWithoutAnotherPaidCall+steerInvalidatesOldApprovalAndPairsUnstartedToolsBeforeReplanning+repeatedIdenticalToolsWithoutProgressStopWithoutAFixedNormalRoundLimit` → **exit 0，45 PASS，0 SKIP/FAIL**（其中 planner+replay 24/24），成功后拷贝本次生成 `target/copilot-eval-report.json`。
2. `StorageCapacityServiceTest,CopilotPersistenceIT#writeWithFileEvidenceAfterAnotherRevision` → **exit 0，8 PASS，0 SKIP/FAIL**。先前有一次夹具重设 Mockito stub 时误触发旧 answer，[exit 1，2 error](stage1/paired.txt)，改用 `doAnswer`，未改业务逻辑。
3. `INTERVIEW_STOP_DOCKER_FIXTURE=1` 加 `CopilotPersistenceIT#stopAcceptancePrecedesPhysicalFixtureRelease` → **exit 0，1 PASS，0 SKIP/FAIL**；该测试只删除自己创建的 fixture 容器。
4. Go 在包所在的 `backend/sandbox` 目录编译：`GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go test -buildvcs=false -c -o <name>.test ./internal/{execution或workspace}`。将 Linux 二进制拷入 WSL `/tmp` 并 `chmod +x`。既有 execution 二进制 `-test.v -test.run 'Test(ParallelSlots|RecoveringRiskSlot|SlotConfiguration|LostCreateSurvives|QuietObservations|TerminalIdleTimeout|RegistryRecoveryRejectsAmbiguous)'`；workspace 二进制 `-test.run '^$' -test.bench BenchmarkManifestReceiptHistory -test.benchtime 10x`。两者 exit 0。
5. CAS 在临时 WSL bare clone 上 `git worktree add --detach <dir> <sha>`，将存档夹具复制为 `backend/sandbox/internal/workspace/interview_linux_test.go`。Windows Go 不支持对 WSL UNC 路径 go.mod 加文件锁，所以从 **修改后的 worktree** 拷贝该模块到临时 Windows 构建目录；WSL 运行 `<bin> -test.v -test.run '^TestInterview' -test.count 3`。风险槽则分别 `git archive <sha> backend/sandbox`，夹具放 `internal/execution/interview_linux_test.go`；各运行 `EVIDENCE_OLD={旧:1,新:0} <bin> -test.v -test.run '^TestInterview' -test.count 1`。**最终 4 个二进制均 exit 0**。早期跨 shell 引号导致两次未启动 CAS 二进制，不作样本；最后展示日志的 `tail` 选项在宿主不兼容，外层命令 exit 1，非测试失败。风险槽首次误给命令标 PASSED（应 EXITED），第二次 Engine `/info` 缺少有效响应；见 [失败 1](stage1/risk-invalid-fixture.txt)、[失败 2](stage1/risk-invalid-info.txt)，均为夹具错误，修正后重跑两版。
6. 收口 `CODECRAFT_QUICK_TIMEOUT_SECONDS=180 node scripts/verify.mjs --quick`（不带 PG/在线模型变量）→ [exit 0，61.91s](stage1/quick.txt)，高于 30s 性能目标但在 180s 门限内。Java 汇总 573 项含 2 个条件跳过；不与 PG 定向跑的 0 SKIP 混算。
7. 清理核验：PG 容器销毁前查询 `pg_database` 只有 `fixture/postgres/template0/template1`，`docker rm -f -v cc-pi-stage1-ev69` 后对应容器列表为空。两棵实验 worktree 已 remove，临时 bare clone 及二进制目录 `/tmp/cc-stage1-9yzhkH` 已删除并 `test ! -e` 返回 0；Windows 构建副本按 EXIT 清理。未操作用户原有 worktree 或 `docs/mynote/` 文件。无生产代码更改。

## Wave 3：真 Docker / PG / Java 子进程

四个命令逐一运行，均移除子进程的模型凭据，无公网模型推理。[外层退出码及墙钟](stage2/wave3-status.txt)：

| 命令（仓库根） | 退出码 / 用时 | 观测及边界 |
|---|---|---|
| `node scripts/test-tracer.mjs --workspace --boundary-only --copilot-recovery` | 0 / 232s | [CopilotCrashRecoveryIT](stage2/copilot-recovery.txt) 1 PASS、0 SKIP/FAIL，IT 110.4s。在 Java 记录写回执前后崩溃的场景中分别核对原操作与修订；流式返回中断后原 `fixture-stream` 调用只出现一次。真 Java/Go 重启后仍是原 execution，parent/child 均 STOPPED、quiescent，starts 仅一条。[最终回执](stage2/receipts/result.json)与[模型替身调用](stage2/receipts/model-calls.txt)。测试杀 JVM 并推进已死亡 worker 的租约，不代表发生了真实未知扣费。 |
| `node scripts/test-tracer.mjs --workspace --boundary-only --workspace-recovery-only` | 0 / 176s | [WorkspaceCrashRecoveryIT](stage2/workspace-recovery.txt) 1 PASS、0 SKIP/FAIL，IT 64.67s。两次硬崩溃点均检查 JVM 退出 137。恢复已提交 ApplyBatch 到原修订 1；已受理 StartTest 恢复至同一个 execution，历史只有一条、无重派。子任务 FAILED 是该输入的预期终态，不是 IT 失败。 |
| `node scripts/test-execution.mjs` | 0 / 114s | [Go 执行套件](stage2/execution.txt)：63 个顶层 PASS，0 FAIL；1 SKIP 是作为子进程入口的 `TestExecutionCrashWorker`，未把它算成 PASS。套件含真 Engine 与局部替身，不以通过数推导安全保证或吞吐。 |
| `node scripts/validate-problem.mjs problems/sliding-window-rate-limiter/1.0.0 docs/experiments/stage2/validation` | 0 / 46s | 显式指定包以免测到默认 cart-total。[base](stage2/validation/receipt.json)：模板 7/9 预期失败、参考 9/9 通过；[challenge](stage2/validation/challenge/receipt.json)：模板 12/14 预期失败、参考 14/14 通过。两套均 0 error/skip，isolation、超日志上限、deadline 137 均符合预期。这是本地题包自检，**不是模型解题成绩**。原始逐例日志无损 gzip 存档，不作为模型输入。 |

两个临时 Compose 项目 `cc-tracer-5764-e1c34bb1` / `cc-tracer-10616-ae82dee2` 均已 down --volumes；按项目 label 查无容器/卷，本次临时构建目录已清理。原工程已停止的开发容器和卷未动。阶段门禁：[quick](stage2/quick.txt)，180s 门限下 80.26s，exit 0；Java 573 项含 2 个条件跳过。

## Wave 4：登记与认证

[事前登记](stage2/wave4-registration.md)。首个进程级 `DeepSeek` [认证预检](stage2/provider-preflight.json) 返回 401，250ms，立即停止，无代码/题包出站、无 chat completions。随后收到用户确认：旧进程的环境变量与 Windows 用户级配置不一致，单独授权仅在子进程内刷新 User 级变量并重新预检；保留原 401，不替换样本或改模型。[刷新后](stage2/provider-preflight-user.json) 218 ms 返回 200，授权目录含 `deepseek-flash`。随后才运行真实推理。

### 六轮实测：预算、usage 和本地验收分列

`node scripts/test-tracer.mjs --workspace --boundary-only --copilot-tests --interview-live`，由 PowerShell 子进程从 Windows User 变量赋给进程内 `DeepSeek`。真实 Java Runner/Planner、工具调用、PG、Linux Go、Docker、供应商 SDK；仅为避免额外付费兼容性探针，在隔离 test bean 内豁免这六个用户/模型配置的 `requireValid`，不是对产品接入检查的测试。工具白名单在收到模型输出、交给 Runner 之前检查；HTTP 认证头内用密钥，不作为模型输入。A 的 Docker base 验收由本地评测者在 Agent 结束后发起；B 仅做内容断言。首次启动在派发前因未等 PG 中节点租约就绪而失败（[日志](stage2/live/maven-bootstrap1.txt)），加入 readiness 等待后才进入 A1。没有重采任何付费轮次。

每个 [样本 JSON / 每次派发 JSONL](stage2/live/) 用相同前缀匹配；表中 `I/O/T` 是 SDK 收到的供应商 usage，`估算 I` 是 PG 的逐轮校准输入估算之和，`缺` 是 PG `usage_incomplete` 次数。全部为全任务族（任一行均没有子任务或付费 summary）。`并读` 只计实测宽度 >1 的窗口；`回读` 只计 `read_evidence`。

| 样本 | 调用 / 工具步 | 并读 / 回读 | 供应商 I / O / T | 估算 I；缺 | Agent 终态 / 修订 | 本地验收 | 墙钟 s |
|---|---:|---:|---|---|---|---|---:|
| A1 | 1 / 0 | 0 / 0 | 2,850 / 58 / 2,908 | 3,954；1 | FAILED / 0 | 原模板 2/9 | 11.014 |
| A2 | 1 / 0 | 0 / 0 | 2,850 / 88 / 2,938 | 3,954；1 | FAILED / 0 | 原模板 2/9 | 10.521 |
| B1 ON | 6 / 5 | 0 / 1 | 21,634 / 711 / 22,345 | 22,468；0 | SUCCEEDED / 1 | 不可判定 | 10.683 |
| B2 OFF | 5 / 4 | 0 / 0 | 18,897 / 486 / 19,383 | 19,711；0 | SUCCEEDED / 1 | 不可判定 | 6.797 |
| B3 OFF | 5 / 4 | 0 / 0 | 18,865 / 577 / 19,442 | 19,667；0 | SUCCEEDED / 1 | 不可判定 | 7.667 |
| B4 ON | 6 / 5 | 0 / 1 | 21,649 / 634 / 22,283 | 22,485；0 | SUCCEEDED / 1 | 不可判定 | 9.768 |

- **4A 未取得解题闭环证据。** 两次首个输出被夹具工具白名单拒绝，`MODEL_INVALID_RESPONSE`、0 个已执行工具，未改代码。拒绝发生在 SDK 收到 usage 后、业务结算前，故 JSONL 有真实 usage，但 PG 中这两次是未知占用、token 字段 null，不能填 0；不能推断究竟是哪一个工具名或路径触发（当时未记）。2/9 是初始模板成绩，不是模型实现了两个用例。后续改进应先收窄呈给模型的工具 schema，使其与白名单一致，再另行登记新实验。
- **4B 能证明回读和资源使用，不能证明正确率。** ON 1 个近期单元、OFF 20 个（轨迹不足 20）；两次 ON 均发生折叠并多 1 次回读，尽管单轮可折叠，全轨迹总输入在本小样本反而更高。四次均提交到 revision 1，但注册的内容断言容器均 exit 2。离线[已知正确输入对照](stage2/judge-control.txt)复现 Windows ProcessBuilder 传递 `sh -c` 的引号错误，连正确输入也 exit 2；原 JSON 的 `passed:0` **不是有效不通过**。改为容器直接执行 `sha256sum`，已知输入 exit 0，后续测试记录双方摘要。原运行未留最终内容/摘要且独占 DB/卷已删除，不能追溯重判。未因判题夹具失败重采。这一维度验收缺证。
- 六轮共 **24 次真实模型请求**，供应商返回 input 86,745、output 2,554、total 89,299 token；不含两个模型目录认证 GET，不等于实际账单。[JUnit 运行](stage2/live/maven.txt) 1 PASS，意为记录器跑完，不代表样本内容正确。两个运行均做了独占 DB 的 `pg_dump --data-only` 内存扫描及 Maven 输出/报告/样本的凭据扫描；[最后一次审计](stage2/live/privacy.json) 无匹配，不归档 dump、凭据、隐藏解答或模型文本。真模型的六个工作区/账号分别隔离，均在本次 Compose 清理范围。
- **收口：** 最终 `CODECRAFT_QUICK_TIMEOUT_SECONDS=180 node scripts/verify.mjs --quick` → [exit 0，67.22s](stage2/quick-final.txt)，Java 573 项含 2 个条件跳过，超 30s 目标未超硬门限。实验 Compose 项目、数据库卷及测试容器已清理；原开发栈未动。

## Wave 4 二期（夹具修复后独立登记）

生产代码 `69fe8d8`，未改生产逻辑。[事前登记](stage3-wave4v2/wave4v2-registration.md) → [单次 GET /models：200，204ms](stage3-wave4v2/provider-preflight.json) → [独立 6 个新会话](stage3-wave4v2/live/)，无重采。PowerShell 子进程内刷新 Windows User 变量，设 `INTERVIEW_OUT_REL=docs/experiments/stage3-wave4v2/live`，运行 `node scripts/test-tracer.mjs --workspace --boundary-only --copilot-tests --interview-live`。[脚本 exit 0](stage3-wave4v2/orchestration.txt)，[记录器 IT 1 PASS / 0 SKIP / 0 FAIL，77.69s](stage3-wave4v2/live/maven.txt)。IT PASS 不等于题目通过。与一期样本不合并。

**登记假设的更正：14 是工具目录里声明的数量，不是 PG 规划实际使用的数量。** 每条 JSONL 的 `plannerTools=13`：`CopilotToolCatalog.schemas("MAIN")` 会排除 `propose_changes`。25 个实际出站请求均验证为 4 个 schema：`read/edit/write/read_evidence`。下表 `wire估I` 是对 4-schema 实发请求的未校准本地估算；`PG估I` 是针对生产规划请求（实际 13 个）的估算，后续可用 usage 校准；两者不混作供应商用量。`缺` 为 PG 的 `usage_incomplete` 次数。I/O/T 为从各轮 `.jsonl` 相加的实际 SDK usage；全族均无付费摘要或子任务。

| 样本 | 模型调用 / 工具步 | 宽度>1 窗口 / 回读 | SDK I / O / T | wire估I / PG估I / 缺 | Agent / 修订 | 本地容器验收 | 墙钟 s |
|---|---:|---:|---:|---:|---|---|---:|
| A1 | 1 / 0 | 0 / 0 | 1,544 / 89 / 1,633 | 2,097 / 3,954 / 1 | FAILED / 0 | base 2/9（原模板） | 10.960 |
| A2 | 1 / 0 | 0 / 0 | 1,544 / 93 / 1,637 | 2,097 / 3,954 / 1 | FAILED / 0 | base 2/9（原模板） | 9.388 |
| B1 ON | 7 / 6 | 0 / 1 | 16,578 / 646 / 17,224 | 20,869 / 19,208 / 0 | SUCCEEDED / 1 | 0/1，摘要不同 | 10.441 |
| B2 OFF | 5 / 4 | 0 / 0 | 12,364 / 553 / 12,917 | 15,633 / 14,649 / 0 | SUCCEEDED / 1 | 1/1，摘要相同 | 8.333 |
| B3 OFF | 5 / 4 | 0 / 0 | 12,288 / 410 / 12,698 | 15,524 / 14,584 / 0 | SUCCEEDED / 1 | 1/1，摘要相同 | 7.417 |
| B4 ON | 6 / 5 | 0 / 1 | 13,786 / 840 / 14,626 | 17,293 / 16,426 / 0 | SUCCEEDED / 1 | 1/1，摘要相同 | 9.002 |

- **4A：未取得公开 base 9/9 闭环。** 两次都是允许的工具名 `read`，但 `rejectedKind=path_not_allowed`，未执行工具或提交修改。精确路径未存，不推断模型请求了哪个文件。两次 `MODEL_INVALID_RESPONSE` 均有实际 SDK usage，但 PG 未结算、各 1 笔未知占用。2/9 只属于原模板。
- **4B：二期 4 次判题均有效。** 无网络、只读 Alpine 容器以直接 `sha256sum` 读取最终内容，四次 `judgeExit=0`；期望 SHA256 `857b0dc64b2341787e05c1806b9410c79edd1ec6b32d984c2d90359c49fb2206`，B1 实测 `2a20eab286d78bc7f990c4144f27dbcfedd32ebfae43851d7615a23d698703c2`，其余三轮均匹配。摘要不同只说明字节不等，不能据此判定哪里错。两次 ON 各回读 1 次，B1 另有一次 `edit INVALID_ARGUMENTS`；OFF 各 0 次。所有样本均无宽度>1窗口。ON 与 OFF 各两次，不外推解题率、折叠对内容质量的因果影响或账单节省；**不追认一期不可判定的内容结果**。
- **核验与清理：** SDK 合计 25 次推理，58,104 input / 2,631 output / 60,735 total tokens，不含模型目录 GET。[privacy.json](stage3-wave4v2/live/privacy.json) 记录独占 DB 数据逻辑 dump 和样本/输出扫描均未匹配凭据；[归档目录扫描](stage3-wave4v2/archive-audit.txt)单独核查。按 Compose 项目 `cc-tracer-24440-42065af6` 和执行卷标签复核容器、卷、网络为空；已删除该项目临时目录，未触碰原开发栈。`stage2/` 前后清单摘要一致。首次夹具编译有一处 Checkstyle 缩进错误，修后编译通过，发生在预检及采样之前。[最终 quick](stage3-wave4v2/quick-final.txt)：`CODECRAFT_QUICK_TIMEOUT_SECONDS=180 node scripts/verify.mjs --quick` exit 0，56.98s，超过 30s 软目标；Java 573 项含 2 个缺 PG 条件跳过。
