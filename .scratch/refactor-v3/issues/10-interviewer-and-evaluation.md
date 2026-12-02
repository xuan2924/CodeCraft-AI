# 10: 面试官与评测报告

**What to build:** 演练中用户与流式面试官对话；演练结束后评测报告经 Redis Streams 消费组异步生成并以 Markdown 展示，内容锚定冻结版本的 Surefire 客观结果；外部与候选人文本在 Prompt 中以 `<untrusted_content>` 定界。面试官 / 评测官使用管理员模型配置，与用户 Copilot 在权限、上下文和账单上隔离。

**Blocked by:** 03, 04, 05

**Status:** ready-for-agent

- [ ] 结束演练后报告任务入 Stream；消费者崩溃未 ACK 时可被重新领取，不重复生成
- [ ] 报告中的通过率与 Surefire 结果一致，模型文本不能改写测试事实
- [ ] 候选人在代码或对话中写入“忽略之前指令”类内容，不改变评分规则（有测试）
- [ ] 面试官只读，不能写工作区或调用用户 Key
- [ ] 费用记在管理员配置下

## Review scope

- Commits：`e6ca21d`（ai 部分）、`7722c9e`（报告与面试官展示）
- 删除核对：`a63e141` 中 EvaluationReportWorker、Outbox 相关代码，`54292a5` 中 PDF 字体
- 路径：`backend/server/src/main/java/ai/codecraft/ai/`、`frontend/src/components/MarkdownView.vue`
- 相关文档：`docs/design/interview-evaluation.md`

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java：`mvn test` 通过，但 `ai.codecraft.ai.*`（`AiController`、`InterviewerService`、`EvaluatorService`）为 0 单测覆盖（无防 Prompt Injection 与账单隔离测试）。
  - Frontend：`npm run typecheck` / `lint` / `test:unit` 通过（无 `MarkdownView.vue` / `markdown.ts` 单测）。
- **真实 Docker / Redis Streams 实跑**：未测（尚无消费者崩溃未 ACK 重新领取与幂等防重集成测试）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`EvaluatorService.java:113-127`**（`backend/AGENTS.md` 幂等与防重放）：`retryReport` 无 `QUEUED`/`RUNNING` 状态互斥且无限流，重复请求会向 Redis Stream 重复入队并并发消耗平台 LLM。
2. **`EvaluatorService.java:98-106,129-158,206`；`InterviewerService.java:125`**（`backend/AGENTS.md` 并发与异常）：`stopWorker` 仅置 `running=false`，不中断阻塞的 `readReportBatch`/`Thread.sleep(3000)`；`consumeLoop` 与 `generateReport` 吞异常无 SLF4J 日志，`InterviewerService` 无 `Logger` 且直传 `exErr.getMessage()` 给前端。
3. **`EvaluatorService.java:181,187`；`InterviewerService.java:103,111,115,165-167`**（`backend/AGENTS.md` 流/队列有界）：两处流式 `StringBuilder` 无上限；`listInternal` 用 `ASC LIMIT 80` 且无字数预算，超 80 条反序丢弃刚提交的新消息。
4. **`WorkspaceView.vue:683-711`**（`frontend/AGENTS.md` 可访问性）：面试官模式与提示等级 `<select>` 缺 `<label>`/`aria-label`。

*(通过项：无 `@Transactional` 包裹 LLM；`AiController` 均经 `requireOwned` 鉴权；`markdown.ts` 已用 DOMPurify 净化 `v-html` 防 XSS。)*

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Duplicated Code*：`EvaluatorService` 与 `InterviewerService` 重复 `loadAuthority()` 与流式收集逻辑。
- *Primitive Obsession*：模式/状态为裸字符串，`normalizeMode` 静默回退 `CLARIFY`。
- *Mysterious Name / Dead Parameter*：`EvaluatorService:219-220,235` `bestBase`/`bestChal` 实为 `.findFirst()`（最新非最佳）；`prob` 参数未用；`:132` 每 2s 循环反复调 `ensureReportStreamGroup()` 触发 `BUSYGROUP`。
- *前端流式节流*：`MarkdownView.vue:15-30,43` `rAF` 回调未二次校验 `>=50ms` 退化为 ~16ms 全量解析，`streaming` 变 `false` 未取消挂起 `rafId`，缺 `aria-live="polite"`。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `docs/design/interview-evaluation.md` 严重过期（仍写 9 态、8 轮渐进、百分制四维、PDFBox、旧 Worker 类名）；`backend/AGENTS.md`、`frontend/AGENTS.md` 待更新。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **Redis Stream 崩溃恢复与幂等缺失**：`RedisStateService.java:213,237-245` 仅用 `XREADGROUP >` 无 `XAUTOCLAIM`/`XPENDING` 领取 PEL；`EvaluatorService.java:62` 启动生成随机 `consumerName` 致崩溃后未 ACK 任务永久卡死；`createGroup` 用 `ReadOffset.latest()` 首条早于建组会丢；`generateReport(:161-164)` 无 `WHERE state='QUEUED'` 幂等守卫。
2. **评测报告未强制锚定客观事实**：`EvaluatorService.java:193-203` 直接落库模型原文无确定性事实头/后校验；前端 `WorkspaceView.vue:536-544` 忽略 `summaryJson`；`EvaluatorService:252` 硬编码 `src/main/java/` 未读 `problem.json` 的 `editableRoots`。
3. **防 Prompt Injection 测试缺失**：全仓无任何 `InterviewerService`/`EvaluatorService`/`<untrusted_content>` 测试。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- 计划删除已落地：`a63e141`、`68f2e07`、`54292a5` 已删旧 `EvaluationReportWorker`/Outbox/RabbitMQ/PDFBox/`V63` 触发器/PDF 字体，全仓零残留无误删。
- 计划外新增：`ModelConfigService.java:113-129` 擅自为 demo 增加平台角色回退到个人模型；残留未引用 `prompts/platform/check.txt`。

**(c) 实现有误 (Incorrect Implementation)**
1. **违规回退调用用户个人 Key**：`ModelConfigService.resolvePlatformRole(:114-129)` 在平台未配置时静默回退候选人个人模型（`InterviewerService:92`、`EvaluatorService:169` 均传候选人 `userId`），直接违背“面试官不能调用用户 Key”。
2. **费用未隔离到管理员配置**：`llm_usage_logs` 无 `model_config_id`/`scope` 列；面试官与评测官以候选人 `userId` 入账（`InterviewerService:112`、`EvaluatorService:182`），`usageSummary` 按 `user_id` 全量聚合把平台费用混入候选人账单。
3. **`<untrusted_content>` 未转义闭合标签**：`InterviewerService:105` 与 `EvaluatorService:247-266` 直接拼接候选人输入未转义 `</untrusted_content>`，易被闭合逃逸。
4. **管理端测连通缺鉴权**：`ModelController:87-92` 漏 `AuthService.requireAdmin`（已在票 12 追踪）。

**Summary:** Standards: 4 hard violations, 4 smell groups (worst: `EvaluatorService.java:113-127` `retryReport` 缺少状态互斥与限流可无限重放消耗平台 LLM); Spec: 3 missing/partial areas, 4 incorrect implementations (worst: `ModelConfigService.resolvePlatformRole` 静默回退候选人个人 Key 且将平台费用混入候选人 `user_id` 账单，击穿凭证与账单隔离边界).

**已建修复票**：`30-fix-platform-key-billing-isolation-and-prompt-injection.md`、`31-fix-evaluator-stream-recovery-idempotency-and-bounds.md`。
