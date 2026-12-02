# 24: 修复开发容器直挂 .git/ 导致宿主机 RCE 风险、内网缺失与控制权踢断

**What to fix:** 将 Go 本地 Git 仓库元数据（`.git` 目录）移出 bind-mount 到开发容器的 `/workspace` 目录（使用独立 `GIT_DIR` + `GIT_WORK_TREE`），彻底杜绝开发容器读取或篡改 `.git/config`/hooks 进而触发宿主机命令执行；确保静态 `codecraft_sandbox_internal` 网络在启动或 Go 初始化时自动存在；在多标签页控制权被接管或演练 `ENDED` 时主动踢断旧标签页已建立的 PTY WebSocket。

**Blocked by:** 06

**Status:** ready-for-agent

**Source:** Spec review of ticket 06

## Acceptance Criteria
- [ ] 工作区 Git 仓库元数据存放于工作区挂载目录之外（如 `<dataDir>/git/<exerciseId>.git` 并通过 `GIT_DIR`/`GIT_WORK_TREE` 操作），开发容器 `/workspace` 内完全不存在 `.git/`，真实 Docker 容器内 `ls -la /workspace/.git` 失败
- [ ] `compose.yaml` 或 Go `DockerPool` 启动时确保 `codecraft_sandbox_internal`（`internal: true`）网络自动就绪；真实 Docker 实测开发容器连 PG/Redis/Java 控制面全部失败
- [ ] `takeoverControl` 与 `ExerciseService.end()` 通过 `ControlBus` 广播踢断旧标签页或已结束演练的活跃 PTY WebSocket 连接，并向前端给出明确断开/重建提示
- [ ] 补齐确定性测试验证：工作区 `.git/` 位于挂载目录外、控制权抢占后旧 PTY 连接被服务端断开

## References
- `backend/sandbox/internal/workspace/{manager.go:193,git_worker.go}`
- `backend/sandbox/internal/runner/docker_pool.go:407`
- `compose.yaml:34-36`
- `backend/server/src/main/java/ai/codecraft/exercise/TerminalWsHandler.java`
- 不变量 #1、#3、#6（`.scratch/refactor-v3/spec.md`）

## Comments
