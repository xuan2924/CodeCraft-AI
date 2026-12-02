# 12: 修复管理员接口越权与跨站 Origin/WebSocket 边界缺口

**What to fix:** 修复 `POST /api/admin/models/{roleBinding}/test` 缺少管理员角色校验的越权漏洞，并在拦截器或统一边界兜底 `/api/admin/**`；收紧 `TraceAndOriginFilter` 的 `Origin`/`Sec-Fetch-Site` 写校验与 `X-Request-Id` 净化；移除 `WebSocketConfig` 中放行任意跨站源的 `"https://*"` 配置。

**Blocked by:** 02, 03

**Status:** done

**Source:** Standards & Spec review of tickets 02, 03

## Acceptance Criteria
- [x] `POST /api/admin/models/{roleBinding}/test`（及所有 `/api/admin/**` 接口）拒绝普通用户，返回 `403 FORBIDDEN`；管理员可正常调用且可直接做题
- [x] `TraceAndOriginFilter` 对跨站 `Origin` 与 `Sec-Fetch-Site: cross-site` 写请求全部拒绝，不再放行任意 `localhost/127.0.0.1` 未知端口，且 `X-Request-Id` 经安全转义/校验不拼出非法 JSON
- [x] `WebSocketConfig` 移除 `"https://*"` 通配跨站源，仅允许受信任同源/显式白名单，并在握手前核验登录会话与跨站头
- [x] 补齐确定性单测覆盖：普通用户访问 `/api/admin/**` 被拒、`Sec-Fetch-Site: cross-site` 被拒、`SameSite=Lax` Cookie 属性校验、WebSocket 跨站 Origin 被拒
- [x] `mvn test` 通过

## References
- `backend/server/src/main/java/ai/codecraft/model/ModelController.java:87-92`
- `backend/server/src/main/java/ai/codecraft/auth/AuthInterceptor.java:25-37`
- `backend/server/src/main/java/ai/codecraft/common/TraceAndOriginFilter.java:34-46,62-75`
- `backend/server/src/main/java/ai/codecraft/exercise/WebSocketConfig.java:19-20`
- 不变量 #4（`.scratch/refactor-v3/spec.md`）

## Comments
- **实现摘要**：
  - `ModelController.testPlatform` 补齐 `AuthService.requireAdmin(admin)`，`AuthInterceptor` 对所有 `/api/admin/**`（含重复斜杠/矩阵参数变体）统一强制管理员角色校验，同时保持管理员对 `/api/exercises` 等普通演练路由的正常访问。
  - 新增 `OriginPolicy` 统一解析并规范化 `codecraft.public-origin` 显式白名单（本地回环仅允许精确配置的同 scheme 同端口 `localhost`/`127.0.0.1` 对应地址，拒绝未知端口及跨站/非回环环境下的回环源）；`TraceAndOriginFilter` 接入 `OriginPolicy` 拦跨站 `Origin`、`Sec-Fetch-Site: cross-site` 及无白名单 `Origin` 的 `same-site`，并用正则校验净化 `X-Request-Id` + Jackson 序列化 403 JSON。
  - `WebSocketConfig` 移除 `"https://*"`、`http://localhost:*`、`http://127.0.0.1:*` 通配配置，改用 `setAllowedOrigins(originPolicy.allowedOrigins())` 并挂载 `TerminalHandshakeInterceptor` 在 HTTP 101 升级前校验 `Origin`/`Sec-Fetch-Site` 与登录会话 Cookie（`TerminalWsHandler` 复用握手阶段已认证会话）。
- **验证记录（单元测试/替身，未涉及真实 Docker）**：
  - `Push-Location backend\server; mvn test; Pop-Location`：Checkstyle 0 违规，17/17 用例全部通过（含新增 `AdminAuthzAndOriginBoundaryTest` 8 条确定性单测，覆盖普通用户访问 `/api/admin/**` 403、管理员正常调用与做题路由放行、未知本地端口与 `Sec-Fetch-Site: cross-site`/`same-site` 403、恶意 `X-Request-Id` 净化与合法 JSON、`WebSocketConfig` 显式白名单与握手前跨站/未登录拦截、`SameSite=Lax` + `HttpOnly` Cookie 属性校验）。
