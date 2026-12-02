# 17: 修复 Host LLM Proxy 跨演练令牌绑定、32MB 请求上限与失败用量落库

**What to fix:** 在 Go 代理桥与 Java Proxy 之间建立演练身份绑定校验，阻断跨演练/非 ACTIVE 演练复用的 HMAC 令牌；将请求体上限修正为 32MB（含 Go `http.MaxBytesReader` 与 Spring/Tomcat 配置）；确保 429/SSRF/超限/流中断等所有失败路径均准确记录 `llm_usage_logs`；补齐容器内 LLM 环境变量接入与确定性测试。

**Blocked by:** 09

**Status:** ready-for-agent

**Source:** Spec review of ticket 09

## Acceptance Criteria
- [ ] Go `StartProxyBridge` 注入与该 UDS 绑定的 `exerciseId`（配合内部 `rpcKey`/共享签名），Java `LlmProxyController`/Service 强制校验请求来源 `exerciseId == claims.exerciseId()` 且演练处于 `ACTIVE` 状态，跨演练复用返回 `403`
- [ ] 将 `MAX_BODY_BYTES` 从 16MB 修正为 32MB，Go `proxy_bridge.go` 加 `http.MaxBytesReader(w, r.Body, 32<<20)`，验证 20KB/20MB 正常放行、>32MB 明确返回 `413`
- [ ] 429 限流、SSRF 拒绝、请求体超限与流式传输中途失败均准确写入 `llm_usage_logs`（且流中断状态不误标为 `"OK"`），DB 写失败隔离不影响响应
- [ ] 开发容器环境提供明确可用的代理入口（如本地 HTTP→UDS 或清晰的 `OPENAI_BASE_URL`/`ANTHROPIC_BASE_URL` 约定）且永不暴露原始 Key
- [ ] 补齐确定性单测：跨演练令牌复用拒绝、O(1) 令牌桶 429、>16KB 通过与 >32MB 拒绝、成功/失败记账与 DB 异常隔离

## References
- `backend/server/src/main/java/ai/codecraft/model/{LlmProxyController,ProxyTokenService}.java`
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:172-186`
- `backend/sandbox/internal/runner/{proxy_bridge.go,docker_pool.go:378,607-620}`
- 不变量 #4（`.scratch/refactor-v3/spec.md`）

## Comments
