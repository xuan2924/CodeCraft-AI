# 08: Copilot 旁支能力（BTW、只读 Subagent、渐进式 Skills）

**What to build:** 用户在主任务运行中开 BTW 旁支提问，不打断主任务，可把结论带回主线；Copilot 可派只读 Subagent 调研；模型按需 `read_skill` 渐进加载 Skills。三者都复用同一 ChatThread 展示。

**Blocked by:** 07

**Status:** ready-for-agent

- [ ] BTW 线程不改变主任务状态与上下文，除非用户显式带回
- [ ] Subagent 只能调用只读工具，写操作被拒有测试
- [ ] Subagent 被取消或主任务结束时自身 `tool_calls` 同样闭合
- [ ] Skills 初始只注入目录，`read_skill` 才加载正文；不存在的 skill 返回明确错误
- [ ] 用户只能读到自己有权的 Skills

## Review scope

- Commits：`e6ca21d`（BTW、Subagent 部分）、`1d161cb`（skill 部分）、`7722c9e`（ChatThread 旁支展示）
- 路径：`backend/server/src/main/java/ai/codecraft/copilot/`（旁支相关）、`backend/server/src/main/java/ai/codecraft/skill/`

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java：`mvn test` 通过（`CopilotAndExerciseInvariantsTest` 仅含 `subCtx` 调 `edit_file` 被拒与 `read_skill` 命中 mock；`SkillService`、`askBtw`、`runSubagent` 均 0 覆盖）。
  - Frontend：`npm run typecheck` / `lint` / `test:unit` 通过（无 BTW/Subagent/Skills 单测）。
- **真实 Docker 实跑**：不适用（本票以内存/测试库确定性单测为主）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **Subagent 无租约被误杀且不传播取消** — `CopilotAgentLoop.java:488-526,588-601`、`CopilotStore.java:241-248`（`backend/AGENTS.md:8,15`）：`runSubagent` 未续约 Redis lease，被 `recoverExpiredLeases` 超 20s 误杀并错误闭合父任务工具调用；且未传 `ActiveRun`，不响应父任务取消。
2. **BTW 无界并发、不可取消且超 60 条丢新消息** — `CopilotAgentLoop.java:251-315`、`CopilotStore.java:301-307`（`backend/AGENTS.md:8,15`）：`askBtw` 投递未跟踪虚拟线程，`shutdown()` 无法取消，无并发与长度上限（`copilot_btw_delta` 无请求 ID 易交错）；`listBtw` 用 `ORDER BY created_at ASC LIMIT 60`，超 60 条后新消息被截断丢失。
3. **Skill 无事务、大小写冲突与提示词注入未隔离** — `SkillService.java:54-116,128-140`、`CopilotAgentLoop.java:271,618-624`、`CopilotTools.java:230-234`（`backend/AGENTS.md:6,14`、`AGENTS.md` #2）：`create/update/delete` 缺 `@Transactional`（计数与插入 TOCTOU）；表 `UNIQUE(user_id, name)` 区分大小写而 `readEnabledContent` 用 `lower(name)` 致 `.optional()` 多行异常；`validate` 未校验 slug/换行符且 32K 上限大于工具截断 24K；Skill 元数据与 BTW 摘要直接拼入 SystemMessage 未用 `<untrusted_content>` 定界。
4. **前端可访问性/空态/错误处理与单测缺失** — `SettingsView.vue:93-96,289-344`、`ChatThread.vue:80,204-223`（`frontend/AGENTS.md:14,18`）：Skills 表单缺 `<label>`/`aria-label`/空态/防重提交，`deleteSkill` 无 `try/catch`；`ChatThread.vue:80` `v-memo` 漏 `badge`/`toolCalls`/`toolName`。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Divergent Change*：`CopilotAgentLoop.java:71-756` 单类堆砌主循环、BTW、Subagent、Skill、压缩与恢复。
- *Duplicated Code*：`CopilotAgentLoop:290-306` vs `367-389` 流式收集重复，`750-755` vs `CopilotTools:380-385` `truncate` 重复。
- *Data Clumps / Primitive Obsession*：`runSubagent` 传 7 个零散参数；`kind`/`state`/`role` 全裸字符串。
- *Speculative Generality / Middle Man*：后端提供 Skill 更新与 `enabled` 开关而前端未接；`CopilotController:136` `body==null` 时 NPE。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `docs/design/copilot-loop-and-tools.md`（旧 `CopilotBtwService`/`CopilotDelegationService`/`CopilotSkillService`、`load_skill`/`delegate_task`）及 `backend/AGENTS.md`、`frontend/AGENTS.md` 过时。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **BTW“显式带回主线”完全缺失**：前后端均无将 BTW 结论带回主线的接口与 UI；`workspace.ts` 未处理 `copilot_btw_error`。
2. **验收测试缺口大**：缺 BTW 隔离、Subagent 取消闭合与全量写工具（`write_file`/`bash`/`run_tests`/`spawn_subagent`）拒绝、Skills 仅注目录/不存在报错/跨用户隔离单测。
3. **Skills 前端未接编辑与启停**：`SettingsView.vue` 无 `PUT /api/skills/{id}` 编辑与 `enabled` 开关。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- **误删**：`18e0124` 删旧 `CopilotBtw.vue` 时一并移除了“带回主线”能力且未补回；`a63e141` 删旧 `platformagent/`/`skills/` 合规但未补单测；无范围蔓延。

**(c) 实现有误 (Incorrect Implementation)**
1. **Subagent 取消不传播、未闭合且触发租约误杀（违反不变量 #5）**：`runSubagent` 不响应父任务取消、中断标 `FAILED` 且不闭合自身 `tool_calls`，且无 lease 续期会被 `recoverExpiredLeases` 误杀并提前闭合父线 `tool_call`。
2. **Skills 提示词未定界且残留旧工具名（违反不变量 #8）**：`buildWireMessages:618-624` 直接拼接 `SkillMeta`；`prompts/copilot/system.txt:7` 仍写 `load_skill`/`delegate_task`。
3. **Skill 大小写唯一性冲突**：`UNIQUE(user_id, name)`（区分大小写）与 `lower(name)=lower(?)` + `.optional()` 冲突。

**Summary:** Standards: 4 hard violations, 4 smell groups (worst: `CopilotAgentLoop.java:488-526,588-601` Subagent 无租约被误杀破坏父线闭合且不传播取消); Spec: 3 missing/partial items, 3 incorrect implementations (worst: `runSubagent` 取消不传播、无自身闭合且被 `recoverExpiredLeases` 误杀破坏不变量 #5，同时 BTW“带回主线”被误删缺失).

**已建修复票**：`26-fix-copilot-tool-closure-tx-and-lease-recovery.md`（共享 Subagent 租约/取消修复）、`29-fix-btw-bringback-bounds-and-skills-safety.md`。
