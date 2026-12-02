# 34: 修复脚本安全/孤儿进程、compose 孤立内网与 CI workflow 断链

**What to fix:** 修复 `compose.yaml` 中 `codecraft_sandbox_internal` 无服务挂载不被自动创建、硬编码弱密码与 PG 版本降级问题；修复 `scripts/{dev,build-runner,generate-proto,verify}.mjs` 的 `shell: true`（`DEP0190` 与 `SANDBOX_RUNNER_IMAGE` 注入风险）、Windows SIGINT 孤儿进程、`docker compose up -d --wait`、`mvnw` 调用、fail-closed 体积门禁及 `runner/*.java` 编译检查；更新 `.github/workflows/tracer.yml` 移除已删脚本引用。

**Blocked by:** 11

**Status:** done

**Source:** Standards & Spec review of ticket 11

## Acceptance Criteria
- [x] `compose.yaml` 移除硬编码弱密码（恢复 `${POSTGRES_PASSWORD:?}` 或仅由本地 `.env` 注入），对齐 Postgres 版本，并确保 `codecraft_sandbox_internal`（`internal: true`）在 `dev.mjs` 或 Go 启动时自动创建可用
- [x] `scripts/*.mjs` 移除对 `.exe` 命令不必要的 `shell: true`（消除 Node `DEP0190` 警告与 `SANDBOX_RUNNER_IMAGE` 命令注入），统一使用仓库 `mvnw`/`mvnw.cmd`
- [x] `scripts/dev.mjs` 在 `docker compose up -d --wait` 就绪后再起 Java，修复 Windows/POSIX 停机时正确终止子进程树（不留孤儿进程）并正确解析 `.env` 单引号与空格
- [x] `scripts/verify.mjs` 对 `indexHtml.match` 改为 fail-closed，补充 `runner/*.java` 编译检查与修正步骤标题
- [x] 更新 `.github/workflows/tracer.yml`（或其他 CI 配置）不再引用已删的 `generate-proto.sh`、`test-tracer.mjs` 与不存在的 `verify.mjs --all`
- [x] `node scripts/verify.mjs --quick --build` 通过且无 `DEP0190` 警告
- [x] 在 quick lane 之前运行 `node scripts/verify.mjs --docs`；该入口只使用 Node 内置模块，不依赖 Java/Go/npm/Docker，红基线也能通过
- [x] CI 对 `docs/**/*.md` 变更不再完全跳过：至少运行 `--docs` lane
- [x] 保留 `--docs` 入口，不新增第 5 个顶层脚本（`scripts/*.mjs` 仍为 4 个）

**Docs impact:** CURRENT update: `README.md`（Maven 调用方式）；`AGENTS.md` 与 `docs/agents/*` 已核对无需改动；`scripts/verify.mjs --docs` 入口保留。

## References
- `compose.yaml:3,7,20-22,34-36`
- `scripts/{dev.mjs,build-runner.mjs,generate-proto.mjs,verify.mjs}`
- `.github/workflows/tracer.yml`

## Comments

- **实现摘要**：
  - `compose.yaml`：`postgres:17-alpine` 对齐 PG17；`POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?...}` 移除默认弱口令（仅由未跟踪 `.env` 或进程环境注入）。`sandbox_internal` 无 compose service 挂载，保留声明并注明由 Go `DockerPool.ensureInternalNetwork` 在启动/创建开发容器前自动创建（缺失即建，已存在但 `internal=false` 时拒绝挂载）；`dev.mjs` 在 `docker compose up -d --wait` 健康后才启动 Go/Java/Vite。
  - `scripts/{build-runner,generate-proto,dev,verify}.mjs`：删除所有 Node `shell: true`；`docker`/`go`/`protoc`/`javac` 直接 spawn；Windows 仅对 `npm`/`mvnw.cmd` 使用 `cmd.exe /d /s /c`（参数为常量，无拼接注入面），Maven 统一仓库 `mvnw`/`mvnw.cmd`。`SANDBOX_RUNNER_IMAGE` 不再经 shell 拼接。
  - `scripts/dev.mjs`：`--wait` 就绪后启动服务；POSIX 子进程 `detached` 成进程组，停机时组级 SIGTERM→3s 后 SIGKILL；Windows 用 `taskkill /T`→`/F`，二次 Ctrl+C 立即强杀；`.env` 解析支持单/双引号（保留引号内空格与 `#`）、未加引号内部空格、行尾注释、CRLF，进程环境优先。
  - `scripts/verify.mjs`：入口 chunk 正则未命中或文件缺失即失败退出；新增 `runner/*.java` 的 `javac --release 21` 编译检查（按 `runner/Dockerfile` 的 `JUNIT_VERSION` 从本地 Maven 仓库取 JUnit Platform 类路径）；修正 Go/runner 步骤标题；`--docs` 早退分支保持在 quick lane 之前。
  - CI：`tracer.yml` 移除 `generate-proto.sh`、`test-tracer.mjs`、`verify.mjs --all` 引用，quick 前增加 `--docs`，heavy 改为 `--build`；新增 `docs.yml`，使 `docs/**/*.md` 与 CURRENT 文档变更也触发 `--docs`。README 同步 Maven 调用方式。
