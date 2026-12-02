# 14: 修复敏感 record 脱敏、common 包循环依赖与前端登录规范违规

**What to fix:** 为携带明文密钥/密码/Token 的 Java `record` 覆写 `toString()` 脱敏；消除 `HealthController` 导致的 `common ↔ redis` 循环依赖；修复前端 `auth.ts`、`api.ts`、`AppHeader.vue`、`LoginView.vue` 的规范硬违规（服务端状态归属、响应边界校验、命名路由、表单可访问性）。

**Blocked by:** 02

**Status:** ready-for-agent

**Source:** Standards review of ticket 02

## Acceptance Criteria
- [ ] `AppProperties`、`AuthModels` 4 个密码 Request、`AuthService.LoginResult`、`RedisStateService.ControlLease` 全部覆写 `toString()` 隐藏明文凭证，并有单测断言 `toString()` 不含敏感值
- [ ] 将 `HealthController` 移出 `ai.codecraft.common`（或抽象健康检查端口），彻底消除 `common ↔ redis` / `sandbox` 反向依赖
- [ ] `AuthService` 仅对唯一约束违例转 `CONFLICT`，不再吞掉其他 DB 异常；`AuthController.me()` 与 `login()` 使用强类型 DTO 替代裸 `Map`
- [ ] 前端：移除 `LoginView.vue` 硬编码默认用户名 `'admin'`，补齐 `<label for>`/`id`/`role="alert"` 可访问性；`AppHeader.vue` 与 `LoginView.vue` 跳转改用命名路由；`api.ts` 校验响应信封结构不再裸 `as` 断言；明确 `auth` 服务端状态与 TanStack Query 边界
- [ ] Java `mvn test` 与前端 `typecheck`/`lint`/`test:unit` 全部通过

## References
- `backend/server/src/main/java/ai/codecraft/common/{AppProperties,HealthController}.java`
- `backend/server/src/main/java/ai/codecraft/auth/{AuthModels,AuthService,AuthController}.java`
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:92`
- `frontend/src/{stores/auth.ts,lib/api.ts,components/AppHeader.vue,views/LoginView.vue}`
- `backend/AGENTS.md:5,13`、`frontend/AGENTS.md:6,7,13,14`

## Comments
