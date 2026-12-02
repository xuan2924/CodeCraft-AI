# 02: 登录与多标签页控制权

**What to build:** 用户（含管理员）登录后会话存在 Redis；跨站写请求被 `Origin`/`Sec-Fetch-Site` 拦截；同一用户打开第二个标签页可接管控制权，旧标签页的写请求收到 `409 STALE_CONTROL`。

**Blocked by:** 01

**Status:** ready-for-agent

- [ ] 登录、登出、会话过期走 Redis Session，无 `identity_user FOR UPDATE`
- [ ] 跨站 `Origin` / `Sec-Fetch-Site: cross-site` 的写请求被拒，同站放行；Cookie 为 `SameSite=Lax`
- [ ] Lua CAS 一次原子完成 acquire / takeover / Token 校验，并发抢占测试只有一方成功
- [ ] 旧标签页写请求返回 `409 STALE_CONTROL`，前端给出明确提示
- [ ] 普通用户不能访问管理员接口；管理员可直接做题

## Review scope

- Commits：`1d161cb`（auth / redis / common 部分）、`7722c9e`（LoginView、stores/auth、api 拦截）
- 删除核对：`a63e141` 中 identity 模块（Captcha、Argon2、撤销栅栏）
- 路径：`backend/server/src/main/java/ai/codecraft/{auth,redis,common}/`、`frontend/src/views/LoginView.vue`、`frontend/src/stores/auth.ts`、`frontend/src/lib/api.ts`

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java：`mvn test`（`backend/server`）通过——Checkstyle 0 违规，共 9 项单测通过（`SecurityInvariantsTest` 5 项、`CopilotAndExerciseInvariantsTest` 4 项）；但未覆盖 `AuthService`、`AuthInterceptor`、`RedisStateService` 与角色权限。
  - Frontend：`npm run typecheck`、`npm run lint`、`npm run test:unit`（`frontend`）全部通过（1 文件 3 用例，`workspace.test.ts`），无登录与控制权前端单测。
