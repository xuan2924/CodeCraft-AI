# 33: 清除 application.yml 硬编码默认密码与危险默认开关

**What to fix:** 移除 `application.yml` 中硬编码的默认弱管理员密码 `admin12345` 与数据库密码 `codecraft`（敏感配置仅从 `.env`/环境变量注入），并将 `spring.flyway.baseline-on-migrate` 改回 `false` 避免静默接管非空库（与票 15 的 `allow-local-model-urls: false` 协同收口）。

**Blocked by:** 01

**Status:** done

**Source:** Standards & Spec review of ticket 01

## Acceptance Criteria
- [x] `application.yml` 移除 `bootstrap-admin-password` 的硬编码默认值 `admin12345` 与 `spring.datasource.password` 的硬编码默认值 `codecraft`，仅通过环境变量/`.env` 提供
- [x] `spring.flyway.baseline-on-migrate` 设为 `false`，确保非空未托管库不会静默跳过 `V1__init.sql`
- [x] 更新 `.env.example`（如存在）与 `scripts/dev.mjs` 确保本地开发开箱可用且不把真实凭据写入受跟踪代码
- [x] `mvn test` 通过

## References
- `backend/server/src/main/resources/application.yml:21,36,43,45`
- `AGENTS.md`（安全与提交约定）

## Comments

### Implementation & Verification Summary (Ticket 33)
- Removed hardcoded `codecraft` default from `spring.datasource.password` (`${POSTGRES_PASSWORD:}`) and `admin12345` from `codecraft.bootstrap-admin-password` (`${BOOTSTRAP_ADMIN_PASSWORD:}`), and set `spring.flyway.baseline-on-migrate: false` in `backend/server/src/main/resources/application.yml` (preserving `allow-local-model-urls: ${ALLOW_LOCAL_MODEL_URLS:false}` and 33MB Tomcat/multipart limits).
- Hardened `AuthService.bootstrapAdminIfEmpty()` to also reject blank/whitespace-only or oversized (`> 128`) `bootstrap-admin-password` values cleanly without NPE or weak fallback.
- Updated `.env.example` to match current v3 configuration (`POSTGRES_PASSWORD=`, `BOOTSTRAP_ADMIN_PASSWORD=`, `SPRING_PROFILES_ACTIVE=dev`, `APP_ENCRYPTION_KEY=`, `ALLOW_LOCAL_MODEL_URLS=false`, etc., with no hardcoded credentials) and updated `scripts/dev.mjs` `.env` credential loading (trimmed key check, quote stripping, fail-fast on missing `POSTGRES_PASSWORD`, default `SPRING_PROFILES_ACTIVE=dev` when `APP_ENCRYPTION_KEY` is unset).
- **Unit / fake tests (non-Docker):**
  - `Push-Location backend\server; mvn test; Pop-Location`: 40 tests run, 0 failures, 0 Checkstyle violations (`ApplicationConfigAndBootstrapTest` covers `application.yml` placeholders/defaults via `YamlPropertySourceLoader` + `MockEnvironment` and `AuthService.bootstrapAdminIfEmpty` via in-memory fake `JdbcClient`).
  - `node --check scripts/dev.mjs`: passed; running `node scripts/dev.mjs` without `POSTGRES_PASSWORD` exits with code 1 and actionable message.
- **Real Docker tests:** Not run in this ticket.
