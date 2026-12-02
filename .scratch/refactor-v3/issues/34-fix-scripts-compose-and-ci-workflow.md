# 34: 修复脚本安全/孤儿进程、compose 孤立内网与 CI workflow 断链

**What to fix:** 修复 `compose.yaml` 中 `codecraft_sandbox_internal` 无服务挂载不被自动创建、硬编码弱密码与 PG 版本降级问题；修复 `scripts/{dev,build-runner,generate-proto,verify}.mjs` 的 `shell: true`（`DEP0190` 与 `SANDBOX_RUNNER_IMAGE` 注入风险）、Windows SIGINT 孤儿进程、`docker compose up -d --wait`、`mvnw` 调用、fail-closed 体积门禁及 `runner/*.java` 编译检查；更新 `.github/workflows/tracer.yml` 移除已删脚本引用。

**Blocked by:** 11

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 11

## Acceptance Criteria
- [ ] `compose.yaml` 移除硬编码弱密码（恢复 `${POSTGRES_PASSWORD:?}` 或仅由本地 `.env` 注入），对齐 Postgres 版本，并确保 `codecraft_sandbox_internal`（`internal: true`）在 `dev.mjs` 或 Go 启动时自动创建可用
- [ ] `scripts/*.mjs` 移除对 `.exe` 命令不必要的 `shell: true`（消除 Node `DEP0190` 警告与 `SANDBOX_RUNNER_IMAGE` 命令注入），统一使用仓库 `mvnw`/`mvnw.cmd`
- [ ] `scripts/dev.mjs` 在 `docker compose up -d --wait` 就绪后再起 Java，修复 Windows/POSIX 停机时正确终止子进程树（不留孤儿进程）并正确解析 `.env` 单引号与空格
- [ ] `scripts/verify.mjs` 对 `indexHtml.match` 改为 fail-closed，补充 `runner/*.java` 编译检查与修正步骤标题
- [ ] 更新 `.github/workflows/tracer.yml`（或其他 CI 配置）不再引用已删的 `generate-proto.sh`、`test-tracer.mjs` 与不存在的 `verify.mjs --all`
- [ ] `node scripts/verify.mjs --quick --build` 通过且无 `DEP0190` 警告
- [ ] 在 quick lane 之前运行 `node scripts/verify.mjs --docs`；该入口只使用 Node 内置模块，不依赖 Java/Go/npm/Docker，红基线也能通过
- [ ] CI 对 `docs/**/*.md` 变更不再完全跳过：至少运行 `--docs` lane
- [ ] 保留 `--docs` 入口，不新增第 5 个顶层脚本（`scripts/*.mjs` 仍为 4 个）

**Docs impact:** CURRENT update: `AGENTS.md`、`README.md`、`docs/agents/*`、`scripts/verify.mjs`

## References
- `compose.yaml:3,7,20-22,34-36`
- `scripts/{dev.mjs,build-runner.mjs,generate-proto.mjs,verify.mjs}`
- `.github/workflows/tracer.yml`

## Comments
