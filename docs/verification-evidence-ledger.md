# v3 验收证据台账

本台账是带日期的证据快照，记录可复现的验证命令、结果与证据来源，并明确区分“本地复跑”“CI 复跑”“历史实测记录”与“未测”。不保存 v2 的台账、实验数据或附录；v2 资料可由 tag `archive/interview-materials-v2` 恢复。v3 阶段规格、逐票记录与历史复盘已在收口后清退，可由合并提交 `75c3628` 恢复。

## 基线与环境

- **代码基线**：`b23a08c`（`chore/v3-post-closeout`，PR #2 的被验证 tip）；`master` 已合并 PR #1 的 `404c56e`，其中 `75cd618` 为冷缓存修复、`a467ef8` 为台账改动。
- **运行环境**：Windows 11；JDK 21.0.11（Temurin）；Go 1.26.5（windows/amd64）；Node 24.9.0；npm 11.6.0；Docker 29.4.0（Linux containers）；Vitest 4.1.12。
- **数据库**：Java 集成测试默认用临时 Docker 容器 `postgres:17`；`CODECRAFT_TEST_JDBC_URL` 可指向外部 PostgreSQL。

## 本地复跑（2026-12-02/03）

| 项目 | 命令 | 结果 | 证据路径/说明 |
|---|---|---|---|
| Java 单测与 Checkstyle | `cd backend/server && ./mvnw test` | **PASS**；148 tests，0 failures，0 errors，0 skipped；BUILD SUCCESS | `backend/server/target/surefire-reports/`；含 `SchemaCascadeIntegrationTest` 11 项，连接真实 PostgreSQL 17；V3 追加迁移承接约束，目标解析前失败的代理用量（如限流）以 protocol `UNKNOWN` 落库并有真实 PG17 断言；新增 `SchemaCascadeContainerIdTest` 3 项 |
| Go 单测 | `cd backend/sandbox && go test -count=1 ./...` | **PASS**；`cmd/sandbox`、`internal/runner`、`internal/server`、`internal/workspace` 全部通过 | 控制台输出；`internal/runner` 中真实 Docker 用例默认跳过 |
| Go 静态检查 | `cd backend/sandbox && go vet ./...` | **PASS**（exit 0，无输出） | 控制台输出 |
| 真实 Docker 隔离 | `cd backend/sandbox && CODECRAFT_REAL_DOCKER_TEST=1 go test -count=1 -run TestRealDockerDevContainerGitIsolationAndInternalNetwork -v ./internal/runner` | **PASS**（复审修复后复跑，2.52s）：`/workspace/.git` 不存在；PG/Redis/Java/公网探测全部 `BLOCKED` | 控制台输出；使用本机 `codecraft-runner:latest` |
| 前端类型检查 | `cd frontend && npm run typecheck` | **PASS** | `vue-tsc --noEmit` |
| 前端 Lint | `cd frontend && npm run lint` | **PASS** | `eslint .` |
| 前端单测 | `cd frontend && npm run test:unit` | **PASS**；16 个测试文件、72 个用例 | Vitest 控制台输出 |
| Runner 镜像构建 | `node scripts/build-runner.mjs` | **PASS**（exit 0；Docker 29.4.0，命中本机构建缓存） | 控制台输出；镜像 `codecraft-runner:latest` |
| 文档一致性 | `node scripts/verify.mjs --docs` | **PASS**；`0 error(s), 28 docs scanned` | 见下方“文档检查输出” |

### 文档检查输出

```text
[check-docs] 0 error(s), 28 docs scanned
```

## CI 复跑（2026-12-03）

| 项目 | 命令/来源 | 结果 | 证据路径/说明 |
|---|---|---|---|
| GitHub Actions heavy（冷缓存修复） | `gh workflow run tracer.yml --ref feat/refactor-v3-fixes -f scope=heavy` | **PASS**（`75cd618`，2m41s）：`--docs`、Java 全量（冷缓存拉取 `postgres:17` 的真实 PG17 集成测试）、Go 测试与 `vet`、前端 typecheck/lint/单测、生产构建、LOC 审计全部通过；入口 chunk 136.6 KB，生产 LOC 21,642 | <https://github.com/xuan2924/CodeCraft-AI/actions/runs/46925602510> |
| GitHub Actions heavy（补测 + UID 对齐） | `gh workflow run tracer.yml --ref chore/v3-post-closeout -f scope=heavy` | **PASS**（`b23a08c`，4m30s）：docs gate、Go `-race`、proto 生成漂移、runner 镜像构建、真实隔离、三题 Base/Challenge、Java 全量、前端、生产构建与 LOC 审计全部通过；入口 chunk 136.6 KB，生产 LOC 21,650 | <https://github.com/xuan2924/CodeCraft-AI/actions/runs/46931739774> |
| Go `-race`（Linux） | heavy step：`go test -race -count=1 ./...` | **PASS** | 同上 run |
| Proto 生成漂移 | heavy step：Maven 下载的 protoc + pinned `protoc-gen-go`/`protoc-gen-go-grpc` 重新生成后 `git diff --exit-code` | **PASS**（无 diff） | 同上 run |
| 三题 Base+Challenge 真 Docker | heavy step：`SANDBOX_CONTAINER_USER="$(id -u):$(id -g)" CODECRAFT_REAL_DOCKER_TEST=1 go test -run TestRealDocker` | **PASS**：cart-total 8/12、order-settlement 10/15、sliding-window 9/14；6 次总计 9.00s | 同上 run |
| Java 全量（修复后） | `cd backend/server && ./mvnw -q test` | **PASS**；148 tests，0 failures，0 errors，0 skipped（含新增 `SchemaCascadeContainerIdTest` 3 项） | `backend/server/target/surefire-reports/` |

