# 29: 修复 BTW 带回主线缺失/消息截断与 Skills 事务、大小写唯一性及提示词隔离

**What to fix:** 补回被误删的 BTW“显式带回主线”前后端功能与 `copilot_btw_error` 处理；为 BTW 加上并发/长度上限、delta 请求 ID、`@PreDestroy` 跟踪并修正 `listBtw` 超过 60 条丢新消息的排序；修复 `SkillService` 事务边界、大小写唯一性冲突、slug 校验与 24K/32K 长度不一致；将 Skill 元数据与 BTW 摘要用 `<untrusted_content>` 定界；补全前端 Skills 编辑/启停/可访问性及票 08 全套单测。

**Blocked by:** 08

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 08

## Acceptance Criteria
- [ ] 实现 BTW“显式带回主线”能力（后端接口或前端带回主线/Steer/Follow-up 动作）并处理 `copilot_btw_error`；未显式带回时 BTW 不改变主任务状态与上下文
- [ ] `askBtw` 增加单会话并发上限、prompt 长度上限与请求 ID，`CopilotController.askBtw` 防 `body==null` NPE；`listBtw` 改为取最新 60 条再按时间正序返回（超 60 条不再丢新消息）
- [ ] `SkillService` 的 `create`/`update`/`delete` 加 `@Transactional`，将唯一约束与查询统一为大小写不敏感（如函数唯一索引 `UNIQUE(user_id, lower(name))`），校验 name/slug 不含换行符并将内容长度上限与工具截断一致化
- [ ] `buildWireMessages` 注入的 `SkillMeta` 目录与 `askBtw` 摘要均经 `<untrusted_content>`（并转义闭合标签）隔离
- [ ] `SettingsView.vue` 补齐 Skills 编辑（`PUT /api/skills/{id}`）、`enabled` 启停开关、空态、防重提交、`<label>`/`aria-label` 与 `deleteSkill` 异常处理
- [ ] 补齐确定性单测：BTW 与主线隔离、Subagent 拒绝所有写工具（`edit_file`/`write_file`/`bash`/`run_tests`/`spawn_subagent`）、Skills 仅注目录/`read_skill` 报错/跨用户隔离拒绝

## References
- `backend/server/src/main/java/ai/codecraft/copilot/{CopilotAgentLoop,CopilotController,CopilotStore,CopilotTools}.java`
- `backend/server/src/main/java/ai/codecraft/skill/{SkillController,SkillService}.java`
- `backend/server/src/main/resources/db/migration/V1__init.sql:46`
- `frontend/src/{views/SettingsView.vue,components/ChatThread.vue,stores/workspace.ts}`
- 不变量 #8（`.scratch/refactor-v3/spec.md`）

## Comments
