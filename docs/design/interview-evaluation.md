# 演练生命周期、面试官与评价报告

## 生命周期状态机

```text
READY ──start──▶ ACTIVE ──end──▶ ENDED
  │                 │
  └──delete──▶ (删除)└──advance-challenge──▶ ACTIVE(stage=CHALLENGE)
```

- `READY`：工作区已创建，可读题与澄清，不可保存、测试或使用 Copilot。
- `ACTIVE`：可编辑、运行测试/命令、使用 Copilot、面试官与终端。
- `ENDED`：只读；设置不可修改，可查看报告或触发报告重试。
- 阶段：`BASE` 与 `CHALLENGE`；进入挑战后不可退回。

状态转移以 PostgreSQL 条件更新提交，重复请求按当前状态幂等返回：

- `start`：`READY → ACTIVE`，记录 `started_at`；已 `ACTIVE` 返回当前状态，`ENDED` 报冲突。
- `end`：`ACTIVE → ENDED`，记录 `ended_at`；已 `ENDED` 返回当前状态；`READY` 不能结束。结束事务同时把报告置为 `QUEUED`。
- `advance-challenge`：要求 `ACTIVE` 且至少有一次 `BASE` 测试为 `PASSED`；已处于 `CHALLENGE` 时幂等返回。
- 删除：任意归属状态均可删除；数据库级联删除演练子表，控制权释放与 Go 工作区清理在提交后执行。

## 创建与资源提交

- 创建前校验题目存在于 `ProblemCatalog`，并在用户行锁内检查未结束演练数量上限（见 `AppProperties` / `application.yml`；不在本文复述默认值）。
- 先在 Go 创建远程工作区并取得初始 `revision`，再写 PostgreSQL 演练记录；数据库写入失败时补偿删除远程工作区。
- 创建时选择并持久化 `sandbox_node_id`，后续该演练只访问同一节点；个人模型可选，未指定时使用最早创建的个人配置，仍无配置则允许进入实施，在首次使用 Copilot 时再要求配置。
- 时长只是题目元数据，由前端展示；服务端不维护暂停/恢复计时状态机。

## 面试官

- 三种模式：`CLARIFY` 澄清需求、`HINT` 渐进提示、`DEFENSE` 架构与边界追问。模式由请求显式选择，未知值归为澄清。
- 使用管理员发布的 `INTERVIEWER` 平台模型；解析失败直接报不可用，不回退用户 Key。
- 消息持久化到 `interviewer_messages`，角色为 `USER` / `ASSISTANT`，记录模式与提示级别；每次派发取最近一段有界历史，并将用户内容包裹为不可信证据。
- 系统提示注入公开题面、当前状态/阶段、最近受控测试事实（目标、状态、通过/失败/错误计数）。挑战题面仅在演练处于 `CHALLENGE` 阶段时提供。
- 面试官无工具、无写权限；回复通过 SSE 流式推送，完成后落库。错误以 `interviewer_error` 事件返回，不伪造回答。
- 提示级别只影响提示措辞，不代表平台已对候选人的某项能力打分。

## 评测报告

报告状态：`QUEUED → RUNNING → READY | FAILED`。

- **触发**：结束演练的事务提交后，将报告记录置为 `QUEUED` 并向 Redis Stream 投递报告任务；重试接口仅在报告不处于 `QUEUED`/`RUNNING` 时允许重新入队。
- **消费**：Java 以 Redis Streams 消费者组读取；先用条件更新把 `QUEUED` 抢为 `RUNNING`，重复消息或已被其他实例认领时直接跳过。处理成功写 `READY`，异常写 `FAILED` 并保留错误摘要；记录最终 ACK。
- **恢复**：消费者会认领空闲超时的待处理记录（auto-claim），因此实例崩溃不会永久丢失已入队报告；ACK 失败保留待认领状态。Redis 不是持久业务账本，报告事实仍以 PostgreSQL 行为准。
- **证据边界**：报告主体由评测官模型生成，但开头固定附上平台直接读取的冻结测试事实（BASE/CHALLENGE 最新状态、计数、通过率、编译/测试耗时）；模型输出不能改写该段。无测试记录时显示 `NOT_RUN`，不推断通过。
- **代码证据**：只读取 `editableRoots` 下的源码快照并包裹为不可信证据；读取失败时在证据中标明不可用，不编造内容。
- **流式与通知**：`report_state`、`report_delta`、`report_ready` 通过 SSE 推送；重连后通过 `GET /api/exercises/{id}/report` 获取最终状态。
- 报告是 Markdown 文本，不生成 PDF，也不把 AI 用量或提示次数机械计入分数。

## 权限与只读语义

- 所有演练读写先校验归属；写操作额外要求 `X-Control-Token` 对应当前页面控制代次。
- 面试官与评测官都只能读平台允许的证据；没有修改代码、改变阶段或结束演练的工具。
- 结束后的设置、保存、测试、命令与 Copilot 写操作均被拒绝；报告重试是唯一允许的结束态写操作。

## 关键源码入口

- 生命周期与运行：`backend/server/src/main/java/ai/codecraft/exercise/ExerciseService.java`、`ExerciseStore.java`
- 面试官：`backend/server/src/main/java/ai/codecraft/ai/InterviewerService.java`
- 评测与报告队列：`backend/server/src/main/java/ai/codecraft/ai/EvaluatorService.java`
- HTTP 入口：`backend/server/src/main/java/ai/codecraft/exercise/ExerciseController.java`、`backend/server/src/main/java/ai/codecraft/ai/AiController.java`
- 平台提示：`backend/server/src/main/resources/prompts/platform/authority.txt`
