# CodeCraft-AI 协作规范

面向 AI 结对编程面试的工程演练与评估平台：Java 主后端 + Go 执行沙箱 + Vue Web IDE。

## 当前权威与文档状态

重构期（v3）以以下事实为准，按优先级：

1. 代码：`backend/server/src/main/java`、`backend/sandbox/internal`、`frontend/src`
2. 跨端契约：`backend/proto/sandbox.proto`
3. 数据库基线：`backend/server/src/main/resources/db/migration/V1__init.sql`
4. 阶段规格：`.scratch/refactor-v3/spec.md` 与 `.scratch/refactor-v3/issues/`

文档状态只认四种：

- **CURRENT**：已按 v3 核对，可作为实现依据。本文件、`README.md`、`GLOSSARY.md`、`docs/README.md`、`docs/agents/*`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`docs/adr/0001`、`docs/adr/0009`、`docs/design/*`、`docs/verification-evidence-ledger.md` 属于此列。
- **STALE**：已知过时，禁止作为实现依据。当前仓库没有 STALE 文档；新增过时文档必须标 STALE 并指向重写票。
- **SUPERSEDED**：ADR 决策历史；`docs/adr/0002~0008` 已被 v3 取代，仅用于理解旧版取舍。
- **HISTORICAL**：阶段复盘与实验证据，不描述现行实现。v2 的演进复盘、实验证据与旧验证台账已清退，可由 tag `archive/interview-materials-v2` 恢复；v3 复盘位于 `docs/evolution/08-v3-refactor.md`。

规则：只信 CURRENT；不要在 STALE 文档上继续追加新事实；文档检查命令 `node scripts/verify.mjs --docs`。

## 阅读导航

- 开发导读与权威索引：[docs/README.md](docs/README.md)
- 核心概念对照：[GLOSSARY.md](GLOSSARY.md)
- 编码细则：[后端规范](backend/AGENTS.md)、[前端规范](frontend/AGENTS.md)
- 设计边界：`docs/design/`（CURRENT）
- 重要架构决策：`docs/adr/`（0001、0009 为 CURRENT；0002~0008 为 SUPERSEDED）
- 验收证据：[docs/verification-evidence-ledger.md](docs/verification-evidence-ledger.md)（CURRENT）
- 历史资料（不作为现状）：`docs/evolution/08-v3-refactor.md`（HISTORICAL）；v2 演进/实验材料已清退，见 tag `archive/interview-materials-v2`

## 开发与交付原则

1. **先对齐边界再动手**：涉及权限、状态机、跨服务契约或数据边界的改动，先核对代码、`backend/proto/sandbox.proto`、`V1__init.sql`、CURRENT 的 `docs/design/` 与 ADR，以及 `.scratch/refactor-v3/spec.md`。未明确的重大取舍先确认，普通接线自行决定。
2. **风险优先与不缩水**：授权校验、幂等、未知副作用对账、资源清理等核心逻辑必须落地，并用确定性测试（可控时钟、替身/注入故障、临时目录或测试库）覆盖正常与关键失败分支。
3. **反过度工程**：优先复用现有模块与成熟依赖，不提前建设通用框架、无用接口包装或仅为拆行数的短类；避免大段复制粘贴逻辑。
4. **验证与汇报诚实**：
    - 开发中运行受影响模块的编译、静态检查与单测；文档改动运行 `node scripts/verify.mjs --docs`。
    - 完整收口运行 `node scripts/verify.mjs --quick`；仅在当前基线可编译时使用，失败项如实报告。
    - 需要跨服务或真实 Docker/浏览器证据时按 `docs/verification-evidence-ledger.md` 的命令执行并登记结果，不编造未运行的验证结果，不把替身测试说成真实环境实测。
5. **文档同步**：协议或架构变更时更新受影响的 CURRENT 文档；不要在 CURRENT 中记录修复流水、当前 LOC/体积/基准数字或精确类清单；机械规则优先交给 `verify.mjs --docs`、lint 与测试。

## 安全与提交约定

- 本地密钥与敏感配置只放未跟踪的 `.env`，禁止写入代码、命令日志或前端配置。
- 提交信息格式：`<type>: <中文描述>`（`feat`、`fix`、`docs`、`refactor`、`test`、`chore`）。

## 协作辅助文档

- 领域与文档状态约定：[领域文档](docs/agents/domain.md)
- 风险顺序：[风险优先实施](docs/agents/risk-first-delivery.md)
- 任务约定：[任务管理](docs/agents/issue-tracker.md) 与 [分诊标签](docs/agents/triage-labels.md)
- GPT 专属准则（**仅限 GPT / Codex / Astra / Sol 模型必读，Gemini / Claude 等其他模型请勿读取**）：[GPT 模型专属指令](docs/agents/gpt-codex.md)
