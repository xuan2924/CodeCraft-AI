# 12: 修复管理员接口越权与跨站 Origin/WebSocket 边界缺口

**What to fix:** 修复 `POST /api/admin/models/{roleBinding}/test` 缺少管理员角色校验的越权漏洞，并在拦截器或统一边界兜底 `/api/admin/**`；收紧 `TraceAndOriginFilter` 的 `Origin`/`Sec-Fetch-Site` 写校验与 `X-Request-Id` 净化；移除 `WebSocketConfig` 中放行任意跨站源的 `"https://*"` 配置。

**Blocked by:** 02, 03

**Status:** ready-for-agent

**Source:** Standards & Spec review of tickets 02, 03

## Acceptance Criteria
- [ ] `POST /api/admin/models/{roleBinding}/test`（及所有 `/api/admin/**` 接口）拒绝普通用户，返回 `403 FORBIDDEN`；管理员可正常调用且可直接做题
- [ ] `TraceAndOriginFilter` 对跨站 `Origin` 与 `Sec-Fetch-Site: cross-site` 写请求全部拒绝，不再放行任意 `localhost/127.0.0.1` 未知端口，且 `X-Request-Id` 经安全转义/校验不拼出非法 JSON
- [ ] `WebSocketConfig` 移除 `"https://*"` 通配跨站源，仅允许受信任同源/显式白名单，并在握手前核验登录会话与跨站头
- [ ] 补齐确定性单测覆盖：普通用户访问 `/api/admin/**` 被拒、`Sec-Fetch-Site: cross-site` 被拒、`SameSite=Lax` Cookie 属性校验、WebSocket 跨站 Origin 被拒
- [ ] `mvn test` 通过

## References
- `backend/server/src/main/java/ai/codecraft/model/ModelController.java:87-92`
- `backend/server/src/main/java/ai/codecraft/auth/AuthInterceptor.java:25-37`
- `backend/server/src/main/java/ai/codecraft/common/TraceAndOriginFilter.java:34-46,62-75`
- `backend/server/src/main/java/ai/codecraft/exercise/WebSocketConfig.java:19-20`
- 不变量 #4（`.scratch/refactor-v3/spec.md`）

## Comments
