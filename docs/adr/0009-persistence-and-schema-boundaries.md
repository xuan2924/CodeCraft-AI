---
status: accepted
v3: current
---

# ADR-0009：持久层与 Schema 边界（JdbcClient + 物理外键）

## 背景

v2 使用 MyBatis 注解 Mapper（50 个 `@Mapper`，0 XML），数据库有 81 张表、74 个迁移，并在一段时间内移除物理外键、改用逻辑引用（`V13__logical_references`，已随 v3 压平删除）。v3 是一次破坏性瘦身：手写生产代码目标约 −70%，Java 主代码 651 → 45 文件，schema 压平为 14 表 / 1 个 `V1__init.sql`，同时移除了 MyBatis starter。

## 决策

1. **持久层使用 Spring `JdbcClient` + 手写 SQL/行映射**，不引入 ORM。当前 8 个 `JdbcClient` 类、94 条 SQL、4 处 JOIN；SQL 与调用点同处，事务仍用 `@Transactional`/`TransactionTemplate`。
2. **Schema 使用单文件 `V1__init.sql` 基线 + 追加迁移**；已发布迁移不可篡改。恢复物理外键（20 处：16 `ON DELETE CASCADE`、4 `ON DELETE SET NULL`），不使用触发器。
3. **级联边界**：CASCADE 仅用于严格归属父聚合、无独立审计价值的子表；账单/审计/历史引用默认用 `SET NULL` 或 `RESTRICT`。唯一例外是 `llm_usage_logs.user_id`：随用户删除（隐私优先，见决策 4）。每条级联边界由 `SchemaCascadeIntegrationTest` 在真实 PG17 验证。
4. **删除用户时，`llm_usage_logs` 随用户删除**（隐私优先）。这是产品决策；若未来需要对账/结算，改为可空 `user_id` + `SET NULL` 或匿名化，并更新测试。

## 理由

- 14 表、94 条简单 SQL 的规模下，50 个 Mapper 接口与实体映射层的成本大于收益；`JdbcClient` 保留 SQL-first 风格，减少依赖与“魔法”，便于人和 agent 追踪。
- 单 PostgreSQL、单体、单 schema 的部署下，物理外键是低成本的完整性保障；把归属校验与删除顺序全部推回 Service 会引入孤儿数据与漏清理风险。
- v2 的逻辑外键规则服务于当时的 `modules` 模块边界；v3 压平包结构后，该前提不再成立。

## 代价与复议条件

- 代价：手写行映射；SQL 是字符串，编译期不校验；复杂动态查询比 MyBatis 啰嗦；FK 会带来父行锁竞争，未来分库/分片会更困难。
- 复议条件：JOIN/动态 SQL 显著增多、需要复杂映射/缓存，或架构转为分库/分片时，重新评估 MyBatis/JOOQ 或逻辑外键；重新评估必须更新本 ADR。

## 聚合删除矩阵

| 父聚合 | 级联子表 |
|---|---|
| `users` | `model_configs`、`user_skills`、`exercises`、`llm_usage_logs` |
| `exercises` | `test_runs`、`command_runs`、`copilot_conversations`、`copilot_tasks`、`copilot_btw_messages`、`interviewer_messages`、`evaluation_reports` |
| `copilot_conversations` | `copilot_messages`、`copilot_followups`、`copilot_tasks` |
| `copilot_tasks` | 子任务（`parent_task_id`） |

历史保留引用：`exercises.selected_model_id`、`copilot_messages.subagent_task_id`、`llm_usage_logs.exercise_id`、`llm_usage_logs.model_config_id` 使用 `SET NULL`。

## 关键源码

- `backend/server/src/main/resources/db/migration/V1__init.sql`
- `backend/server/src/main/java/ai/codecraft/` 下的 `*Store` / `*Service`（`JdbcClient`）
- `backend/server/src/test/java/ai/codecraft/SchemaCascadeIntegrationTest.java`
