# 21: 修复 Go 工作区并发/错误规范违规与前端 IDE 生命周期/状态边界

**What to fix:** 修复 Go `git_worker.go` channel 关闭竞态与 `context.Background()` 滥用、全链路 `ctx` 透传、吞错误与 `scanWorkspaceLocked` 未使用 `os.OpenRoot`；修复前端 `stores/workspace.ts`、`MonacoEditor.vue`、`WorkspaceView.vue`、`DashboardView.vue` 的生命周期泄漏、保存重入、SSE 边界校验、命名路由与可访问性问题。

**Blocked by:** 04

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 04

## Acceptance Criteria
- [ ] `git_worker.go` 消除放锁后向已关闭 channel 发送的 panic 竞态，并透传 `ctx` 替代 `context.Background()`
- [ ] `workspace/manager.go` 与 `grpc_server.go` 透传 gRPC `ctx`，不再吞掉 `root.Close()`/`git.Flush()`/`SyncExternalChanges` 错误，`ReadFile` 用 `%w` 包装错误，`scanWorkspaceLocked` 基于 `os.OpenRoot` 遍历，`main.go` 校验 `strconv.Atoi`
- [ ] 前端 `stores/workspace.ts`：`saveCurrentFile` 与 `ensureSaved` 处理在途 `saving` 重入合并（等待在途保存并在新编辑后重存）；`openFile` 增加异步归属校验；SSE 载荷做运行时结构校验不再裸 `as`；停止将 `controlToken` 持久化到 `sessionStorage`
- [ ] `MonacoEditor.vue` 与 `WorkspaceView.vue` 异步 `onMounted` 补齐卸载守卫防止早卸载泄漏 Monaco/`EventSource`，`loadAll` 透传 `AbortSignal`，补齐 `WorkspaceView` handler `try/catch`
- [ ] `DashboardView.vue` 与 `WorkspaceView.vue` 改用命名路由并补齐纯图标按钮与 `<select>` 的 `aria-label`/`<label>`
- [ ] Go `go test -race ./...` 与前端 `typecheck`/`lint`/`test:unit` 通过（新增卸载清理与在途保存竞态单测）

## References
- `backend/sandbox/cmd/sandbox/main.go:29`、`backend/sandbox/internal/workspace/{git_worker.go,manager.go}`、`backend/sandbox/internal/server/grpc_server.go`
- `frontend/src/{stores/workspace.ts,components/MonacoEditor.vue,views/WorkspaceView.vue,views/DashboardView.vue}`
- `backend/AGENTS.md`、`frontend/AGENTS.md`

## Comments
