# 06: 开发终端

**What to build:** 用户在 IDE 中打开终端，连到该演练的常驻开发容器（直挂工作区、持久 `/cache`、原生 PTY），按键低延迟；空闲 15 分钟后容器被驱逐；容器所在静态 internal 内网无法访问 PG、Redis、Java 控制面。

**Blocked by:** 04

**Status:** ready-for-agent

- [ ] PTY 按键路径无 DB 读写与磁盘大文件读取
- [ ] 断开重连后终端可恢复或明确提示重建
- [ ] 空闲驱逐有可控时钟测试
- [ ] 容器内连接 PG / Redis / Java 失败（真实 Docker 实跑，单独记录）
- [ ] 容器看不到隐藏测试、reference 与 `.git/`
- [ ] Go 重启后不因容器 ID 变化残留网桥或锁死工作区

## Review scope

- Commits：`47e8c04`（开发容器、网络部分）、`d37dde1`（PTY 网关）、`7722c9e`（TerminalPane）
- 路径：`backend/sandbox/internal/execution/`（开发容器相关）、`backend/server/src/main/java/ai/codecraft/sandbox/`、`frontend/src/components/TerminalPane.vue`、`compose.yaml` 网络定义
- 相关文档：`docs/design/web-ide-and-toolchain.md`

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java/Go/Frontend 编译与现有单测通过，但 `internal/runner`、`TerminalWsHandler`、`TerminalPane.vue` 均无对应单测。
- **真实 Docker 实跑（Docker 29.4.0）**：
  - 使用独立 `docker network create --internal` 网络 + `alpine:3.21` 容器实测访问独立启动的 `postgres:17`（5432）、`redis:7.4-alpine`（6379）、`host.docker.internal:8080` 及公网 `1.1.1.1:53`：**全部 `BLOCKED`（网络隔离机制本身有效）**。
  - 完整开发容器实跑（含 `codecraft-runner:latest` 启动 PTY）：**未测（被 `runner/Dockerfile:16` 构建失败阻塞）**；且发现 `compose.yaml` 的 `sandbox_internal` 未挂载任何服务，仅跑 `docker compose up` 不会自动创建该网络。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`TerminalPane.vue:49`、`TerminalWsHandler.java:66`**（`frontend/AGENTS.md` 凭证不进 URL）：`controlToken` 拼在 WS URL query 中，应改为握手后首帧传递。
