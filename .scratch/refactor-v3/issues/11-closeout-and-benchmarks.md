# 11: 收口：脚本、compose、文档同步与基准台账

**What to build:** 开发者用 4 个脚本与极简 compose（PG + Redis + 静态 internal 网）即可本地起全栈并完成验证；文档与代码一致；验收矩阵逐项给出实测或“未测”结论。

**Blocked by:** 01, 02, 03, 04, 05, 06, 07, 08, 09, 10

**Status:** ready-for-agent

- [ ] `node scripts/verify.mjs --quick` 通过，输出附在 Comments
- [ ] 修正 `GLOSSARY.md` 中 `PAUSING/PAUSED`、`gateEpoch`、`meterEpoch`、IndexedDB 草稿等过时术语
- [ ] ADR-0002、0003、0006 等被计划推翻的决策标记为 Superseded 或更新
- [ ] `AGENTS.md` 不再引用已删除的 `test-execution.mjs`、`test-tracer.mjs`，改为现有脚本
- [ ] `docs/agents/risk-first-delivery.md` 与新架构（无 `gateEpoch` / `hostEpoch` / 额度预留）对齐
- [ ] 汇总各票“文档冲突”项并处理
- [ ] 统计手写生产 LOC、首屏 `index.js` 体积、单测 P50/P95、单文件保存耗时、静置 60s 空闲请求数，区分实测与未测
- [ ] 阶段结论沉淀到 `docs/evolution/`

## Review scope

- Commits：`8604d06`、`54292a5`，以及全部文档
- 路径：`scripts/`、`compose.yaml`、`GLOSSARY.md`、`AGENTS.md`、`docs/`

## Comments

### 开审前验证与基准台账快照（2026-12-02）
- **`node scripts/verify.mjs --quick --build`（实跑通过）**：
  - Java Server：Checkstyle 0 违规，9 项单测通过（`CopilotAndExerciseInvariantsTest` 4、`SecurityInvariantsTest` 5）。
  - Go Sandbox：`go test ./...` 与 `go vet ./...` 通过（`internal/server`、`internal/workspace` 通过；`internal/runner` 无测试文件）。
  - Frontend：`vue-tsc --noEmit`、`eslint .`、`vitest run`（1 文件 3 用例）、`vite build` 全部通过。
  - **手写生产 LOC（实测）**：**14,324 LOC**（81 文件，预算 ≤ 23,000）——Java Server 7,090（45）/ SQL 205（1）/ Go Sandbox 2,493（7）/ L2 Hot Runner 594（2）/ Proto 234（1）/ Vue 3 Frontend 3,511（21）/ Scripts 197（4）。
  - **前端首屏入口体积（实测）**：`index-CUaA6H79.js` = **135.9 KB**（50.9 KB gzip，预算 ≤ 300 KB）。
- **真实 Docker 实跑（Docker 29.4.0）**：
  - `postgres:17` 执行 `V1__init.sql`：**通过**（14 表、0 触发器、`ON DELETE CASCADE` 验证生效）。
  - `--internal` 网络隔离（`alpine:3.21` 探 PG/Redis/Host/公网）：**通过**（全部 `BLOCKED`）。
  - `node scripts/build-runner.mjs`：**失败（exit code 1，`runner/Dockerfile:16`）**。
- **未测指标（明确标记）**：
  - 隐藏单测 P50 / P95：**未测**（受 `runner/Dockerfile:16` 构建失败阻塞）。
  - 单文件保存耗时：**未测**（缺端到端基准脚本）。
  - 前端静置 60s 空闲请求数：**未测**（缺浏览器实测）。
  - 3 道真实题 Base + Challenge 回归：**未测**（受 L2 runner 构建失败阻塞）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`compose.yaml:34-36`**（`AGENTS.md` #2）：`sandbox_internal`（`codecraft_sandbox_internal`）未被任何 service 引用，`docker compose up -d postgres redis` 不会创建该网络，而 Go `docker_pool.go:74,398` 强制挂载，导致 Dev/PTY 容器必报 `network not found`。
