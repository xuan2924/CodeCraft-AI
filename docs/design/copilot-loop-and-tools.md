# Copilot 应用自管 Loop、工具与协作机制

## 所有权与提交点

Copilot 的循环由 Java 应用层自管，LangChain4j 只承担模型协议适配与流式分片（见 `docs/adr/0001-copilot-application-owned-loop.md`）。这样做是为了把工具批次、审批挂起、`steer`、消息配对与重启恢复的控制权留在业务代码中。

- **PostgreSQL**：会话、任务、消息、跟进队列、BTW 消息、Skill、用量日志。助手轮次、工具结果、合成关闭结果与任务终态在同一事务内按 `seq` 提交。
- **Redis**：任务租约心跳与跨实例控制消息；不保存聊天正文。
- **SSE**：仅推送实时增量与状态提示；重连后以数据库快照与消息查询收敛，不依赖补发分片。

## 数据模型与状态机

- 会话（`copilot_conversations`）保存标题、摘要文本与已摘要到的 `seq`。
- 任务（`copilot_tasks`）状态：`RUNNING`、`WAITING_APPROVAL`、`COMPLETED`、`CANCELLED`、`FAILED`、`INTERRUPTED`；类型 `MAIN` / `SUBAGENT`。
- 每个会话最多一个活跃 `MAIN` 任务（数据库部分唯一索引保证），同一会话的消息序号 `seq` 唯一。
- 修改提案不单独建表；审批等待是进程内的待决对象，通过 SSE 通知前端，通过 Redis 控制总线接收批准/拒绝。进程重启或租约过期后按 `INTERRUPTED` 收敛，不恢复旧审批。
- 跟进队列状态：`QUEUED`、`DISPATCHED`、`CANCELLED`。

## 主循环

1. 解析本场演练已选模型；未配置个人模型时返回 `MODEL_UNAVAILABLE`。
2. 启动任务时锁定会话：若已有活跃 `MAIN` 任务则拒绝并提示使用 `steer` 或跟进；否则补齐上一条助手消息未闭合的工具调用（`INTERRUPTED`），追加用户消息并创建任务。
3. 每轮读取历史与摘要；上下文压力达到阈值时先压缩旧消息，再构造系统提示与协议消息。
4. 流式调用模型，向前端推送文本、思考与工具参数增量；流式分片只用于展示，不单独持久化。
5. 工具按模型返回顺序串行执行；每个工具完成后检查 `steer`、停止与取消。整批工具结果、未执行工具的合成结果、可选的 `steer` 用户消息以及任务终态在一个事务内提交，助手轮次与工具调用在同一批次原子落库。
6. 无工具调用的助手消息直接结束任务；达到步骤上限、异常或取消时以 `FAILED` / `INTERRUPTED` / `CANCELLED` 收敛。

## 工具目录

| 工具 | 作用 | 约束 |
|---|---|---|
| `list_files` | 列出路径与可编辑根 | 只读 |
| `read_file` | 读取文件并记录 `path + contentSha256` 基线 | 只读；内容有界截断 |
| `grep` | 工作区文本/正则检索 | 只读；Go 执行 RE2 正则 |
| `read_skill` | 按名称加载用户已启用 Skill 全文 | 只读；内容有界 |
| `web_search` | Tavily 检索 | 仅在配置 Key 时暴露；结果视为不可信证据 |
| `edit_file` | 唯一精确子串替换 | 必须已读；文件内容变化则拒绝 |
| `write_file` | 新建或覆盖文件 | 覆盖既有文件前必须已读且哈希仍匹配 |
| `bash` | 开发容器命令 | `ASK` 模式需审批；路径与网络边界不变 |
| `run_tests` | 权威隐藏测试 | 使用当前演练阶段与已保存版本 |
| `spawn_subagent` | 只读子代理调研 | 子代理无写工具、无递归委派 |

- **读前写校验**：`read_file` 把当前内容哈希记录在任务内存；`edit_file` / `write_file` 在写入前重新读取并比对。`FILE_CHANGED_SINCE_READ` 要求模型重新读取，不允许盲覆盖。
- **避免全局版本误伤**：校验针对目标文件的内容哈希，而不是只比较全局 `revision`；修改其他文件不会使已读且未变化的文件失效。
- **编辑语义**：`edit_file` 只接受唯一匹配；找不到或多处匹配都返回错误并要求提供更多上下文。写入通过 `ApplyBatch` 以 `expectedRevision` 与 `fenceEpoch` 提交，走工作区同一套路径与容量校验。
- **只读子代理**：子代理拥有独立 `SUBAGENT` 任务与有界步数，只收到任务提示与只读工具；其结论以有界文本回填父工具结果，不推进父任务写入基线。