- **验证（Windows 11 / Node 24.9.0 / JDK 21.0.11 / Go 1.26.5，2026-12-02）**：
  - `node scripts/verify.mjs --quick --build`：**exit 0**。Java `./mvnw -q test`（Checkstyle+单测）、L2 runner `javac`、`go test ./...`、`go vet ./...`、前端 typecheck/lint/unit（5 文件 15 用例）/build 全部通过；入口 chunk `index-DHsTBebZ.js` 136.1 KB（≤300 KB）；生产 LOC 19,330（≤23,000）；输出中 `DEP0190` 0 次（`grep -c DEP0190`）。
  - 合并 `feat/refactor-v3-fixes`（`54ba687`）后复跑：`node scripts/verify.mjs --quick --build` **exit 0**（`ALL VERIFICATION CHECKS PASSED`，入口 chunk `index-BVos_50A.js` 136.6 KB，生产 LOC 19,758，`DEP0190` 0 次；前端 9 文件 32 用例）；`node scripts/verify.mjs --docs` exit 0（`0 error(s), 26 docs scanned`）。
  - `node scripts/verify.mjs --docs`：**exit 0**，`0 error(s), 26 docs scanned`；`node scripts/verify.mjs --docs --quick --build` 0 秒退出，证明 docs 早退分支在 quick lane 之前。
  - `.env` 解析断言：直接 `import { parseEnvFile } from './scripts/dev.mjs'`，单引号含空格/`#`、双引号、未引号内部空格、行尾注释、CRLF、空值、进程环境优先全部通过；无 `POSTGRES_PASSWORD` 时 `node scripts/dev.mjs` 以 exit 1 拒绝启动。
  - 进程树终止断言（Windows）：父进程派生孙进程后 `killProcessTree(parent, { force: true })`，`taskkill /T /F` 后孙进程确认消失。
  - `POSTGRES_PASSWORD=... docker compose config`：输出 `postgres:17-alpine` 且密码仅来自注入值；未设置时按 `${POSTGRES_PASSWORD:?...}` 报错。`python yaml.safe_load` 校验 `compose.yaml`、`tracer.yml`、`docs.yml` 通过。
  - Go `internal/runner` 的 `ensureInternalNetwork` 单测（缺失时创建、已有 internal 复用、`internal=false` 拒绝、并发创建）随 `go test ./...` 通过；真实 Docker 证据见票 24 Comments。
- **未运行/边界（如实记录）**：
  - 未实跑完整 `node scripts/dev.mjs` 全栈（会在宿主机启动 PG/Redis 与长驻 Go/Java/Vite）；`--wait` 顺序、`.env` 解析与孤儿清理以独立断言+静态检查覆盖。
  - 未在 GitHub Actions 实跑 `tracer.yml`/`docs.yml`；触发条件与 YAML 语法仅做静态校验。
  - 本机无 `protoc`，未实跑 `node scripts/generate-proto.mjs`；CI 中已移除依赖 protoc 的生成/漂移步骤（生成的 Go 绑定仍为提交产物，Java stub 由 Maven compile 从 proto 重新生成）。
  - 未实跑 `node scripts/build-runner.mjs` 镜像构建（本次未改 Dockerfile；注入面已由去除 shell 消除）。