2. **`scripts/{build-runner,dev,generate-proto,verify}.mjs`**（`AGENTS.md` 安全约定 & Node `DEP0190`）：Windows 下 `shell: true` 传 `args` 触发 `DEP0190` 警告，`build-runner.mjs:6,9-13` 将 `SANDBOX_RUNNER_IMAGE` 未转义拼入 `cmd.exe` 存在命令注入风险。
3. **`scripts/dev.mjs:48-58`**（`AGENTS.md` #2 资源清理）：`SIGINT/SIGTERM` 仅对 `shell: true` 子进程发信号并立刻 `process.exit(0)`，Windows 下仅杀 `cmd.exe` 遗留 `go`/`java`/`vite` 孤儿进程，POSIX 下跳过优雅停机。
4. **`compose.yaml:7,20-22`**（`AGENTS.md` 密钥仅放 `.env`）：由 `${POSTGRES_PASSWORD:?}` 退化为硬编码弱密码 `${POSTGRES_PASSWORD:-codecraft}`；Redis 无密码暴露宿主端口。
5. **文档同步违约**（`AGENTS.md` #5、`docs/agents/domain.md`）：v3 架构、协议与脚本重构后，全部规范、术语、设计文档、ADR 与证据台账均未同步。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- `scripts/verify.mjs:52-61`：`indexHtml.match` 失败静默跳过 300 KB 门禁（应 fail-closed）；`:42` 标题写 `vet + unit tests` 实仅跑 `go test`；缺 proto 漂移检查。
- `scripts/dev.mjs:32,45` & `verify.mjs:39`：调全局 `mvn` 而非仓库 `mvnw`；`dev.mjs` `compose up -d` 未带 `--wait` 且缺 `spawn` `error` 监听；`.env` 解析未 `.trim()` 与剥单引号。
- `compose.yaml:3`：镜像降级为 `postgres:16-alpine`，与既有 PG17 卷及文档冲突。
- `scripts/*.mjs`（*Duplicated Code*）：四脚本重复 `root`/`isWin`/`spawnSync` 样板。

**文档冲突总览 (Aggregated Doc Conflicts — 汇总票 01–11)**
- **AGENTS 规范**：`AGENTS.md`（引用已删 `test-execution.mjs`/`test-tracer.mjs`）；`backend/AGENTS.md`（`ai.codecraft.modules`/MyBatis/禁物理外键/传统线程池）；`frontend/AGENTS.md`（`routes.ts`/`src/api/`/`useCommand`/`useTaskStream`/`tokens.ts`/`src/components/ui/`/Pinia 边界）；`docs/agents/risk-first-delivery.md`（`gateEpoch`/`hostEpoch`/`DISPATCHED` 预留结算）。
- **术语与入口**：`GLOSSARY.md`（9 态含 `PAUSING/PAUSED`、IndexedDB 草稿、`X-Operation-Credential`、`gateEpoch`/`hostEpoch`/`meterEpoch`）；`README.md`、`.env.example`、`docs/README.md`（已删脚本与 RabbitMQ/旧环境变量）。
- **设计文档（全部 7 篇过时）**：`docs/design/{architecture,copilot-loop-and-tools,interview-evaluation,model-access-and-security,task-recovery-and-realtime,web-ide-and-toolchain,workspace-and-sandbox}.md`。
- **ADR 与台账**：`docs/adr/0001~0008`（仍全为 `accepted`，其中 `0002/0003/0004/0005/0006/0007/0008` 与 `0001` 部分实现已被 v3 推翻或变更）；`docs/verification-evidence-ledger.md` 停留在 `69fe8d8`。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **全仓文档同步 0 改动**：`GLOSSARY.md`、`docs/adr/0001~0008`、`AGENTS.md`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`docs/agents/risk-first-delivery.md`、`docs/design/*.md`、`docs/README.md`、`README.md`、`.env.example` 均未同步 v3。
2. **基准台账与实测项缺失**：无 v3 基准脚本与台账；单测 P50/P95、单文件保存耗时、静置 60s 空闲请求数、3 题 Base+Challenge 及真 Docker 不变量均未测。
3. **`docs/evolution/` 阶段总结缺失**：最新仍为 `07`，未沉淀 v3 重构收口复盘。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- `8604d06` 与 `54292a5` 精简 4 脚本、极简 `compose.yaml` 与过期资源符合计划 §5.1，无计划外新增。
- **删除导致 CI 断链**：`.github/workflows/tracer.yml` 仍调用已删 `./scripts/generate-proto.sh`、`scripts/test-tracer.mjs` 与不存在的 `verify.mjs --all`。

**(c) 实现有误 (Incorrect Implementation)**
1. **`compose.yaml` 与 `scripts/dev.mjs` 内网不可用**：`codecraft_sandbox_internal` 无 service 引用，启动时不自动创建，导致开发容器启动必败。
2. **`scripts/verify.mjs` 存在验证盲区**：`--quick` 跳过前端 `build` 与 300 KB 门禁；不校验 `runner/*.java` 编译（漏掉 `runner/Dockerfile:16` 故障）；不查 proto 漂移；调用全局 `mvn` 而非 `mvnw`。

**Summary:** Standards: 5 hard violations, 4 smell groups (worst: `compose.yaml:34-36` `codecraft_sandbox_internal` 无服务引用致 `compose up` 不创建该网络，Dev/PTY 容器启动必败); Spec: 3 missing/partial areas, 2 incorrect implementations (worst: 全仓文档/ADR/演进复盘与 v3 基准台账 0 改动，核心性能与真容器回归未测且 CI workflow 引用已删脚本必红).

**已建修复票**：`34-fix-scripts-compose-and-ci-workflow.md`、`35-fix-docs-adr-glossary-and-benchmarks-ledger.md`。
