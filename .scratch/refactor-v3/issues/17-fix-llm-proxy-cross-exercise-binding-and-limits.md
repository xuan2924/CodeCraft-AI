# 17: 修复 Host LLM Proxy 跨演练令牌绑定、32MB 请求上限与失败用量落库

**What to fix:** 在 Go 代理桥与 Java Proxy 之间建立演练身份绑定校验，阻断跨演练/非 ACTIVE 演练复用的 HMAC 令牌；将请求体上限修正为 32MB（含 Go `http.MaxBytesReader` 与 Spring/Tomcat 配置）；确保 429/SSRF/超限/流中断等所有失败路径均准确记录 `llm_usage_logs`；补齐容器内 LLM 环境变量接入与确定性测试。

**Blocked by:** 09

**Status:** done

**Source:** Spec review of ticket 09

## Acceptance Criteria
- [x] Go `StartProxyBridge` 注入与该 UDS 绑定的 `exerciseId`（配合内部 `rpcKey`/共享签名），Java `LlmProxyController`/Service 强制校验请求来源 `exerciseId == claims.exerciseId()` 且演练处于 `ACTIVE` 状态，跨演练复用返回 `403`
- [x] 将 `MAX_BODY_BYTES` 从 16MB 修正为 32MB，Go `proxy_bridge.go` 加 `http.MaxBytesReader(w, r.Body, 32<<20)`，验证 20KB/20MB 正常放行、>32MB 明确返回 `413`
- [x] 429 限流、SSRF 拒绝、请求体超限与流式传输中途失败均准确写入 `llm_usage_logs`（且流中断状态不误标为 `"OK"`），DB 写失败隔离不影响响应
- [x] 开发容器环境提供明确可用的代理入口（如本地 HTTP→UDS 或清晰的 `OPENAI_BASE_URL`/`ANTHROPIC_BASE_URL` 约定）且永不暴露原始 Key
- [x] 补齐确定性单测：跨演练令牌复用拒绝、O(1) 令牌桶 429、>16KB 通过与 >32MB 拒绝、成功/失败记账与 DB 异常隔离

## References
- `backend/server/src/main/java/ai/codecraft/model/{LlmProxyController,ProxyTokenService}.java`
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java:172-186`
- `backend/sandbox/internal/runner/{proxy_bridge.go,docker_pool.go:378,607-620}`
- 不变量 #4（`.scratch/refactor-v3/spec.md`）

## Comments

### 实施与验证（2026-12-02）
- **改动摘要**：
  - Go 侧：`StartProxyBridge` 强制绑定 `exerciseID` 并注入 `X-Proxy-Exercise-Id` 与 `X-Proxy-Bridge-Sig`（`SANDBOX_RPC_KEY` HMAC-SHA256），加 `http.MaxBytesReader(w, r.Body, 32<<20)`；`docker_pool.go` 检查 `StartProxyBridge` 启动错误，设置 `CODECRAFT_LLM_PROXY_SOCK` / `CODECRAFT_LLM_PROXY_BASE_URL` / `OPENAI_BASE_URL` / `ANTHROPIC_BASE_URL` 并在开发容器启动时拉起本地 `127.0.0.1:18080` → `/run/codecraft/proxy.sock` 轻量转发（仅传短期令牌，永不暴露原始 Key）。
  - Java 侧：`LlmProxyController` 校验 Go Bridge 签名、`sourceExerciseId == claims.exerciseId()` 及演练 `ACTIVE` 状态（跨演练/非 ACTIVE 返回 `403`）；`MAX_BODY_BYTES` 设为 32MB 并配置 Tomcat/Spring 33MB 限制；429/SSRF/413/流中断均落库 `llm_usage_logs`（流中断记 `STREAM_ERROR`，不误标 `"OK"`），DB 异常隔离不影响响应。
- **单测 / 替身测试（本机）**：
  - Java：`mvn test`（含 Checkstyle，15/15 通过，其中 `LlmProxyBindingAndLimitsTest` 6 项覆盖跨演练 403、非 ACTIVE 403、20KB/20MB 放行、>32MB 显式及流式 413、O(1) 可控时钟令牌桶 429、SSRF/流中断记账与 DB 故障隔离）。
  - Go：`go vet ./...` 通过；`go test -count=1 ./...` 全部通过（`internal/runner` 含跨语言 HMAC 向量校验、防篡改绑定、20KB/20MB/32MB+1 显式与 chunked 413、环境变量脱敏与 Java `ProxyRelay` HTTP→UDS 实测转发；Windows 宿主未使用 `-race` 因 MinGW DLL `0xc0000139`）。
- **真实 Docker 实跑**：未测（本机未启动完整容器化端到端联调）。
