# CodeCraft-AI

面向 AI 结对编程面试的工程演练与评估平台：Java 主后端负责业务状态、授权与 AI 编排；Go 执行服务负责私有工作区存储与 Docker 隔离运行；Vue 3 提供 Web IDE。

- **开发导读与权威索引**：[docs/README.md](docs/README.md)
- **核心概念对照**：[术语表](GLOSSARY.md)
- **验收证据台账**：[docs/verification-evidence-ledger.md](docs/verification-evidence-ledger.md)

> 当前文档状态：`docs/design/*` 与 `docs/verification-evidence-ledger.md` 为 CURRENT，`docs/adr/0002~0008` 为 SUPERSEDED，`docs/evolution/08-v3-refactor.md` 为 HISTORICAL；只信 CURRENT 文档。运行 `node scripts/verify.mjs --docs` 检查文档一致性。

## 环境要求

- JDK 21、Go 1.26、Node 24.9、npm 11.6
- Maven：统一使用仓库自带 `./backend/server/mvnw` / `mvnw.cmd`（`scripts/dev.mjs` 与 `scripts/verify.mjs` 均通过它调用 Maven）
- Docker Desktop / Docker Engine（**Linux containers** 模式）与 Docker Compose

## 快速启动

1. 复制 `.env.example` 为 `.env`，按注释填写 `POSTGRES_PASSWORD`、`BOOTSTRAP_ADMIN_PASSWORD` 等；`.env` 由脚本按字面量解析，**不要 `source .env`**。
2. 安装依赖并生成契约：

```bash
npm --prefix frontend ci
node scripts/generate-proto.mjs
```

3. 一键启动 PostgreSQL、Redis、Go 沙箱、Java 后端与 Vite：

```bash
node scripts/dev.mjs
```

4. 打开 http://localhost:5173（固定使用 `localhost`，避免 Cookie/CSRF 跨源问题）。

> 题包由 `ProblemCatalog` 扫描 `problems/<id>/problem.json` 自动发现，无需发布脚本。

> **体验提示**：
> - 数据库与 Go 工作区数据保存在 Docker 具名卷中，**不要用 `docker compose down -v` 处理启动问题**。
> - 首次启动会按 `.env` 创建管理员；登录后先改密，再到平台角色页面配置 INTERVIEWER 与 EVALUATOR 模型；普通用户在设置页配置个人模型后即可开始演练。
> - Copilot 联网检索需要 `COPILOT_WEB_API_KEY`（Tavily），配置后重启 Java。

## 常用验证

```bash
# 文档与静态边界检查（不依赖 Java/Go/前端构建）
node scripts/verify.mjs --docs

# 按模块定向测试
npm --prefix frontend run typecheck
npm --prefix frontend run lint
npm --prefix frontend run test:unit
go -C backend/sandbox test ./...
./backend/server/mvnw.cmd -f backend/server/pom.xml -q validate
```

完整收口使用 `node scripts/verify.mjs --quick`（仅在当前基线可编译时；失败项如实报告）。真实 Docker/跨服务证据按 [验收证据台账](docs/verification-evidence-ledger.md) 的命令执行，并区分实测与未测。
