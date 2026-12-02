# 25: 修复 DockerPool 并发数据竞争、PTY 生命周期漏洞并补齐 internal/runner 单测

**What to fix:** 修复 `docker_pool.go` 的 `mc.lastUsed` 数据竞争、并发建容器 TOCTOU 槽位泄漏、`destroyContainer` 未确认移除即释放槽位与重复 `Close()` panic、活跃 PTY 不续期 `lastUsed`、死容器句柄不清理、`sendUnixTestRequest` 不响应 `ctx.Done()`、`AttachTerminal`/`RunCommand` gRPC `stream.Send` 竞态；修复 `TerminalWsHandler`（移除 URL 中的 `controlToken`、同步 `reqStream`、移除回调阻塞 IO、补 `handleTransportError`）与 `TerminalPane.vue` 卸载/重连守卫；为 `internal/runner` 补齐可控时钟驱逐、信号量与孤儿清扫单测。

**Blocked by:** 05, 06

**Status:** done

**Source:** Standards & Spec review of tickets 05, 06

## Acceptance Criteria
- [x] `docker_pool.go` 消除 `mc.lastUsed` 数据竞争与潜在锁序死锁；按 `exerciseID` 去重并发容器创建（singleflight 或持锁占位）；活跃 PTY 读写续期 `lastUsed`；容器异常退出时从 `devPool` 清理死句柄；仅在确认容器移除后释放信号量槽位；`Close()` 幂等且等待 `reaperLoop` 退出
- [x] `sendUnixTestRequest` 监听 `ctx.Done()` 立即关闭 socket 实现即时 `StopExecution`；`AttachTerminal` 与 `RunCommand` 在返回前等待子读协程结束并在取消时终止容器 exec 进程；`Ready(ctx)` 透传 `ctx`；所有错误使用 `%w` 包装且不吞 `Resize`/`cli.Close` 错误
- [x] `TerminalPane.vue` 与 `TerminalWsHandler.java` 将 `controlToken` 移出 WS URL query（改为首帧鉴权帧）；`reqStream` 加锁/串行化发送并设发送界限；`onNext` 不在回调线程做阻塞 JDBC/gRPC 且更新 `revision` 基线；实现 `handleTransportError`
- [x] `TerminalPane.vue` 补齐异步 `connect()` 卸载/代次守卫、清理旧 `ws.onclose`、`watch` props 变化与断连重建提示
- [x] 为 `backend/sandbox/internal/runner/` 注入可控 `Clock` 与 Docker 接口替身，新增确定性单测：15 分钟空闲驱逐、节点并发信号量阻塞与释放、启停按 `codecraft.managed=true` 孤儿清扫
- [ ] `go test -race ./...`、`mvn test`、`npm run typecheck/lint/test:unit` 全部通过（`-race` 在本机不可运行：MinGW GCC 8.1.0 与 Go race runtime 冲突，固定 `0xc0000139`；其余全部通过，改用 `go test -count=1 ./...`）

## References
- `backend/sandbox/internal/runner/{docker_pool.go,types.go}`
- `backend/sandbox/internal/server/grpc_server.go:75,232,240,323,388-437`
- `backend/server/src/main/java/ai/codecraft/exercise/TerminalWsHandler.java`
- `frontend/src/components/TerminalPane.vue`
- 不变量 #6、#7（`.scratch/refactor-v3/spec.md`）

## Comments

### 2026-12-02 实现与验证

- Go：`cd backend/sandbox && go test -count=1 -timeout 180s ./...` → `internal/runner`、`internal/server`、`internal/workspace` 全 `ok`；`go vet ./...` 无输出。新增 `internal/runner/docker_pool_lifecycle_test.go`：注入 `Clock`/`dockerClient` 替身覆盖并发建容器去重、15 分钟空闲驱逐、信号量阻塞与确认移除后释放、移除失败保留槽位、`Close()` 幂等并等待 reaper、`codecraft.managed=true` 孤儿清扫、PTY IO 续期、取消中止 exec、`ctx.Done` 即时中断。
- 说明：`go test -race ./...` 在本机不可运行（MinGW GCC 8.1.0 与 Go race runtime 冲突，固定 `0xc0000139`），以上为诚实结果，未伪造 race 证据。
- Java：`cd backend/server && ./mvnw test` → `Tests run: 87, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`。`TerminalControlKickTest` 扩至 6 条：首帧鉴权、URL query 令牌无效、OPEN/STDIN 帧、revision 刷新离开回调线程且基线去重、transport error 收尾。
- 前端：`cd frontend && npm run typecheck && npm run lint && npm run test:unit` → 类型与 lint 通过，6 个测试文件 22 条用例通过（含 `TerminalPane.test.ts` 7 条：首帧鉴权、URL 不含令牌、卸载守卫、token/演练切换重连、失权提示、踢出与可访问性）。
- 文档门禁：`node scripts/verify.mjs --docs` → 0 error(s)。
