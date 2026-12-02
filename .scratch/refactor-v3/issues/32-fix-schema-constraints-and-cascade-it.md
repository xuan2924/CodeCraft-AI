# 32: 补齐 V1__init.sql 丢失的业务唯一/上限约束与自动化测试库级联测试

**What to fix:** 恢复从 74 个旧迁移压平至 `V1__init.sql` 时丢失的关键并发与业务约束（未结束演练上限、Copilot 单活跃主任务部分唯一索引、单活跃测试/命令保护、`user_skills` 大小写不敏感唯一索引、`model_configs` 表级 `CHECK`、`llm_usage_logs.protocol` `CHECK`），并补齐连接测试 PostgreSQL（Testcontainers 或测试库）验证 Flyway 空库迁移与 `ON DELETE CASCADE` 的自动化测试及 Proto 重生成检查。

**Blocked by:** 01

**Status:** done

**Source:** Standards & Spec review of ticket 01

## Acceptance Criteria
- [x] 在 `V1__init.sql`（及 `ExerciseService.create()`）恢复用户未结束演练上限保护（替代原 `V73` + `max-unfinished`）
- [x] 在 `V1__init.sql` 为 `copilot_tasks` 补齐 `UNIQUE (conversation_id) WHERE kind = 'MAIN' AND state IN ('RUNNING', 'WAITING_APPROVAL')` 等关键部分唯一索引；将 `user_skills` 改为 `UNIQUE (user_id, lower(name))`；补齐 `model_configs`（`PERSONAL`/`PLATFORM` 与 `owner_user_id`/`role_binding` 联动）及 `llm_usage_logs.protocol` 的 `CHECK` 约束
- [x] 新增自动化测试库集成测试（或 Testcontainers）：空 PG 执行 Flyway `V1__init.sql` 成功，且验证删除 `users` 与 `exercises` 触发关联表级联删除生效、并发双活跃主任务被唯一索引拦截
- [x] 在具备 `protoc` 或 Docker `protoc` 的环境下验证 `node scripts/generate-proto.mjs` 后 `backend/sandbox/internal/gen/` 零 diff
- [x] `mvn test`（及集成测试）与 `go test ./...` 通过

## References
- `backend/server/src/main/resources/db/migration/V1__init.sql`
- `backend/proto/sandbox.proto`、`scripts/generate-proto.mjs`
- `backend/server/pom.xml`

## Comments
- **Unit / Fake Tests (2026-12-02):**
  - `ExerciseMaxUnfinishedTest`: uses in-memory `JdbcClient` test double + mocked `SandboxGateway`/`ModelConfigService`; verifies `SELECT id FROM users WHERE id = ? FOR UPDATE` row lock, `codecraft.exercise.max-unfinished` enforcement (`ErrorCode.CONFLICT`), and slot release when state transitions to `ENDED`.
  - Existing unit suites (`AdminAuthzAndOriginBoundaryTest` 8, `CopilotAndExerciseInvariantsTest` 4, `PlatformBillingAndPromptInjectionTest` 4, `SecurityInvariantsTest` 5) + Checkstyle (0 violations) all passed.
  - Go sandbox (`Push-Location backend\sandbox; go vet ./...; go test -count=1 ./...; Pop-Location`): `internal/runner`, `internal/server`, `internal/workspace` passed (`go test -race ./...` failed on Windows due to missing MinGW `cgo` runtime DLL `0xc0000139`, unrelated to code changes).
- **Real Docker PostgreSQL 17 Integration Tests (2026-12-02):**
  - `SchemaCascadeIntegrationTest` (6 tests, ephemeral `postgres:17` container via Docker):
    1. Empty DB Flyway `V1__init.sql` migration succeeds (14 tables, 0 triggers).
    2. `DELETE FROM exercises` cascades to all exercise child tables while preserving `llm_usage_logs` (`exercise_id = NULL`); `DELETE FROM users` cascades all user-owned data including `model_configs`, `user_skills`, `exercises`, `llm_usage_logs`, and grandchildren.
    3. Concurrent duplicate `MAIN` tasks on `copilot_tasks` (`RUNNING` / `WAITING_APPROVAL`) rejected by `idx_copilot_tasks_one_active_main`, while `SUBAGENT` and post-completion `MAIN` tasks succeed.
    4. `test_runs` and `command_runs` partial unique indexes (`idx_test_runs_one_running`, `idx_command_runs_one_running`) enforce single `RUNNING` execution per exercise.
    5. `user_skills` case-insensitive unique index (`idx_user_skills_user_name_lower`), `model_configs` `chk_model_configs_scope_binding` + `idx_model_configs_personal_name`, and `llm_usage_logs.protocol` `CHECK` constraint verified.
    6. Concurrent `ExerciseService.create()` against real PostgreSQL `TransactionTemplate` enforces `max-unfinished=1` via `users ... FOR UPDATE` row lock (`ErrorCode.CONFLICT` on 2nd concurrent attempt; succeeds once ended).
- **Proto Regeneration Check (2026-12-02):**
  - Ran `node scripts/generate-proto.mjs` with cached `protoc 3.25.9` (`.m2`), `protoc-gen-go v1.36.12`, and `protoc-gen-go-grpc v1.6.2` (built from Go module cache): `GENERATE_EXIT=0`, `git diff --exit-code backend/sandbox/internal/gen/` `DIFF_EXIT=0` (zero diff).
