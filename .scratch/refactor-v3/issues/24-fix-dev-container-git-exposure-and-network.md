# 24: 修复开发容器直挂 .git/ 导致宿主机 RCE 风险、内网缺失与控制权踢断

**What to fix:** 将 Go 本地 Git 仓库元数据（`.git` 目录）移出 bind-mount 到开发容器的 `/workspace` 目录（使用独立 `GIT_DIR` + `GIT_WORK_TREE`），彻底杜绝开发容器读取或篡改 `.git/config`/hooks 进而触发宿主机命令执行；确保静态 `codecraft_sandbox_internal` 网络在启动或 Go 初始化时自动存在；在多标签页控制权被接管或演练 `ENDED` 时主动踢断旧标签页已建立的 PTY WebSocket。

**Blocked by:** 06

**Status:** done

**Source:** Spec review of ticket 06

## Acceptance Criteria
- [x] 工作区 Git 仓库元数据存放于工作区挂载目录之外（如 `<dataDir>/git/<exerciseId>.git` 并通过 `GIT_DIR`/`GIT_WORK_TREE` 操作），开发容器 `/workspace` 内完全不存在 `.git/`，真实 Docker 容器内 `ls -la /workspace/.git` 失败
- [x] `compose.yaml` 或 Go `DockerPool` 启动时确保 `codecraft_sandbox_internal`（`internal: true`）网络自动就绪；真实 Docker 实测开发容器连 PG/Redis/Java 控制面全部失败
- [x] `takeoverControl` 与 `ExerciseService.end()` 通过 `ControlBus` 广播踢断旧标签页或已结束演练的活跃 PTY WebSocket 连接，并向前端给出明确断开/重建提示
- [x] 补齐确定性测试验证：工作区 `.git/` 位于挂载目录外、控制权抢占后旧 PTY 连接被服务端断开

## References
- `backend/sandbox/internal/workspace/{manager.go:193,git_worker.go}`
- `backend/sandbox/internal/runner/docker_pool.go:407`
- `compose.yaml:34-36`
- `backend/server/src/main/java/ai/codecraft/exercise/TerminalWsHandler.java`
- 不变量 #1、#3、#6（`.scratch/refactor-v3/spec.md`）

## Comments
- **实现摘要**：
  - Go 工作区与 Git 隔离（`backend/sandbox/internal/workspace/{manager.go,git_worker.go}`）：将 Git 元数据迁移至 `<dataDir>/git/<exerciseId>.git`，所有 `git init/config/add/status/commit/log/show/checkout` 均通过清理继承 `GIT_*` 环境变量后的 `GIT_DIR` + `GIT_WORK_TREE` 执行，`copyDir` 同时跳过 `.git` 目录，挂载到开发容器 `/workspace` 的目录内零 `.git/` 暴露；`Delete()` 同步清理 `<dataDir>/git/<exerciseId>.git`。
  - 静态内网自动就绪（`backend/sandbox/internal/runner/docker_pool.go`）：`DockerPool` 在启动与创建开发容器前调用 `ensureInternalNetwork`，缺失时自动创建 `codecraft_sandbox_internal`（`driver=bridge, internal=true`），已存在但 `internal=false` 时 fail-closed 拒绝挂载。
  - 控制权踢断与演练结束清理（`ExerciseService.java`、`TerminalWsHandler.java`、`TerminalPane.vue`）：`takeoverControl` 广播 `CONTROL_TAKEN(generation)`、`end()`/`delete()` 在事务提交后广播 `EXERCISE_ENDED`；`TerminalWsHandler` 监听 `ControlBus` 后向匹配会话发送 `kicked` JSON 提示帧并主动以 `4001`/`4002` 关闭 WebSocket 及 gRPC PTY 流；前端 `TerminalPane.vue` 展示明确的断开原因与重连指引。
- **确定性单元/替身测试**：
  - Go（`go vet ./...; go test -count=1 ./...`）：`internal/workspace`、`internal/runner`（含 `fakeNetworkClient` 测试）、`internal/server` 全绿通过（新增 `git_isolation_test.go`、`internal_network_test.go`）。
  - Java（`mvn test`）：Checkstyle 0 违规，52/52 用例通过（新增 `TerminalControlKickTest` 覆盖 `CONTROL_TAKEN` 按 `fenceEpoch < generation` 精确踢断、`EXERCISE_ENDED` 全踢断及 `ExerciseService` 广播）。
  - Frontend（`npm run typecheck; npm run lint; npm run test:unit`）：全部通过（3 files / 10 tests）。
- **真实 Docker 实测（Docker 29.4.0 + `codecraft-runner:latest`）**：
  - `$env:CODECRAFT_REAL_DOCKER_TEST="1"; go test -count=1 -v -run TestRealDockerDevContainerGitIsolationAndInternalNetwork ./internal/runner/...` 通过（15.29s）：
    - `docker network inspect codecraft_sandbox_internal` 确认自动创建且 `Internal=true Driver=bridge`。
    - 真实容器内 `ls -la /workspace/pom.xml && ls -la /workspace/.git` 返回 `exit=2`，`/workspace/pom.xml` 正常可见且 stderr 为 `ls: cannot access '/workspace/.git': No such file or directory`。
    - 真实容器内 `curl -sS --connect-timeout 2` 探测 `postgres:5432`、`172.17.0.1:5432`、`host.docker.internal:5432`、`127.0.0.1:5432`、`redis:6379`、`172.17.0.1:6379`、`host.docker.internal:6379`、`127.0.0.1:6379`、`172.17.0.1:8080`、`host.docker.internal:8080`、`127.0.0.1:8080`、`1.1.1.1:443` 全部 `BLOCKED`（全部连接失败）。
