# 33: 清除 application.yml 硬编码默认密码与危险默认开关

**What to fix:** 移除 `application.yml` 中硬编码的默认弱管理员密码 `admin12345` 与数据库密码 `codecraft`（敏感配置仅从 `.env`/环境变量注入），并将 `spring.flyway.baseline-on-migrate` 改回 `false` 避免静默接管非空库（与票 15 的 `allow-local-model-urls: false` 协同收口）。

**Blocked by:** 01

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 01

## Acceptance Criteria
- [ ] `application.yml` 移除 `bootstrap-admin-password` 的硬编码默认值 `admin12345` 与 `spring.datasource.password` 的硬编码默认值 `codecraft`，仅通过环境变量/`.env` 提供
- [ ] `spring.flyway.baseline-on-migrate` 设为 `false`，确保非空未托管库不会静默跳过 `V1__init.sql`
- [ ] 更新 `.env.example`（如存在）与 `scripts/dev.mjs` 确保本地开发开箱可用且不把真实凭据写入受跟踪代码
- [ ] `mvn test` 通过

## References
- `backend/server/src/main/resources/application.yml:21,36,43,45`
- `AGENTS.md`（安全与提交约定）

## Comments
