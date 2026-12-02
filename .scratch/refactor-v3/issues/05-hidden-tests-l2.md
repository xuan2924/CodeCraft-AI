# 05: 跑隐藏测试（L2 热测容器）

**What to build:** 用户点运行测试，先强制保存，再由该演练独占的热测容器（Unix Socket 收源码、常驻 `JavaCompiler`、AppCDS Fork JUnit 子 JVM）执行，前端展示用例结果与 `compileMs` / `testMs`；遇到 `while(true)`、`System.exit` 或泄漏线程后容器能干净恢复。

**Blocked by:** 04

**Status:** ready-for-agent

- [ ] 运行前 `ensureSaved()`，测试针对的是已保存 revision
- [ ] 热测容器按演练独占，不跨用户复用；测试只从只读题库载入
- [ ] `while(true)` 超时被杀、`System.exit`、泄漏线程三种情况后下一次运行结果正确（真实 Docker 实跑，单独记录）
- [ ] 编译错误返回可读诊断
- [ ] 15 分钟空闲驱逐、节点并发信号量、按 `codecraft.managed=true` 清扫孤儿均有测试
- [ ] 记录真实 P50 / P95，未测则标“未测”

## Review scope

- Commits：`166335c`（runner 镜像部分）、`47e8c04`（execution 部分）、`7722c9e`（TestResultsPane）
- 路径：runner 镜像目录、`backend/sandbox/internal/execution/`、`frontend/src/components/TestResultsPane.vue`

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Go：`go test -v ./...` & `go vet ./...` 通过，但 `codecraft.local/sandbox/internal/runner` 为 `[no test files]`（零单测）。
  - Java/Frontend：`mvn test`、`npm run typecheck/lint/test:unit` 通过（无 `TestResultsPane.vue` 单测）。
- **真实 Docker 实跑（Docker 29.4.0）**：
  - `node scripts/build-runner.mjs` **失败（exit code 1）**：构建在 `runner/Dockerfile:16`（步骤 `[5/7]` 编译与 AppCDS 归档阶段）中止，且步骤 `[2/7]` 的 `apt-get install maven` 额外拉入了 `openjdk-11-jre-headless`、`> /dev/null` 隐藏了具体错误输出。
  - 因 runner 镜像无法构建，`while(true)`、`System.exit`、泄漏线程容器恢复与真实 P50/P95 耗时均为 **未测（被镜像构建失败阻塞）**。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **隐藏测试泄露边界违规** — `runner/Dockerfile:13` + `docker_pool.go:388,406-410`：`COPY problems /opt/problems` 全局可读，且开发容器复用同一镜像未遮蔽 `/opt/problems`，候选人可直接读隐藏测试。