本次修复：`SchemaCascadeIntegrationTest` 不再合并 stdout/stderr，只从 `docker run` 输出解析 64 位容器 ID，并新增 `SchemaCascadeContainerIdTest`；heavy 补测新增 Go `-race`、proto 漂移检查与三题真 Docker 回归，真实 Docker 测试通过 `SANDBOX_CONTAINER_USER` 对齐宿主 UID/GID。

## 历史实测记录（v3 收口期，票 Comments 已随票归档于 `404c56e`）

| 项目 | 命令/来源 | 记录结果 |
|---|---|---|
| L2 隔离回归 | v3 票 22（归档于 `404c56e`）：真实 Docker 下 `while(true)`、`System.exit(0)`、泄漏非守护线程三种用例后下一次测试正常 | **PASS**；超时用例 `TIMEOUT` 后下一次 8/8 通过 |
| L2 热测耗时 | v3 票 22（归档于 `404c56e`）：真实 Docker 29.4.0，20 次连续热运行，`--network none --memory 768m --pids-limit 128` | 子 JVM 测试 `testMs` **P50=196ms / P95=209ms**；进程内 `javac` **P50=78ms / P95=105ms**；端到端 socket `wallMs` **P50=305ms / P95=346ms** |
| 全量门禁 | v3 票 34（归档于 `404c56e`）：`node scripts/verify.mjs --quick --build` | **PASS**（exit 0）：Java/Go/前端/runner 编译通过；`DEP0190` 0 次；入口 chunk 与生产 LOC 均在预算内（具体值见当次输出，不在本台账固化） |

## 未测项（已明确原因与复现入口）

| 项目 | 状态 | 原因 | 复现入口 |
|---|---|---|---|
| 浏览器静置 60s 空闲请求数 | **未测** | 缺少浏览器自动化与网络抓包脚本；`--quick` 不启动浏览器 | 启动 `node scripts/dev.mjs` 后打开工作台，用浏览器 DevTools Network 或 Playwright 记录 60s 内请求数；预期除 SSE 外无轮询 |
| 端到端单文件保存延迟 | **未测** | 没有前端到 Java 到 Go 的计时基准脚本 | 在真实工作台保存单文件时记录 `PUT /api/exercises/{id}/files/save` 的客户端与服务端耗时；或在 Go 层对 `ApplyBatch` 做基准 |
| 本地最终 `--quick --build` 全量复跑 | **未完成（本地）** | 复审修复后的本地统一门禁在 Java 阶段因宿主内存不足被中止；等价的 CI heavy `node scripts/verify.mjs --build` 已在 `b23a08c` 全绿（见“CI 复跑”），本地 Java 全量 148/148 已通过 | 在内存充足时于仓库根目录重跑 `node scripts/verify.mjs --quick --build` |
| 完整 `node scripts/dev.mjs` 全栈 | **未测** | 会在宿主机启动 PostgreSQL/Redis 与长驻 Go/Java/Vite；本次只做模块级验证 | 配置未跟踪 `.env` 后运行 `node scripts/dev.mjs` |

## 复现约定

- 所有命令均在仓库根目录或标注的子目录执行；Java 使用仓库自带 `mvnw`/`mvnw.cmd`，不依赖全局 Maven。
- 真实 Docker 证据需要 Linux containers 模式、`codecraft-runner:latest` 镜像，以及可用的 `codecraft_sandbox_internal` 网络（Go 会自动创建或校验）。
- Linux 宿主上的真实 Docker 测试需设置 `SANDBOX_CONTAINER_USER="$(id -u):$(id -g)"`，使容器与宿主进程 UID/GID 对齐；否则 bind mount 的工作区不可读、HotTestDaemon 的 Unix Socket 不可连接。
- 含密钥的 `.env` 不进入仓库；台账不记录任何真实密钥或令牌。
- 新的实测结果应更新本台账并注明日期、环境与基线 commit；未运行的项目保持“未测”，不用替身结果替代真实环境结论。
