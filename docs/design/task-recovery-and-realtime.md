# 鉴权、并发控制、恢复与实时事件流

## 会话与请求边界

- 登录成功后生成随机令牌，服务端只在 Redis 保存其 SHA-256 与会话信息；浏览器持有 `HttpOnly`、`SameSite=Lax` 的 `cc_session` Cookie。服务端不使用 JWT，也不在 PostgreSQL 保存会话。
- 会话带滑动 TTL；每次认证续期。登出删除当前会话。修改密码只更新密码哈希，现有 Redis 会话在 TTL 内仍有效；当前实现不维护会话代次，部署方需要据此评估撤权时效。
- 管理员初始账号仅在数据库无用户且配置了合法初始密码时创建。
- 登录、Copilot、面试官、报告重试与代理等入口使用 Redis 令牌桶限流；限流后端不可用时失败关闭，不降级放行。

## 同源与 CSRF

- 所有非 `GET/HEAD/OPTIONS` 的 `/api/**` 请求经过 Origin/Sec-Fetch-Site 校验；只接受配置的 `publicOrigin`（含 localhost/127.0.0.1 别名）或同源请求。
- `/internal/**` 是服务间通道，不经过浏览器 Cookie 鉴权，由代理令牌、桥接签名与 RPC Key 保护。
- WebSocket 握手在升级前校验 Origin 与 Cookie；未通过直接返回 403/401，不建立连接。
- 请求 ID 经清洗后写入 MDC 与响应头；不信任任意长度的客户端输入。

## 多标签页控制权

- 每场演练在 Redis 保存控制令牌、`generation`、用户与过期时间；获取、接管与校验都是 Lua 原子操作。
- `acquire`：当前无令牌、令牌已过期或请求携带的令牌就是当前令牌时返回 `ACQUIRED` 并保持/生成令牌；其他情况返回 `HELD` 与当前代次，不泄露令牌。
- `takeover`：客户端可带期望代次；代次不匹配返回 `CONTROL_HELD`，防止两个标签页反复抢占。成功后 `generation` 递增并广播 `control_changed`。
- 写操作与审批必须携带 `X-Control-Token`；校验成功返回当前 `generation`，Java 把它作为 `fenceEpoch` 传给 Go。旧代次的迟到写被 Go 的栅栏拒绝，Java 映射为 `STALE_CONTROL`。
- 控制令牌只保存在页面内存，不写入 `localStorage`/`sessionStorage`；新标签页必须显式接管。终端在控制权变更或演练结束时被服务端主动断开。

## 幂等与未知结果

- **状态转移幂等**：`start` 对已 `ACTIVE`、`end` 对已 `ENDED` 返回当前状态；`advance-challenge` 对已进入挑战返回当前状态。
- **版本冲突**：文件保存、批量写入、恢复、Copilot 写入都要求 `expectedRevision` 匹配；测试请求可带期望版本，Go 在版本不一致时返回 `REVISION_CONFLICT`。
- **执行记录**：每次测试/命令请求创建独立运行记录；停止按 `executionId` 取消，重复停止不会产生第二个副作用。当前实现没有通用 `Idempotency-Key` 重放协议，网络未知时应先查询运行记录再决定是否重试。
- **报告**：同一演练只有一个报告行；入队、抢单与重试都有状态条件，重复消息不会并发生成第二份报告。

## 实时事件（SSE）

- 每个演练一个 SSE 端点，事件通过 Redis Pub/Sub 跨实例分发；本地 `SseHub` 只保存当前实例的连接。
- 连接数按演练和全局设上限；所有发送在单写线程/有界队列上执行，慢客户端在队列饱和时被关闭，避免拖住 Redis 监听线程。
- 事件类型覆盖演练状态、控制权变更、工作区版本、测试/命令流、Copilot 任务/消息/审批/跟进/压缩、BTW、面试官、报告状态。瞬态增量用于展示，权威结果仍以数据库记录为准。
- 前端只维护一个 `EventSource`；断线按指数退避重连，重连成功（`connected`）后重新拉取演练快照、会话详情与报告，丢弃可能重复或缺口的流式尾部。**没有空闲轮询定时器。**
- Pub/Sub 消息丢失或监听队列饱和时不回放分片；浏览器通过快照对账恢复。任务所有权与终态不依赖 Pub/Sub。

## Copilot 任务恢复

- 任务运行期间在 Redis 维护租约并由心跳续租；正常结束释放租约。
- 后台扫描活跃任务：启动时间超过宽限且租约不存在的 `MAIN` 任务被标记为 `INTERRUPTED`，未闭合工具调用补 `INTERRUPTED` 结果；失去父任务租约的 `SUBAGENT` 同样收敛。
- 恢复只做数据库对账与消息闭合，不重新调用模型、不重放工具。进程停机时主动取消在途任务与审批等待，再等待虚拟线程退出。

## 控制总线

- `STOP`、`STEER`、`APPROVE`、`REJECT`、`CONTROL_TAKEN`、`EXERCISE_ENDED` 通过 Redis Pub/Sub 发送；监听端再分发到本实例的 Copilot/终端处理器。
- 控制消息是提示而非持久事实：监听队列满或实例离线时消息可能丢失。Copilot 任务以租约超时与数据库状态收敛；测试/命令另有 Go 侧按 `executionId` 的直接取消；用户可重试停止。
- 停止演练本身是 PostgreSQL 条件更新；`EXERCISE_ENDED` 仅用于尽快断开终端与唤醒任务，数据库状态仍是权威。

## 终端 WebSocket

- 路径固定为 `/api/exercises/{id}/terminal`；握手只用 Cookie 认证，控制令牌放在连接后的第一帧 `{"type":"auth","controlToken":...}`，**不进入 URL 或查询参数**。
- 认证帧校验演练归属、`ACTIVE` 状态与控制令牌代次，然后签发代理令牌并连到 Go `AttachTerminal`。首帧不是认证帧或令牌无效时立即关闭。
- 客户端帧：`input`、`resize`、`sync`；服务端帧：`opened`、`output`、`error`、`exit`、`kicked`。输入与待发帧都有上限，队列溢出关闭连接。
- 服务端在 `sync` 或终端退出后调用 Go 同步工作树，并把新 `revision` 刷新到 Java 投影与 SSE；控制权被接管（关闭码 4001）或演练结束（4002）时主动踢下线。
- Go 重启不续接旧 PTY；旧会话按登记关闭，未同步的终端草稿不自动提交。

## 关键源码入口

- 会话与限流：`backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java`
- 控制权与总线：`backend/server/src/main/java/ai/codecraft/redis/ControlBus.java`、`RedisPubSubConfig.java`
- SSE：`backend/server/src/main/java/ai/codecraft/redis/SseHub.java`
- 浏览器请求与重连：`frontend/src/lib/api.ts`、`frontend/src/lib/sse.ts`
- 终端：`backend/server/src/main/java/ai/codecraft/exercise/TerminalWsHandler.java`、`frontend/src/components/TerminalPane.vue`
- 恢复：`backend/server/src/main/java/ai/codecraft/copilot/CopilotAgentLoop.java`