2. **Go 数据竞争与并发泄露** — `docker_pool.go:131,155,218,492,498` & `292-358,363-435`（`backend/AGENTS.md` Go 并发）：`mc.lastUsed` 跨锁读写数据竞争；`ensureTestContainer`/`ensureDevContainer` 放锁建容器并盲覆写 map，并发泄漏容器与槽位。
3. **Go Context 透传、错误吞没与未确认即释放槽位** — `docker_pool.go:98,200,378,456-460,525-581`、`types.go:47`、`grpc_server.go:75,232,240,323`：`Ready()` 缺 `ctx`；`sendUnixTestRequest` 不监听 `ctx.Done()` 导致 `StopExecution` 无法即时中断热测；`destroyContainer` 吞掉 `ContainerRemove` 错误仍 `releaseSlot()`；导出符号缺注释、多处裸返 `err` 未 `%w`。
4. **同文件事务红线** — `ExerciseService.java:130,144`（测试链路 L368-459 未包 `@Transactional` 合规，但 `create()` 违规）。
5. **Runner 进程/流未用 `finally` 释放 & 输出协议可伪造** — `HotTestDaemon.java:116,129,135,238-282,354-365`：异常/中断未销毁关闭子进程与流；`outputBuf` 并发竞争；候选代码打印 `__CC_RESULT__:` 可伪造 `PASSED` 或致 `substring(0,-1)` 崩；超 256KB 截断结果行；`readNBytes` 未检短读。
6. **前端缺失值与 0 未区分 & a11y** — `TestResultsPane.vue:40,76,126`：`RUNNING`/缺失态展示 `0 ms` 而非 `-`；历史按钮缺 `type="button"` 与 `aria-current`。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Duplicated Code*：`HotTestDaemon.java:427-452` 与 `JunitForkRunner.java:113-138` 重复 JSON 转义。
- *Fragile Parsing*：`HotTestDaemon.java:329-341,385-420` 手写 `indexOf` 拆 JSON；`L171-195` 未阻候选代码写 `_tests/` 冲突。
- *Resource/Future Safety*：`ExerciseService.java:394-453` DB 异常时 `doneFuture` 永不完成致 `runTestSync().join()` 挂死；`docker_pool.go:272` `Close()` 重复调用 panic 且不等 `reaperLoop` 退出；`TestResultsPane.vue:106-113` 将 `SKIPPED` 渲染为红色失败图标。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `docs/design/workspace-and-sandbox.md`（旧 CAS Blob、`/opt/acceptance`、双镜像）与 L2 实现脱节；`backend/AGENTS.md`、`frontend/AGENTS.md` 旧规范待同步。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **核心机制零测试**：`internal/runner/` 无任何测试文件；15m 空闲驱逐、节点并发信号量、按 `codecraft.managed=true` 清扫孤儿均无单测（`DockerPool` 硬编码 `time.Now()` 与真实 Docker 客户端）。
2. **真实 Docker 实跑与性能未测**：`while(true)`、`System.exit`、泄漏线程恢复与 P50/P95 均未测（且 `runner/Dockerfile` 实测构建失败）。
3. **`problem.json` 动态配置未完整接入**：`docker_pool.go:322-326` 硬编码资源限制；`manager.go:298` 与 `HotTestDaemon.java:176` 硬编码 `src/main/java/`。
4. **`ensureSaved()` 竞态边界**：`workspace.ts:159-162` 在 `saving=true` 时未等待在途保存且保存中继续编辑仍返回 `true`。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- §5.1 旧 `internal/execution/`、`JavacEvidence`、单题 `Dockerfile`、`docker-images.mjs`、`seccomp.json` 已清除，但删除 20+ 旧测试后未重建；票面 `internal/execution/` 实际路径为 `internal/runner/`。

**(c) 实现有误 (Incorrect Implementation)**
1. **隐藏测试与参考答案泄露至开发容器（严重违反不变量 #1）**：`runner/Dockerfile:13` 将 `problems/` 打进共享镜像 `/opt/problems`，`docker_pool.go:388` 开发容器复用该镜像导致隐藏测试、`reference` 与 `CHALLENGE.md` 完全可读。
2. **AppCDS 实际失效且镜像构建失败**：`runner/Dockerfile:16` 实测构建失败；且 `HotTestDaemon.java:227-229` 将临时 `outDir` 前置到 `-cp` 首位破坏 AppCDS 前缀匹配，运行时也会静默失效。
3. **测试结果可被 stdout 伪造**：`HotTestDaemon.java:259-268` 从共享 stdout 解析 `__CC_RESULT__:`，候选代码打印伪造行后 `System.exit(0)` 可绕过测试。
4. **`DockerPool` 并发与槽位缺陷**：`evictIdle` 数据竞争且可能驱逐运行中容器；`ensureTestContainer` 无去重双建泄漏槽位；错误销毁与驱逐并发可双倍释放 `sem`。

**Summary:** Standards: 6 hard violations, 3 smell groups (worst: 开发容器复用含 `/opt/problems` 镜像泄露隐藏测试 + `HotTestDaemon` stdout 可伪造 `__CC_RESULT__:`); Spec: 4 missing/partial items, 4 incorrect implementations (worst: `runner/Dockerfile` 将 `problems/` 打进共享镜像泄露隐藏测试/答案且镜像本身构建失败).

**已建修复票**：`22-fix-runner-image-isolation-and-appcds-build.md`、`23-fix-hot-test-protocol-forgery-and-pool-safety.md`、`25-fix-docker-pool-concurrency-and-pty-lifecycle.md`。
