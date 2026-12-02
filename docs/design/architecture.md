# 系统整体职责边界与运行架构

## 系统定位

CodeCraft-AI 是面向 AI 结对编程面试的工程演练与评估平台：候选人在受限 Web IDE 中配合个人 Copilot 完成真实 Java 工程任务，平台内置的面试官与评测官使用平台模型完成追问和报告。核心约束是**业务状态可审计、工作区执行隔离、平台费用与个人费用分离**。

## 分层与事实所有权

| 层 | 拥有的事实 | 提交点 | 不拥有 |
|---|---|---|---|
| Java 主后端 | 用户、会话、演练生命周期、页面控制权、Copilot 会话与任务、模型配置引用、用量账本、评价报告 | PostgreSQL 短事务；Redis 热状态（会话、控制、租约、控制总线、报告队列） | 工作区文件与容器生命周期 |
| Go 执行沙箱 | 工作区目录、Git 历史、`revision`、写栅栏水位、测试/开发容器与 PTY | 工作区文件写入与 `revision` 递增；Git 提交异步落盘 | 用户、演练状态、模型调用与计费 |
| Vue Web IDE | 当前标签页的视图状态与未提交编辑缓冲 | 无权威提交；所有写操作发往 Java | 业务状态、工作区磁盘、Docker |

关键规则：

- Go 不连接 PostgreSQL；浏览器不直连 Go 或 Docker。
- Java 只通过 Protobuf gRPC 调用 Go；Go 只通过受信 Unix Socket 代理向 Java 转发容器内 LLM 请求。
- Go 的 `revision` 是内容版本；Java 的 Redis `generation` 是页面控制代次，并作为 Go 写栅栏 `fenceEpoch` 传入。两者不可合并。

## 运行拓扑

```text
Browser (Vue 3 + Monaco + xterm)
   │ REST + SSE + WebSocket（HttpOnly Cookie、同源校验、X-Control-Token）
   ▼
Java 主后端 (Spring Boot 3) ──▶ PostgreSQL 17（业务事实）
   │        └────────────────▶ Redis（会话/控制/租约/PubSub/报告流）
   │ gRPC/Protobuf（X-RPC-Key）
   ▼
Go 执行节点 (Docker SDK)
   ├─ 工作区目录 + 独立 Git 目录
   ├─ L2 热测容器（只读 /opt/problems，禁网）
   └─ 常驻开发容器（静态 internal 网络 + LLM 代理 UDS）
```

## 技术选型

- **Java**：Spring Boot 3、Spring `JdbcClient` + 手写 SQL、Flyway、Spring Data Redis、LangChain4j（仅模型协议与流式适配）、虚拟线程。不引入 ORM、消息中间件或额外工作流引擎。
- **Go**：标准库 + Docker SDK + gRPC。工作区与容器执行逻辑保持在单一执行平面。
- **前端**：Vue 3 + TypeScript + Vite、Tailwind v4、Reka UI、Pinia、TanStack Vue Query；Monaco 与 xterm 按需加载。
- **部署**：`compose.yaml` 提供 PostgreSQL 17 与 Redis；Go 沙箱与 Java 由本地脚本启动；Docker 必须处于 Linux containers 模式。

## AI 角色与费用边界

| 角色 | 模型配置来源 | 数据与权限 | 费用归属 |
|---|---|---|---|
| Copilot / 子代理 / BTW / 上下文压缩 | 用户个人模型配置 | 当前演练的可编辑文件、受控测试、个人 Skill、受控 Web 检索 | `PERSONAL` |
| 面试官 | 管理员发布的 `INTERVIEWER` 平台配置 | 公开题面、最近问答、最近受控测试事实；无写工具 | `PLATFORM` |
| 评测官 | 管理员发布的 `EVALUATOR` 平台配置 | 冻结测试事实、可编辑源码快照、协作轨迹；无写工具 | `PLATFORM` |

平台角色解析失败时返回不可用，不回退到用户个人 Key。所有用量写入文本账本，不提供管理员查看用户代码或明文 Key 的入口。

## 状态与标识总览

- 演练：`READY → ACTIVE → ENDED`；阶段 `BASE → CHALLENGE`。
- 测试运行：`RUNNING`，终态 `PASSED`、`FAILED`、`COMPILE_ERROR`、`TIMEOUT`、`CANCELLED`、`ERROR`。
- 命令运行：`RUNNING`，终态 `EXITED`、`TIMEOUT`、`CANCELLED`、`ERROR`。
- Copilot 任务：`RUNNING`、`WAITING_APPROVAL`、`COMPLETED`、`CANCELLED`、`FAILED`、`INTERRUPTED`；任务类型 `MAIN` / `SUBAGENT`。
- 评价报告：`QUEUED → RUNNING → READY | FAILED`。
- `revision` 标识工作区内容版本；`contentSha256` 标识单文件内容；`generation` / `fenceEpoch` 标识页面授权窗口。

状态枚举的权威约束在数据库 CHECK、`sandbox.proto` 与 Service 状态转移中；本文不复述可调参数。

## 关键源码入口

- Java：`backend/server/src/main/java/ai/codecraft/`（`auth`、`exercise`、`copilot`、`ai`、`model`、`redis`、`sandbox`、`skill`）
- Go：`backend/sandbox/internal/`（`workspace`、`runner`、`server`）
- 前端：`frontend/src/`（`views`、`components`、`lib`、`stores`、`router.ts`）
- 跨端契约：`backend/proto/sandbox.proto`
- 数据库基线：`backend/server/src/main/resources/db/migration/V1__init.sql`
- 决策记录：`docs/adr/0001-copilot-application-owned-loop.md`、`docs/adr/0009-persistence-and-schema-boundaries.md`
