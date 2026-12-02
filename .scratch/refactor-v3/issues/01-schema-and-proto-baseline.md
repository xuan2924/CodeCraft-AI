# 01: 底座：单文件 schema 与 sandbox.proto 契约

**What to build:** 空库只靠 `V1__init.sql` 就能起库，所有业务表用真外键 + `ON DELETE CASCADE`，没有触发器；Java 与 Go 共用一份约 10 个 RPC 的 `sandbox.proto`，生成桩代码与 proto 一致。属于预重构（宽重构例外），不要求端到端演示。

**Blocked by:** None (can start immediately)

**Status:** ready-for-agent

- [ ] 空 PostgreSQL 上 Flyway 只执行 `V1__init.sql` 成功，表数约 15，含 `llm_usage_log`
- [ ] schema 中无触发器、无 Outbox / 配额 / 暂停 / 冻结 / 工单表
- [ ] 删除用户或演练时级联生效，有测试库测试证明
- [ ] 重新运行 proto 生成后 Go 桩代码无 diff
- [ ] 74 个旧迁移中仍被新代码依赖的约束（如未结束演练上限、唯一约束）在 V1 中有对应

## Review scope

- Commits：`a879292`、`68f2e07`
- 路径：`backend/proto/`、`backend/sandbox/internal/gen/`、`backend/server/src/main/resources/db/migration/`、服务端依赖与配置文件

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java `mvn test` 与 Go `go test -v ./...` / `go vet ./...` 通过，但全仓无连接测试库验证 Flyway 与级联删除的自动化测试。
  - `protoc` / `protoc-gen-go` 本机未安装，未实跑 `node scripts/generate-proto.mjs` 重生成 diff（静态核对确认 `sandbox.proto` 与 `backend/sandbox/internal/gen/*.pb.go` 字段及 13 个 RPC 一致）。
- **真实 Docker 实跑（Docker 29.4.0 + `postgres:17`）**：
  - 空库执行 `V1__init.sql` 成功（`MIGRATION_EXIT=0`），共创建 **14** 张表（含 `llm_usage_logs`）、**0** 个触发器，无 Outbox/配额/暂停/冻结/工单表。
  - 级联实测：插入 `users` → `exercises` → `test_runs` + `copilot_conversations` 后执行 `DELETE FROM users`，剩余 `exercises=0, test_runs=0, copilot_conversations=0`，`ON DELETE CASCADE` 生效；`users_role_check` 成功拦截非法角色 `'CANDIDATE'`。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`application.yml:21,45`**（`AGENTS.md` 安全与提交约定：凭据仅放 `.env`，禁止写入受跟踪配置）：`bootstrap-admin-password` 硬编码弱默认密码 `admin12345`，`spring.datasource.password` 硬编码默认密码 `codecraft`。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- **`application.yml:36,43`**（不安全默认）：`allow-local-model-urls` 默认 `true`（fail-open SSRF）；`baseline-on-migrate: true` 会静默接管非空库。
- **`sandbox.proto:86,131,138,167,173,186,194-195`**（*Primitive Obsession*）：8 处受限状态/类型字段用裸 `string` 而非 `enum`；`ExecutionEvent` 未用 `oneof`。
- **`V1__init.sql:13-33,195`**（不变量缺失）：`model_configs` 缺 `scope`/`owner_user_id`/`role_binding` 联合 `CHECK` 约束；`llm_usage_logs.protocol` 缺 `CHECK`。
- **`sandbox.proto:150,208`**：`llm_proxy_token` 在生成类默认 `toString()`/`String()` 中明文输出，调用侧须禁直接打印整条请求。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `backend/AGENTS.md:6,12`（无物理外键/级联、MyBatis）与 v3 `V1__init.sql` 真外键 + `JdbcClient` 冲突。
- `GLOSSARY.md:18,31` & `docs/agents/risk-first-delivery.md:8`（11 态、`gateEpoch`/`hostEpoch`/`meterEpoch`）与 `V1__init.sql` 3 态及 `sandbox.proto` `fence_epoch` 冲突。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **缺少测试库迁移与级联删除自动化测试（AC #3 未满足）**：全仓无连接测试库验证 Flyway 与级联删除的 IT/单测（`pom.xml` 也移除了 `maven-failsafe-plugin`）。
2. **旧迁移关键约束缺失（AC #5 未满足）**：原 `V4`/`V73` 未结束演练上限（及 `workspace.admission.max-unfinished`）、原 `V26`/`V60` `copilot_tasks` 单活跃主任务部分唯一索引、原 `V9`/`V41` 单活跃测试/命令及 `V19` 个人模型名不区分大小写唯一索引未迁入 `V1__init.sql`。
3. **Proto 重生成实跑未验证**：本机缺 `protoc`，仅完成静态比对（13 RPC / 29 message 一致）。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- 计划移除项已全部落地（14 表、0 触发器，无 RabbitMQ/PDFBox/Captcha/MyBatis/旧 proto）；误删了 `workspace.admission.max-unfinished`、上述并发唯一约束与 `maven-failsafe-plugin`。

**(c) 实现有误 (Incorrect Implementation)**
1. **`user_skills` 唯一约束与查询大小写不匹配**：`V1__init.sql:46` `UNIQUE(user_id, name)` 区分大小写，而 `SkillService:59-64` 用 `lower(name)=lower(?)` + `.optional()`，同名异写触发 500。
2. **`application.yml:36,43` 默认值偏离规格**：`allow-local-model-urls` 默认 `true`；`baseline-on-migrate: true`。
3. **轻微命名偏差**：表名 `llm_usage_logs`（规格写 `llm_usage_log`），与代码一致。

**Summary:** Standards: 1 hard violation, 4 smell groups (worst: `application.yml:45` 硬编码弱默认管理员密码 `admin12345`); Spec: 3 missing/partial items, 3 incorrect implementations (worst: `V1__init.sql` 丢失旧迁移关键并发/上限约束且缺自动化测试库迁移与级联测试).

**已建修复票**：`32-fix-schema-constraints-and-cascade-it.md`、`33-fix-application-yml-secrets-and-defaults.md`（以及 `15-fix-ssrf-default-and-ipv6-bypass.md` 覆盖 `allow-local-model-urls`）。
