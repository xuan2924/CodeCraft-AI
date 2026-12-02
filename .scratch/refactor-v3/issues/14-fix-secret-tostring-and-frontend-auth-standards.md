# 14: 修复敏感 record 脱敏、common 包循环依赖与前端登录规范违规

**What to fix:** 为携带明文密钥/密码/Token 的 Java `record` 覆写 `toString()` 脱敏；消除 `HealthController` 导致的 `common ↔ redis` 循环依赖；修复前端 `auth.ts`、`api.ts`、`AppHeader.vue`、`LoginView.vue` 的规范硬违规（服务端状态归属、响应边界校验、命名路由、表单可访问性）。

**Blocked by:** 02

**Status:** done

**Source:** Standards review of ticket 02

## Acceptance Criteria
- [x] `AppProperties`、`AuthModels` 4 个密码 Request、`AuthService.LoginResult`、`RedisStateService.ControlLease` 全部覆写 `toString()` 隐藏明文凭证，并有单测断言 `toString()` 不含敏感值
- [x] 将 `HealthController` 移出 `ai.codecraft.common`（或抽象健康检查端口），彻底消除 `common ↔ redis` / `sandbox` 反向依赖
- [x] `AuthService` 仅对唯一约束违例转 `CONFLICT`，不再吞掉其他 DB 异常；`AuthController.me()` 与 `login()` 使用强类型 DTO 替代裸 `Map`
- [x] 前端：移除 `LoginView.vue` 硬编码默认用户名 `'admin'`，补齐 `<label for>`/`id`/`role="alert"` 可访问性；`AppHeader.vue` 与 `LoginView.vue` 跳转改用命名路由；`api.ts` 校验响应信封结构不再裸 `as` 断言；明确 `auth` 服务端状态与 TanStack Query 边界
- [x] Java `mvn test` 与前端 `typecheck`/`lint`/`test:unit` 全部通过

## References
- `backend/server/src/main/java/ai/codecraft/common/{AppProperties,HealthController}.java`
- `backend/server/src/main/java/ai/codecraft/auth/{AuthModels,AuthService,AuthController}.java`
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:92`
- `frontend/src/{stores/auth.ts,lib/api.ts,components/AppHeader.vue,views/LoginView.vue}`
- `backend/AGENTS.md:5,13`、`frontend/AGENTS.md:6,7,13,14`

## Comments

### 实施完成（2026-12-02，`fix/ticket-14`）
- **敏感 record 脱敏**：新增 `common.Secrets.mask`；`AppProperties`（含 `Sandbox`/`Proxy`/`Copilot` 嵌套 record）、`LoginRequest`/`CreateUserRequest`/`ChangePasswordRequest`/`ResetPasswordRequest`、`AuthService.LoginResult`、`RedisStateService.ControlLease` 均覆写 `toString()`；`SecretRedactionTest` 5 项断言不含明文。
- **包依赖**：`HealthController` 移至 `ai.codecraft.health`，`common` 包不再导入 `redis`/`sandbox`；`HealthControllerBoundaryTest` 3 项覆盖源码边界扫描与 UP/DEGRADED 响应。
- **认证契约**：`createUser` 仅捕获 `DuplicateKeyException` 转 `CONFLICT`；`me()`/`login()` 共用强类型 `AuthModels.SessionUserView`；`AuthServiceConflictMappingTest` 3 项、`AuthControllerTypedDtosTest` 2 项。
- **前端**：`LoginView` 默认用户名改空串、`label for`/`id`/`role="alert"`/`aria-invalid`、默认跳转命名路由并拒绝 `//` 开放重定向；`AppHeader` 全部命名路由；`api.ts` 运行时校验信封（`INVALID_RESPONSE`），拒绝畸形成功响应；新增 `lib/queryClient.ts` 与 `lib/auth.ts`（`AUTH_ME_QUERY_KEY`/`meQueryOptions`），Pinia `auth` 只保留 `ensureSession` 引导，用户实体由 TanStack Query 缓存承载，登录/登出 mutation 同步缓存；`SettingsView` 改读 `meQueryOptions`。
- **验证（本 worktree）**：
  - Java：`cd backend/server && ./mvnw test` → `Tests run: 96, Failures: 0, Errors: 0, Skipped: 0`，BUILD SUCCESS；其中 `SchemaCascadeIntegrationTest` 6 项使用 Testcontainers 真实 PostgreSQL 17.12。
  - 前端：`cd frontend && npm run typecheck` 通过；`npm run lint` 通过；`npm run test:unit` → 9 files / 32 tests passed。
  - 文档：`node scripts/verify.mjs --docs` → 0 error(s), 26 docs scanned。
- **未做真实 Docker/Redis 端到端手测**：本票新增测试均为确定性单测/替身测试；未运行浏览器级 e2e。
