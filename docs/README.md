# v3 开发导读与权威索引

这份文档只做开发导航，不承担面试复习职责。先读本页，再按状态索引进入 CURRENT 文档；STALE/SUPERSEDED/HISTORICAL 仅用于理解历史，不作为实现依据。

## 五分钟心智模型

- **Java 主后端**拥有业务状态：用户、演练生命周期、控制权、Copilot 任务、模型调用与报告。
- **Go 执行沙箱**拥有文件与容器：Git 工作区、`revision`、测试容器、Dev PTY；不连 PostgreSQL。
- **Vue Web IDE**只通过 HTTP/SSE/WS 访问 Java，不直连 Go 或 Docker。

关键标识：

- 演练生命周期：`READY → ACTIVE → ENDED`
- 题目阶段：`BASE` / `CHALLENGE`
- 工作区内容版本：`revision`
- 页面控制权：`X-Control-Token` + Redis `generation`
- Go 写栅栏：`fenceEpoch`

## 当前事实入口

1. 代码：`backend/server/src/main/java/ai/codecraft/`、`backend/sandbox/internal/`、`frontend/src/`
2. 跨端契约：`backend/proto/sandbox.proto`
3. 数据库基线：`backend/server/src/main/resources/db/migration/V1__init.sql`
4. 阶段规格与审查：`.scratch/refactor-v3/spec.md`、`.scratch/refactor-v3/issues/`

## 文档状态索引

| 状态 | 文档 | 用途 |
|---|---|---|
| CURRENT | [根 AGENTS](../AGENTS.md)、[术语表](../GLOSSARY.md)、[后端规范](../backend/AGENTS.md)、[前端规范](../frontend/AGENTS.md)、`docs/agents/*`、`docs/adr/0001`、`docs/adr/0009`、[验收证据台账](verification-evidence-ledger.md) | 实现依据 |
| CURRENT | [架构](design/architecture.md)、[Copilot 循环](design/copilot-loop-and-tools.md)、[面试与评测](design/interview-evaluation.md)、[模型与安全](design/model-access-and-security.md)、[恢复与实时](design/task-recovery-and-realtime.md)、[Web IDE 与工具链](design/web-ide-and-toolchain.md)、[工作区与沙箱](design/workspace-and-sandbox.md) | v3 设计边界 |
| SUPERSEDED | `docs/adr/0002` ~ `docs/adr/0008` | 旧决策历史 |
| HISTORICAL | `docs/evolution/08-v3-refactor.md`；v2 演进/实验材料已清退（tag `archive/interview-materials-v2` 可恢复） | 历史资料 |

当前没有 STALE 文档；若新增过时文档，必须标 `STALE` 并指向重写票。

## 源码怎么找

- Java：`backend/server/src/main/java/ai/codecraft/{ai,auth,common,copilot,exercise,health,model,redis,sandbox,skill}`
- Go：`backend/sandbox/internal/{runner,server,workspace}`
- 前端：`frontend/src/{views,components,lib,stores}`、`frontend/src/router.ts`
- 契约：`backend/proto/sandbox.proto`

不在这里维护类清单；用符号搜索定位具体类。

## 运行与验证

- 启动与日常命令见 [README.md](../README.md)。
- 文档检查：`node scripts/verify.mjs --docs`
- 代码检查：按改动模块运行 `typecheck`/`lint`/`test:unit`/`go test`/`mvnw validate`；完整收口 `node scripts/verify.mjs --quick` 仅在绿基线上使用。
- 实测与未测证据、真实 Docker 命令与基线 commit 见 [验收证据台账](verification-evidence-ledger.md)。
