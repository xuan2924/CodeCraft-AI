# refactor-v3：v3 架构重构补切片与逐票审查

来源：`implementation_plan.md`（v3 终稿）。代码已在 `c2c34d4..54292a5` 的 12 个 commit 中按层落地（1462 文件，+18k / −116k）。本目录按可验证行为重新切片，作为逐票 code-review、补测与修复的依据。

## 阶段目标

- 每张票对应一条用户可感知的链路，能独立审查、独立验证。
- 核对三件事：计划要求删的已删；不该删的没被误删；计划外新增的已识别。
- 关键失败分支补齐确定性测试（可控时钟、替身/注入故障、临时目录或测试库）。

## 核心边界（计划 §5.2 八条不变量）

1. 隐藏测试 / Challenge / 构建契约与 `.git/` 隔离：工作区只含 starter，阻断 `../`、符号链接、`.git/`；开发容器只挂工作区 + 静态 internal 内网；热测容器只从只读题库载入测试、从 tar 收源码。
2. 多写者乐观并发：Go 写锁校验 `expected_revision`；AI 会话校验 `observedSha256`；前端在途输入不被覆盖。
3. 多标签页互斥：Redis Lua CAS `generation` + Go 内存 `fenceEpoch`，旧标签页一律 `409 STALE_CONTROL`。
4. 凭证与网络边界：API Key 以 AES-256-GCM + 用户 AAD 加密；容器只持短期 HMAC 令牌；`base_url` 默认拦私网/回环/元数据，本地显式开关放行；`SameSite=Lax` + `Origin`/`Sec-Fetch-Site` 拦跨站写。
5. `tool_calls` ↔ `tool_result` 原子闭合：取消/Steer/租约超时补齐 `CANCELLED`/`STEERED`/`INTERRUPTED`；跨供应商剥离 thinking 签名；POST 补全禁自动重试。
6. 容器隔离与防打爆：热测容器按演练独占、Fork 子 JVM、15 分钟空闲驱逐、节点并发信号量、O(1) 文件/目录上限、按 `codecraft.managed=true` 清扫孤儿、有界环形日志。
7. 跨实例控制与优雅停机：Stop/Steer 经 Pub/Sub 送达；SIGTERM 有序收敛；测试/Copilot 前 `ensureSaved()`；SSE 重连拉快照对账。
8. 防 Prompt Injection 与多语言：不可信文本以 `<untrusted_content>` 定界；报告锚定 Surefire 事实；`editableRoots`/`runtime` 读自 `problem.json`；透传 `traceId` 与阶段耗时。

## 验收矩阵（计划 §6 Phase 5）

- 规模：手写生产代码 ≤ 23,000 LOC；前端首屏 `index.js` ≤ 300 KB。
- 不变量：上述 8 条各有至少一条能失败的测试。
- 性能：单测 P50/P95 ≤ 250ms、单文件保存 ≤ 5ms、前端静置 60s 空闲请求 = 0。未实测的指标明确标“未测”。

## 审查方式（code-review 两轴，逐票执行）

- 基准点：`c2c34d4`（= `a879292^`），开审前 `git rev-parse c2c34d4` 确认。
- Standards 轴：`git diff --diff-filter=AM c2c34d4...HEAD -- <票范围>`；来源为 `AGENTS.md`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`docs/agents/domain.md`、`docs/agents/risk-first-delivery.md`、相关 `docs/design/*`、`docs/adr/*`，外加 skill 的 Fowler 坏味道基线。
- Spec 轴：`git diff c2c34d4...HEAD -- <票范围>`（含删除）；来源为票文件 + 本文相关不变量 + 计划 §5.1 拔除清单。
- ADR/设计文档本身过时的记为“文档冲突”，不算代码违规，汇总到票 11。
- 顺序（风险优先）：02 → 03 → 09 → 04 → 05 → 06 → 07 → 08 → 10 → 01 → 11。
- 门槛：开审前跑受影响模块编译与单测，结果写进票 `## Comments`；替身测试与真实 Docker 实跑分开写。
- 产出：每票 `## Standards` 与 `## Spec` 两段，不合并不重排，末行写各轴最严重问题；每个确认问题追加 `NN-fix-<slug>.md`（`ready-for-agent`，Blocked by 原票）。

## 已知问题（切片时发现）

- `GLOSSARY.md` 仍写 `PAUSING/PAUSED`、`gateEpoch`、`meterEpoch`、IndexedDB 草稿；ADR-0002 时钟耦合、ADR-0006 存储预留已被计划移除。
- `AGENTS.md` 引用的 `test-execution.mjs`、`test-tracer.mjs` 已在 `8604d06` 删除。
- `1d161cb`、`d37dde1`、`e6ca21d` 新增约 7.3k 行，只有 `e6ca21d` 带测试。
