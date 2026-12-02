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
| CURRENT | [根 AGENTS](../AGENTS.md)、[术语表](../GLOSSARY.md)、[后端规范](../backend/AGENTS.md)、[前端规范](../frontend/AGENTS.md)、`docs/agents/*`、`docs/adr/0001`、`docs/adr/0009` | 实现依据 |
| STALE | `docs/design/architecture.md`、`copilot-loop-and-tools.md`、`interview-evaluation.md`、`model-access-and-security.md`、`task-recovery-and-realtime.md`、`web-ide-and-toolchain.md`、`workspace-and-sandbox.md` | 票 35 重写前的 v2 设计，禁止作为依据 |
| SUPERSEDED | `docs/adr/0002` ~ `docs/adr/0008` | 旧决策历史 |
| HISTORICAL | `docs/evolution/01~07`、`docs/experiments/**`、`docs/verification-evidence-ledger.md` | 阶段复盘与实验证据 |

## 源码怎么找

- Java：`backend/server/src/main/java/ai/codecraft/{auth,common,copilot,exercise,model,redis,sandbox,skill,ai}`
- Go：`backend/sandbox/internal/{runner,server,workspace}`
- 前端：`frontend/src/{views,components,lib,stores}`、`frontend/src/router.ts`
- 契约：`backend/proto/sandbox.proto`

不在这里维护类清单；用符号搜索定位具体类。

## 运行与验证

- 启动与日常命令见 [README.md](../README.md)。
- 文档检查：`node scripts/verify.mjs --docs`
- 代码检查：按改动模块运行 `typecheck`/`lint`/`test:unit`/`go test`/`mvnw validate`；完整收口 `node scripts/verify.mjs --quick` 仅在绿基线上使用。
