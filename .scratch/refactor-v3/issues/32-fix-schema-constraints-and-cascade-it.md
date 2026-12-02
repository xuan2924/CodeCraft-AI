# 32: 补齐 V1__init.sql 丢失的业务唯一/上限约束与自动化测试库级联测试

**What to fix:** 恢复从 74 个旧迁移压平至 `V1__init.sql` 时丢失的关键并发与业务约束（未结束演练上限、Copilot 单活跃主任务部分唯一索引、单活跃测试/命令保护、`user_skills` 大小写不敏感唯一索引、`model_configs` 表级 `CHECK`、`llm_usage_logs.protocol` `CHECK`），并补齐连接测试 PostgreSQL（Testcontainers 或测试库）验证 Flyway 空库迁移与 `ON DELETE CASCADE` 的自动化测试及 Proto 重生成检查。

**Blocked by:** 01

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 01

## Acceptance Criteria
- [ ] 在 `V1__init.sql`（及 `ExerciseService.create()`）恢复用户未结束演练上限保护（替代原 `V73` + `max-unfinished`）
- [ ] 在 `V1__init.sql` 为 `copilot_tasks` 补齐 `UNIQUE (conversation_id) WHERE kind = 'MAIN' AND state IN ('RUNNING', 'WAITING_APPROVAL')` 等关键部分唯一索引；将 `user_skills` 改为 `UNIQUE (user_id, lower(name))`；补齐 `model_configs`（`PERSONAL`/`PLATFORM` 与 `owner_user_id`/`role_binding` 联动）及 `llm_usage_logs.protocol` 的 `CHECK` 约束
- [ ] 新增自动化测试库集成测试（或 Testcontainers）：空 PG 执行 Flyway `V1__init.sql` 成功，且验证删除 `users` 与 `exercises` 触发关联表级联删除生效、并发双活跃主任务被唯一索引拦截
- [ ] 在具备 `protoc` 或 Docker `protoc` 的环境下验证 `node scripts/generate-proto.mjs` 后 `backend/sandbox/internal/gen/` 零 diff
- [ ] `mvn test`（及集成测试）与 `go test ./...` 通过

## References
- `backend/server/src/main/resources/db/migration/V1__init.sql`
- `backend/proto/sandbox.proto`、`scripts/generate-proto.mjs`
- `backend/server/pom.xml`

## Comments
