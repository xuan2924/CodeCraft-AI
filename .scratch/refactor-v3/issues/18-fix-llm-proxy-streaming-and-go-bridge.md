# 18: 修复 Host LLM Proxy 流式取消与 Go proxy_bridge 规范/资源缺陷

**What to fix:** 将 `LlmProxyController` 中的业务逻辑下沉到独立 Service，修复响应已提交后抛 `BusinessException` 的二次写响应冲突，支持客户端断开时及时取消上游流，并限制异步写库并发；按 Go 规范修复 `proxy_bridge.go` 的错误包装、吞错、`http.Client.Timeout` 误杀长流、goroutine 退出同步与 `docker_pool.go` 忽略启动错误的问题。

**Blocked by:** 09

**Status:** done

**Source:** Standards & Spec review of ticket 09

## Acceptance Criteria
- [x] 抽取 `LlmProxyService`，`LlmProxyController` 仅负责路由与响应映射；流式写入已提交后遇到异常不再抛出 `BusinessException` 触发全局异常处理器冲突
- [x] 客户端断开时立即取消上游 HTTP 请求（含首字节等待与流式读区间）；异步写 `llm_usage_logs` 具备有界并发控制（如信号量/有界队列）
- [x] `ProxyTokenService` 对畸形 UUID/载荷统一转为 `BusinessException(UNAUTHORIZED)`；`RedisStateService.allowRateLimit` 区分 Redis 不可用与真正超限
- [x] Go `proxy_bridge.go`：导出 API 补全注释；错误用 `fmt.Errorf("...: %w", err)` 包装；检查并处理 `os.Chmod`/`resp.Body.Close()`/`w.Write`/`Shutdown`/`os.Remove` 错误；移除截断长流的 `http.Client.Timeout=150s`（改用 `ResponseHeaderTimeout` + `r.Context()` 取消）；设置 `ReadHeaderTimeout`、剔除 hop-by-hop 头、删除死代码 `noopCloser`；绑定 `ctx` 并等待 `srv.Serve` goroutine 退出
- [x] `docker_pool.go:378` 不再忽略 `StartProxyBridge` 返回错误；为 `proxy_bridge.go` 补齐 Go 单元测试（含客户端中途断连取消上游）

## References
- `backend/server/src/main/java/ai/codecraft/model/{LlmProxyController,LlmProxyService,ProxyTokenService}.java`
- `backend/server/src/main/java/ai/codecraft/redis/RedisStateService.java`
- `backend/sandbox/internal/runner/{proxy_bridge.go,proxy_bridge_test.go,docker_pool.go:378}`
- `backend/AGENTS.md:8,12,15,19-21`

## Comments
- **Unit / Fake Tests (2026-12-02):**
  - Java (`Push-Location backend\server; mvn test; Pop-Location`): Checkstyle 0 violations; 42/42 tests passed (`LlmProxyServiceSafetyTest` 5/5, `LlmProxyBindingAndLimitsTest` 6/6, `SsrfAndCipherTest` 10/10, `SecurityInvariantsTest` 5/5, `AdminAuthzAndOriginBoundaryTest` 8/8, `CopilotAndExerciseInvariantsTest` 4/4, `PlatformBillingAndPromptInjectionTest` 4/4). Uses mock/fake `HttpURLConnection`, `StringRedisTemplate`, `ModelConfigService`, `ExerciseService`, and local `HttpServer`.
  - Go (`Push-Location backend\sandbox; go vet ./...; go test -count=1 ./...; Pop-Location`): `go vet` clean; all packages passed (`internal/runner`, `internal/server`, `internal/workspace`) including new `TestProxyBridgeClientDisconnectCancelsUpstreamTTFBAndStream` and `TestProxyBridgeStripsHopByHopHeadersAndContextShutdown` over real UDS + `httptest.Server`.
- **Real Docker Tests:** Not run in this ticket (no `DockerPool` live container invocation; `docker_pool.go` `StartProxyBridge` error handling was already in place from ticket 17).
