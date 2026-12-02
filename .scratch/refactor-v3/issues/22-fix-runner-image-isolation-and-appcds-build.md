# 22: 修复共享 Runner 镜像泄露隐藏测试、Dockerfile 构建失败与 AppCDS 失效

**What to fix:** 彻底分离隐藏题库与开发容器镜像（禁止将 `problems/` 打入开发容器可访问的共享镜像，仅对离线热测容器以只读卷挂载 `/opt/problems`）；修复 `runner/Dockerfile:16` 在真实 Docker 中构建失败（`node scripts/build-runner.mjs` 退出码 1）及 `apt-get install maven` 拉入 `openjdk-11` 问题；修复 `HotTestDaemon` 将临时 `outDir` 前置到 `-cp` 首位导致 AppCDS 静默失效的问题，并补齐真实 Docker L2 隔离与性能验证。

**Blocked by:** 05, 06

**Status:** ready-for-agent

**Source:** Standards & Spec review + Real Docker build verification of tickets 05, 06

## Acceptance Criteria
- [ ] 移除 `runner/Dockerfile:13` 的 `COPY problems /opt/problems`（或拆分为无题库开发镜像与只读挂载题库的离线热测容器），验证开发容器内完全看不到隐藏测试、`reference/` 与 `CHALLENGE.md`
- [ ] 修复 `runner/Dockerfile`：`node scripts/build-runner.mjs` 在真实 Docker 下构建成功（不拉入冲突 JDK 11，打包 JAR 供 `-Xshare:dump` 使用，不再吞掉构建日志）
- [ ] 修复 `HotTestDaemon.java:227-229` 的子 JVM `-cp` 顺序，使 AppCDS 共享归档前缀与 dump 阶段一致（`junit.jar` + runner JAR 在前，临时 `outDir` 在后），并用 `-Xlog:cds` 验证归档真实命中
- [ ] 在真实 Docker 中执行并记录 L2 回归证据：`while(true)` 超时被杀、`System.exit(0)`、泄漏非守护线程三种用例后下一次测试正常通过，记录真实单测 P50/P95 耗时（目标 ≤ 250ms）

## References
- `runner/Dockerfile:5-29`
- `runner/HotTestDaemon.java:227-229`
- `backend/sandbox/internal/runner/docker_pool.go:388,406-410`
- 不变量 #1、#6（`.scratch/refactor-v3/spec.md`）

## Comments