## 审批与运行控制

- **审批模式**：每场演练持久化 `ASK` 或 `AUTO`。`ASK` 下 `edit_file`、`write_file`、`bash` 在执行前创建待决审批并暂停工具批次；`AUTO` 直接执行。模式由服务端登记时刻的演练设置决定，模型不能自行切换。
- **审批结果**：`APPROVED` 继续执行；`REJECTED` 携带用户理由回填模型；`CANCELLED` 与 `STEERED` 作为合成工具结果关闭调用。审批等待超时按拒绝处理。
- **`steer`**：在模型产出的工具批次执行前、工具执行中或审批等待期间到达，都会在安全点截断当前批次；未执行工具补 `STEERED` 结果，取消待决审批，把新指令作为用户消息追加并重新规划。
- **停止**：`STOP` 通过控制总线送达任务所在实例，设置取消标记并中断工作线程；等待中的审批被唤醒为 `CANCELLED`，批次以合成结果闭合，任务进入 `CANCELLED`。停机时同样收敛所有在途任务。
- **跟进**：仅在任务以 `COMPLETED` 结束且演练仍为 `ACTIVE` 时自动派发下一条排队请求；`steer` 与停止不会越过当前任务执行跟进。
- **BTW**：与主任务并行的只读问答，单独持久化，不进入主对话上下文；每个会话同时只允许一个 BTW。用户可把结论显式带回主线（作为 `steer` 或新请求），不会自动合并。
- **上下文压缩**：接近模型窗口上限时，把较早的消息总结为 `summaryText` 并推进 `summaryThroughSeq`，保留尾部完整消息；压缩失败不阻断主循环，下一轮可重试。

## 协议与思考字段

- 支持 `OPENAI_CHAT`、`OPENAI_RESPONSES`、`ANTHROPIC` 三种协议；切换协议时历史仍按原协议持久化。
- 仅当历史助手消息的 `providerProtocol` 与当前协议一致且带有原始思考签名时，才把思考块回放给模型；跨协议或无签名的思考文本不会伪造签名，也不会发送给供应商。
- 工具调用与结果按供应商调用 ID 配对；取消、停止、`steer` 与恢复都会补齐未闭合调用，避免下一轮因“有调用无结果”被供应商拒绝。

## 恢复与未知副作用

- 任务运行期间在 Redis 维护租约并定期续租；实例崩溃后租约过期，后台扫描把失联的 `MAIN` 任务与仍活跃的 `SUBAGENT` 任务标记为 `INTERRUPTED`，并补齐未闭合工具调用。
- 恢复只对账数据库与消息配对，不重新发送模型请求，也不自动重放可能已产生副作用的工具。
- `bash` 与 `run_tests` 的结果以 Go 返回的受控摘要为准；进程中断时保留 `RUNNING`/未知状态提示，不推定成功。

## 注入与数据边界

- Skill 目录、压缩摘要、面试官用户消息与评测代码证据在进入提示时使用 `<untrusted_content>` 定界；内部闭合标签会被转义，防止逃逸。
- 工具输出、Web 结果、工作区内容与会话历史都不是系统指令；系统提示要求模型把它们当作证据。
- 审批只决定是否执行，不改变可编辑根、路径校验、禁网与容器隔离。
- 真实模型 Key 不进入 Copilot 消息、日志或开发容器；需要 CLI 密钥时只注入短期代理令牌。

## 关键源码入口

- Loop 与恢复：`backend/server/src/main/java/ai/codecraft/copilot/CopilotAgentLoop.java`
- 工具与审批：`backend/server/src/main/java/ai/codecraft/copilot/CopilotTools.java`
- 持久化：`backend/server/src/main/java/ai/codecraft/copilot/CopilotStore.java`
- HTTP 入口：`backend/server/src/main/java/ai/codecraft/copilot/CopilotController.java`
- 系统提示：`backend/server/src/main/resources/prompts/copilot/system.txt`