2. **`docker_pool.go:492,498` & `:291-436`**（`backend/AGENTS.md` Go 并发）：`evictIdle()` 未持 `mc.mu` 读 `mc.lastUsed`（数据竞争）；`ensureTest/DevContainer` 放锁建容器并盲覆写 map 泄漏容器、槽位与 `ProxyBridge`。
3. **`grpc_server.go:388-419`、`docker_pool.go:184-198`**（`backend/AGENTS.md` Go 并发）：`AttachTerminal` 异常返回未等 `<-readDone`，`RunCommand` 取消未等 `<-copyDone` 且不杀容器内进程，存在 gRPC `stream.Send` 竞态。
4. **`docker_pool.go:98,245,288,378`、`grpc_server.go:323,423,427,434`**（`backend/AGENTS.md` Go 错误/ctx）：吞掉 `StartProxyBridge`、`SyncExternalChanges`、`Resize`、`cli.Close` 错误；`Ready()` 缺 `ctx`；多处未 `%w` 包装。
5. **`TerminalWsHandler.java:78-180`、`SandboxGateway.java:156`**（`backend/AGENTS.md` 并发/边界）：gRPC 双向流无取消句柄与发送队列上界；非线程安全 `reqStream` 并发调用无同步；`onNext` `REVISION` 分支在回调线程阻塞执行 JDBC/gRPC 且吞异常；未重写 `handleTransportError`。
6. **`SandboxRouter.java:135`**（`backend/AGENTS.md` 密钥脱敏）：`record HeaderInterceptor(String rpcKey)` 明文暴露 `rpcKey`。
7. **`TerminalPane.vue:18-50,74-84`**（`frontend/AGENTS.md` 生命周期）：`connect()` 异步 import 缺卸载/代次守卫；`disconnect()` 未清旧 `ws.onclose` 致重连状态被覆写。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Duplicated Code*：`docker_pool.go:291-436` 两类容器池化/回滚逻辑重复。
- *Primitive Obsession*：`TerminalWsHandler.java:201-234` 手写 URL/query 解析；`:92` 基线 `ex.revision()` 不更新致后续每次 sync 均触发广播。
- *配置与边界*：`WebSocketConfig.java:20` 放行 `"https://*"`；`grpc_server.go:406-437` shell 主动退出后主循环死等 `Recv()`；`docker_pool.go:218,658-668` 活跃 PTY 不续期 `lastUsed`、`Resize` 无边界校验、`WaitExit` 单次 inspect；`TerminalPane.vue:92-110` 未 `watch` props；`compose.yaml:34-36` `sandbox_internal` 无服务引用。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `docs/design/web-ide-and-toolchain.md:14,22,26-40`（`InteractivePtyTerminal`、`TERMINAL_BUSY`、`workspace.proto`、`test-execution.mjs` 等）与现行实现不符；`backend/AGENTS.md`、`frontend/AGENTS.md` 待更新。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **空闲驱逐可控时钟测试缺失**：`docker_pool.go:487` 硬编码 `time.Now()`，`internal/runner/` 零测试文件。
2. **静态内网未自动创建**：`compose.yaml:34-36` `sandbox_internal` 无服务引用，`docker compose up` 不会自动创建，Go `ensureDevContainer` 也未兜底创建。
3. **断连重建与控制权驱逐不完整**：`TerminalPane.vue` 断连无终端内重建提示且不监听 `active`/`controlToken`；后端 `takeoverControl` 或 `ENDED` 时未踢断旧标签页已建立的 PTY WebSocket（不变量 #3）。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- 计划拔除项（动态网桥、`UncertainSlot`、`clearCommandCaches`、`request(1)`、每按键锁表、`boundedJson`、重复 xterm）均已清除；旧执行/终端测试删除后未重建；`WebSocketConfig` 计划外放宽 `"https://*"`。

**(c) 实现有误 (Incorrect Implementation)**
1. **隐藏测试、reference 与 `.git/` 完全暴露（严重违反不变量 #1）**：开发容器复用含 `/opt/problems` 的 runner 镜像；且 `workspace/manager.go:193` 在 `wsDir` 内建 `.git/` 后 `docker_pool.go:407` 直接 bind-mount 到 `/workspace`，容器内可读可篡改 `.git/config` 或 hooks，当宿主机 Go 执行 `git` 时存在**宿主机命令执行风险**。
2. **常驻容器生命周期与并发缺陷（`docker_pool.go`）**：活跃 PTY 不更新 `mc.lastUsed`（15 分钟被误驱逐）；`evictIdle` 读 `lastUsed` 数据竞争；容器崩溃后未从 `devPool` 移除死句柄致重连持续失败；并发 `ensureDevContainer` 泄漏槽位。

**Summary:** Standards: 7 hard violations, 3 smell groups (worst: `docker_pool.go` 与 `grpc_server.go` Go 并发硬违规——`mc.lastUsed` 数据竞争、容器/槽位泄漏与 gRPC `stream.Send` 竞态); Spec: 3 missing/partial items, 2 incorrect implementations (worst: 开发容器复用含 `/opt/problems` 镜像且直挂含 `.git/` 的工作区，导致隐藏测试、答案与 `.git/` 完全暴露并引入宿主机 Git hooks/config RCE 风险).

**已建修复票**：`22-fix-runner-image-isolation-and-appcds-build.md`、`24-fix-dev-container-git-exposure-and-network.md`、`25-fix-docker-pool-concurrency-and-pty-lifecycle.md`。