- **真实 Docker / Redis 实跑**：未测（本票尚无 Redis 并发抢占集成测试）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **敏感 `record` 未在 `toString()` 脱敏**（`backend/AGENTS.md:13`）：`AppProperties.java:7-26`、`AuthModels.java:17-23`、`AuthService.java:56`（`LoginResult.rawToken`）、`RedisStateService.java:92`（`ControlLease.token`）未覆写 `toString()`，明文暴露密钥/密码/Token。
2. **`common` 反向依赖形成包循环**（`backend/AGENTS.md:5`）：`HealthController.java:3-4` 位于 `ai.codecraft.common` 却导入 `RedisStateService` 与 `SandboxRouter`，与 `RedisStateService.java:3-4` 形成 `common ↔ redis` 循环依赖。
3. **服务端实体写入 Pinia**（`frontend/AGENTS.md:6`）：`frontend/src/stores/auth.ts:7,12,21` 将 `/api/auth/me`、`/login` 返回的 `UserInfo` 存入 Pinia `ref`。
4. **外部响应未校验且断言绕过边界**（`frontend/AGENTS.md:7`）：`frontend/src/lib/api.ts:63,70` 直接 `JSON.parse(text) as ApiEnvelope<T>` 并以 `undefined as T` 兜底。
5. **硬编码路径未用命名路由**（`frontend/AGENTS.md:13`）：`AppHeader.vue:11,19,27,34` 与 `LoginView.vue:21-22` 使用字符串路径而非 `router.ts` 命名路由。
6. **登录表单缺少可访问性关联**（`frontend/AGENTS.md:14`）：`LoginView.vue:53-77` 的 `<label>` 缺 `for`、`<input>` 缺 `id`/`aria-label`，错误块缺 `role="alert"`。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Divergent Change*：`RedisStateService.java:28-259` 混杂 5 类职责；`frontend/src/lib/api.ts:73-237` 堆砌 6 域 API。
- *Primitive Obsession*：`AuthController.java:61,93` 使用裸 `Map`（且 `me()` 与 `login()` 返回结构不一致）；`RedisStateService.java:37,51,102` 用原始 `List`/`Map<Object, Object>`。
- *注入与吞异常*：`TraceAndOriginFilter.java:34-46` 未净化 `X-Request-Id` 直接拼接 JSON；`AuthService.java:148-150` `catch (Exception)` 笼统转 `CONFLICT` 掩盖 DB 错误。
- *可测试性与细节*：`RedisStateService.java:177` 与 `AuthService.java:151` 未注入 `Clock`；`LoginView.vue:11` 硬编码默认用户名 `'admin'`。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `backend/AGENTS.md:5,12,15`（`ai.codecraft.modules`、MyBatis、有界线程池）与 v3 扁平包、`JdbcClient`、虚拟线程冲突。
- `frontend/AGENTS.md:5,11,13`（已删 `*Api.ts`/`src/api/request.ts`/`src/routes.ts`/`tokens.ts`/`src/components/ui/`）与 v3 实现冲突。
- `GLOSSARY.md:30-31` & `docs/agents/risk-first-delivery.md:8`（`X-Operation-Credential`、`gateEpoch`）与 v3（`X-Control-Token`、`generation` 兼作 `fenceEpoch`）冲突。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **核心测试大面积缺失**：全仓无 `RedisStateService` 单测及并发抢占测试；`verifyControl`（`RedisStateService.java:146-158`）为 `HMGET`+`EXPIRE` 两步非 Lua 实现；`SecurityInvariantsTest.java:125-144` 未覆盖 `Sec-Fetch-Site: cross-site`、`SameSite=Lax` Cookie、Redis Session 生命周期及角色权限。
2. **多写接口与前端 `409 STALE_CONTROL` 覆盖不全**：`DELETE /api/exercises/{id}`、`PUT /api/exercises/{id}/settings`（`ExerciseController.java:73-86`）、`POST .../copilot/conversations`、`/btw`（`CopilotController.java:40,129`）、`POST .../interviewer/messages`、`.../report/retry`（`AiController.java:33,48`）未校验 `X-Control-Token`；前端仅 `saveCurrentFile`（`stores/workspace.ts:149`）切 `STALE`，`WorkspaceView.vue:145-265` 其余写操作未统一处理 `STALE_CONTROL`。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- `a63e141` 已完整删除旧 `modules/identity/`（Captcha、Argon2、DB CSRF、撤销栅栏、`identity_user FOR UPDATE`）；`18e0124` 已完整删除旧 `frontend/src/auth/` 与 `src/api/`。无生产功能误删，但旧鉴权测试未补回；除 `ErrorBoundary.vue` 外无明显范围蔓延。

**(c) 实现有误 (Incorrect Implementation)**
1. `ModelController.java:87-92`：`POST /api/admin/models/{roleBinding}/test` 未调 `AuthService.requireAdmin(admin)`（`AuthInterceptor.java:25-37` 也未统一拦 `/api/admin/**`），普通用户可越权访问管理员接口。
2. `RedisStateService.java:51-56`：`TAKEOVER_CONTROL_SCRIPT` 无条件 `generation + 1` 并返回 `ACQUIRED`，未校验 expected generation CAS，并发两次 takeover 均成功。
3. `TraceAndOriginFilter.java:62-75` & `WebSocketConfig.java:19-20`：缺少 `Origin` 直接放行且无条件放行任意 `localhost/127.0.0.1` 端口；终端 WS 握手为 GET 绕过过滤器且 `setAllowedOriginPatterns` 配置 `"https://*"` 放行任意跨站 HTTPS 源。

**Summary:** Standards: 6 hard violations, 4 smell groups (worst: `AppProperties`/`AuthModels`/`LoginResult`/`ControlLease` 等敏感 `record` 未在 `toString()` 脱敏); Spec: 2 missing/partial areas, 3 incorrect implementations (worst: `ModelController.java:87-92` `POST /api/admin/models/{roleBinding}/test` 缺失管理员角色校验，普通用户可越权访问管理员接口).

**已建修复票**：`12-fix-admin-authz-and-origin-boundary.md`、`13-fix-tab-control-cas-and-stale-coverage.md`、`14-fix-secret-tostring-and-frontend-auth-standards.md`。
