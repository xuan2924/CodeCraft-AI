# 29: 修复 BTW 带回主线缺失/消息截断与 Skills 事务、大小写唯一性及提示词隔离

**What to fix:** 补回被误删的 BTW“显式带回主线”前后端功能与 `copilot_btw_error` 处理；为 BTW 加上并发/长度上限、delta 请求 ID、`@PreDestroy` 跟踪并修正 `listBtw` 超过 60 条丢新消息的排序；修复 `SkillService` 事务边界、大小写唯一性冲突、slug 校验与 24K/32K 长度不一致；将 Skill 元数据与 BTW 摘要用 `<untrusted_content>` 定界；补全前端 Skills 编辑/启停/可访问性及票 08 全套单测。

**Blocked by:** 08

**Status:** done

**Source:** Standards & Spec review of ticket 08

## Acceptance Criteria
- [x] 实现 BTW“显式带回主线”能力（后端接口或前端带回主线/Steer/Follow-up 动作）并处理 `copilot_btw_error`；未显式带回时 BTW 不改变主任务状态与上下文
- [x] `askBtw` 增加单会话并发上限、prompt 长度上限与请求 ID，`CopilotController.askBtw` 防 `body==null` NPE；`listBtw` 改为取最新 60 条再按时间正序返回（超 60 条不再丢新消息）
- [x] `SkillService` 的 `create`/`update`/`delete` 加 `@Transactional`，将唯一约束与查询统一为大小写不敏感（如函数唯一索引 `UNIQUE(user_id, lower(name))`），校验 name/slug 不含换行符并将内容长度上限与工具截断一致化
- [x] `buildWireMessages` 注入的 `SkillMeta` 目录与 `askBtw` 摘要均经 `<untrusted_content>`（并转义闭合标签）隔离
- [x] `SettingsView.vue` 补齐 Skills 编辑（`PUT /api/skills/{id}`）、`enabled` 启停开关、空态、防重提交、`<label>`/`aria-label` 与 `deleteSkill` 异常处理
- [x] 补齐确定性单测：BTW 与主线隔离、Subagent 拒绝所有写工具（`edit_file`/`write_file`/`bash`/`run_tests`/`spawn_subagent`）、Skills 仅注目录/`read_skill` 报错/跨用户隔离拒绝

## References
- `backend/server/src/main/java/ai/codecraft/copilot/{CopilotAgentLoop,CopilotController,CopilotStore,CopilotTools}.java`
- `backend/server/src/main/java/ai/codecraft/skill/{SkillController,SkillService}.java`
- `backend/server/src/main/resources/db/migration/V1__init.sql:46`
- `frontend/src/{views/SettingsView.vue,components/ChatThread.vue,stores/workspace.ts}`
- 不变量 #8（`.scratch/refactor-v3/spec.md`）

## Comments

### 实施与验证（2026-12-02）
- BTW：前端“带回主线”按钮（主任务运行中走 steer，否则走 send 新主回合）；`workspace` store 处理 `copilot_btw_error` 并按 `requestId` 过滤 delta/thinking，切换会话不串流。后端 `askBtw` 单会话并发上限 1（超限 409 CONFLICT）、prompt ≤ 4096 字符、delta/thinking/error 事件带 `requestId`；`/btw` 兼容空 body；`listBtw` 取最新 60 条后正序返回。
- 隔离：BTW 摘要/最近快照与 Skill 目录统一用 `<untrusted_content>` 定界，闭合标签大小写/空白变体转义；主提示只消费 Skill 元数据，正文仅经 `read_skill` 读取。
- Skills：`create/update/delete` 加 `@Transactional`；唯一约束沿用基线 V1 已有的 `idx_user_skills_user_name_lower`（函数唯一索引，无需新增迁移），list 查询统一按 `lower(name)`；name/description 拒绝换行；内容上限统一为 24,000 字符，与 `read_skill` 工具截断一致。
- SettingsView：Skills 编辑（PUT）、enabled 开关、label/aria-label、保存与启停防重复提交、删除失败提示；空态保留。
- 测试：BTW 与主线隔离、并发/长度/requestId/错误事件；Subagent 拒绝全部五种写工具；Skills 仅注目录、`read_skill` 缺失错误、跨用户读写拒绝；PG17 上 `listBtw` 最新 60 排序、SkillService 大小写唯一与校验。
- 验证结果：
  - `cd backend/server && ./mvnw test` → Tests run: 131, Failures: 0, Errors: 0, Skipped: 0（含 Docker PG17 `SchemaCascadeIntegrationTest` 9 项）。
  - `cd frontend && npm run typecheck && npm run lint && npm run test:unit` → typecheck/lint 0 error；15 test files / 63 tests passed。
  - `node scripts/verify.mjs --docs` → 0 error（本次未改 CURRENT 文档）。
  - `node scripts/verify.mjs --quick` → ALL VERIFICATION CHECKS PASSED（Java 全套、Go test/vet、前端 63 项；prod LOC 21,358）。
- 备注：Skill 内容上限从 32K 收紧为 24K 仅影响新建/更新；既有超限数据读取时会被 `read_skill` 截断，不删改已发布数据。
