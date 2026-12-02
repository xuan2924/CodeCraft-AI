# 25: 修复 DockerPool 并发数据竞争、PTY 生命周期漏洞并补齐 internal/runner 单测

**What to fix:** 修复 `docker_pool.go` 的 `mc.lastUsed` 数据竞争、并发建容器 TOCTOU 槽位泄漏、`destroyContainer` 未确认移除即释放槽位与重复 `Close()` panic、活跃 PTY 不续期 `lastUsed`、死容器句柄不清理、`sendUnixTestRequest` 不响应 `ctx.Done()`、`AttachTerminal`/`RunCommand` gRPC `stream.Send` 竞态；修复 `TerminalWsHandler`（移除 URL 中的 `controlToken`、同步 `reqStream`、移除回调阻塞 IO、补 `handleTransportError`）与 `TerminalPane.vue` 卸载/重连守卫；为 `internal/runner` 补齐可控时钟驱逐、信号量与孤儿清扫单测。

**Blocked by:** 05, 06

**Status:** ready-for-agent

**Source:** Standards & Spec review of tickets 05, 06

## Acceptance Criteria
- [ ] `docker_pool.go` 消除 `mc.lastUsed` 数据竞争与潜在锁序死锁；按 `exerciseID` 去重并发容器创建（singleflight 或持锁占位）；活跃 PTY 读写续期 `lastUsed`；容器异常退出时从 `devPool` 清理死句柄；仅在确认容器移除后释放信号量槽位；`Close()` 幂等且等待 `reaperLoop` 退出
- [ ] `sendUnixTestRequest` 监听 `ctx.Done()` 立即关闭 socket 实现即时 `StopExecution`；`AttachTerminal` 与 `RunCommand` 在返回前等待子读协程结束并在取消时终止容器 exec 进程；`Ready(ctx)` 透传 `ctx`；所有错误使用 `%w` 包装且不吞 `Resize`/`cli.Close` 错误
- [ ] `TerminalPane.vue` 与 `TerminalWsHandler.java` 将 `controlToken` 移出 WS URL query（改为首帧鉴权帧）；`reqStream` 加锁/串行化发送并设发送界限；`onNext` 不在回调线程做阻塞 JDBC/gRPC 且更新 `revision` 基线；实现 `handleTransportError`
- [ ] `TerminalPane.vue` 补齐异步 `connect()` 卸载/代次守卫、清理旧 `ws.onclose`、`watch` props 变化与断连重建提示
- [ ] 为 `backend/sandbox/internal/runner/` 注入可控 `Clock` 与 Docker 接口替身，新增确定性单测：15 分钟空闲驱逐、节点并发信号量阻塞与释放、启停按 `codecraft.managed=true` 孤儿清扫
- [ ] `go test -race ./...`、`mvn test`、`npm run typecheck/lint/test:unit` 全部通过

## References
- `backend/sandbox/internal/runner/{docker_pool.go,types.go}`
- `backend/sandbox/internal/server/grpc_server.go:75,232,240,323,388-437`
- `backend/server/src/main/java/ai/codecraft/exercise/TerminalWsHandler.java`
- `frontend/src/components/TerminalPane.vue`
- 不变量 #6、#7（`.scratch/refactor-v3/spec.md`）

## Comments
