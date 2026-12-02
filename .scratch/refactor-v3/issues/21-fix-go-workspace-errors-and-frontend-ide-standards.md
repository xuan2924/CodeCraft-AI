# 21: 修复 Go 工作区并发/错误规范违规与前端 IDE 生命周期/状态边界

**What to fix:** 修复 Go `git_worker.go` channel 关闭竞态与 `context.Background()` 滥用、全链路 `ctx` 透传、吞错误与 `scanWorkspaceLocked` 未使用 `os.OpenRoot`；修复前端 `stores/workspace.ts`、`MonacoEditor.vue`、`WorkspaceView.vue`、`DashboardView.vue` 的生命周期泄漏、保存重入、SSE 边界校验、命名路由与可访问性问题。

**Blocked by:** 04

**Status:** done

**Source:** Standards & Spec review of ticket 04

## Acceptance Criteria
- [x] `git_worker.go` 消除放锁后向已关闭 channel 发送的 panic 竞态，并透传 `ctx` 替代 `context.Background()`
- [x] `workspace/manager.go` 与 `grpc_server.go` 透传 gRPC `ctx`，不再吞掉 `root.Close()`/`git.Flush()`/`SyncExternalChanges` 错误，`ReadFile` 用 `%w` 包装错误，`scanWorkspaceLocked` 基于 `os.OpenRoot` 遍历，`main.go` 校验 `strconv.Atoi`
- [x] 前端 `stores/workspace.ts`：`saveCurrentFile` 与 `ensureSaved` 处理在途 `saving` 重入合并（等待在途保存并在新编辑后重存）；`openFile` 增加异步归属校验；SSE 载荷做运行时结构校验不再裸 `as`；停止将 `controlToken` 持久化到 `sessionStorage`
- [x] `MonacoEditor.vue` 与 `WorkspaceView.vue` 异步 `onMounted` 补齐卸载守卫防止早卸载泄漏 Monaco/`EventSource`，`loadAll` 透传 `AbortSignal`，补齐 `WorkspaceView` handler `try/catch`
- [x] `DashboardView.vue` 与 `WorkspaceView.vue` 改用命名路由并补齐纯图标按钮与 `<select>` 的 `aria-label`/`<label>`
- [x] Go `go test ./...` 与前端 `typecheck`/`lint`/`test:unit` 通过（新增卸载清理与在途保存竞态单测）

## References
- `backend/sandbox/cmd/sandbox/main.go:29`、`backend/sandbox/internal/workspace/{git_worker.go,manager.go}`、`backend/sandbox/internal/server/grpc_server.go`
- `frontend/src/{stores/workspace.ts,components/MonacoEditor.vue,views/WorkspaceView.vue,views/DashboardView.vue}`
- `backend/AGENTS.md`、`frontend/AGENTS.md`

## Comments

- Go：`cd backend/sandbox && go test -count=1 ./...` 全绿；`go vet ./...` 无输出。本机 MinGW GCC 8.1.0 与 Go `-race` 不兼容（0xc0000139），因此未运行 `-race`；以普通 `go test -count=1 ./...` 作为等价验证，竞态回归由并发 Flush/Drop/Close 测试覆盖。
- 完整收口：`node scripts/verify.mjs --quick` 通过（Java checkstyle+单测、Go vet+单测、前端 typecheck/lint/unit、LOC 审计；总生产 LOC 19693 ≤ 23000）。
- 前端：`cd frontend && npm run typecheck && npm run lint && npm run test:unit` 全绿（8 个测试文件 / 24 个用例）。
- 新增确定性测试：`internal/workspace/worker_ctx_test.go`（ctx 取消透传、入队提交在 RPC 取消后仍完成、Flush/Drop/Close 并发不 panic、ReadFile `%w` 错误链、外部目录链接扫描隔离）、`cmd/sandbox/main_test.go`（正整数环境变量校验）、`frontend/src/stores/workspace.test.ts`（在途保存合并、控制令牌不落 sessionStorage、openFile 乱序归属、SSE 结构校验）、`frontend/src/components/MonacoEditor.test.ts`（卸载守卫）、`frontend/src/views/WorkspaceView.test.ts`（未完成挂载卸载不建立 SSE）。
- 未运行真实 Docker/浏览器端到端脚本：本票改动为 `ctx`/错误传播与前端生命周期，已由替身单测覆盖；真实环境证据按票 22/34 记录。
