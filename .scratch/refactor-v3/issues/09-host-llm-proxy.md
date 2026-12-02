# 09: Host LLM Proxy

**What to build:** 开发容器内的工具调用 LLM 时，只持有短期 HMAC 令牌，经 Go 反向转发到 Java Host LLM Proxy，由 Proxy 换上用户的真实 Key 流式透传；令牌桶限流；请求体上限 32MB；每次调用结束异步写入 `llm_usage_log`。

**Blocked by:** 03, 06

**Status:** ready-for-agent

- [ ] 容器环境变量、文件、响应中均不出现原始 Key
- [ ] 令牌过期、签名错误、跨演练复用均被拒
- [ ] O(1) 单 Key 令牌桶 Lua 限流，超限返回明确状态码
- [ ] 超过 16KB 的请求体正常转发（回归旧截断问题），超过 32MB 被拒
- [ ] 流式响应逐块透传，客户端断开时上游被取消
- [ ] 成功与失败调用都写 `llm_usage_log`，写失败不影响转发

## Review scope

- Commits：`1d161cb`（Host LLM Proxy、限流部分）、`47e8c04`（Go 反向转发部分）
- 删除核对：`54292a5` 中旧限流 Lua 脚本与费率表
- 路径：`backend/server/src/main/java/ai/codecraft/model/`（Proxy 相关）、`backend/server/src/main/java/ai/codecraft/redis/`、Go 转发代码

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java：`mvn test` 通过（`SecurityInvariantsTest` 仅测 `ProxyTokenService` 签发/篡改/过期，无 `LlmProxyController` 与令牌桶限流测试）。
  - Go：`go test -v ./...` & `go vet ./...` 通过，但 `codecraft.local/sandbox/internal/runner`（含 `proxy_bridge.go`）为 `[no test files]`。
- **真实 Docker 实跑**：未测（本票尚无容器内经 UDS 调 Proxy 端到端测试）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`proxy_bridge.go:29,32,37,39,72,84,108-110`**（`backend/AGENTS.md:20`）：裸返回 `err` 未用 `%w` 包装；吞掉 `os.Chmod`、`resp.Body.Close()`、`w.Write`（客户端断连后仍空读上游流）及 `Close()` 内 `Shutdown`/`listener.Close`/`os.Remove` 错误。
2. **`proxy_bridge.go:23,57,95-98,102`**（`backend/AGENTS.md:8,19,21`）：导出 API `StartProxyBridge`/`Close` 缺注释；`go srv.Serve(ln)` 吞错且无退出同步与 `ctx` 绑定；缺 `ReadHeaderTimeout` 与 `http.MaxBytesReader` 限界。
3. **`LlmProxyController.java:37-253`**（`backend/AGENTS.md:12`）：253 行 Controller 内联鉴权、限流、配置解析、SSRF 校验、流式转发、用量解析与异步入库，未下沉至 Service。
4. **`LlmProxyController.java:120-141`**（`backend/AGENTS.md:15`）：响应 `setStatus`+`flush` 提交后，流中断进入 `catch (Exception)` 抛 `BusinessException` 引发二次写响应冲突；`virtualExecutor.execute` 写库无并发上限/背压。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Speculative Generality*：`proxy_bridge.go:113-117` 死代码 `noopCloser`；`L42` `http.Client.Timeout=150s` 会截断长流式响应；`L73-76` 透传 hop-by-hop 响应头。
- *Divergent Change / Primitive Obsession*：`LlmProxyController.java:80,191-204,206-243` 硬编码限流 `60, 1.0`；`appendTail` 超 64KB 后每 8KB 全量拷贝；双协议 header 与 usage 解析紧耦合。
- *Divergent Change*：`RedisStateService.java:28-259` 单类耦合 6 域；`L177` 直调 `System.currentTimeMillis()`；`L180` 将 Redis `null` 误报 `RATE_LIMITED`；`L214-226` 吞异常。
- *Primitive Obsession*：`ProxyTokenService.java:47,68-76` `|` 拼接按位解析，异常载荷下 `UUID.fromString` 抛原始 `IllegalArgumentException`。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `backend/AGENTS.md:5,12,15`（`ai.codecraft.modules`、MyBatis、传统线程池队列）与 v3 扁平包、`JdbcClient`、虚拟线程冲突。
- `GLOSSARY.md:30-31` & `docs/agents/risk-first-delivery.md:8-9`（`DISPATCHED` 预留结算）与 v3 Redis 令牌桶 + 异步 best-effort 记账冲突。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **跨演练令牌复用未校验**：`ProxyTokenService.verify()`（`:53-77`）仅验签和过期；`LlmProxyController.forward()`（`:78-84`）未核对请求来源容器绑定的 `exerciseId`（也未校验演练是否 `ACTIVE`）。Go `StartProxyBridge`（`proxy_bridge.go:23,52-66`）未注入演练绑定头或内部鉴权密钥，演练 A 令牌可在演练 B 或外部直接复用。
2. **断连取消上游仅部分实现**：`LlmProxyController.java:111-128` 同步阻塞 `sharedHttpClient.send()` 与 `in.read()`，客户端断开时上游不被及时取消；Go `proxy_bridge.go:84` 忽略 `w.Write` 错误。
3. **测试严重缺失**：仅 `SecurityInvariantsTest.java:84-115` 测签发/篡改/过期，缺跨演练复用、429 限流、>16KB 与 >32MB、流式逐块透传与断连取消、成功/失败写 `llm_usage_logs` 及写失败隔离测试；`proxy_bridge.go` 无单测。
4. **容器代理接入不完整**：`docker_pool.go:607-620` 仅设 `CODECRAFT_LLM_PROXY_SOCK`，无 `OPENAI_BASE_URL`/`ANTHROPIC_BASE_URL` 或本地 HTTP→UDS 桥接。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- `54292a5` 已删除 `ratelimit/concurrent-lease.lua`、`sliding-window.lua`、`pricing/deepseek-2026-11-15.json`，无残留引用、无误删；无功能级范围蔓延，但旧代理/限流测试未补回。

**(c) 实现有误 (Incorrect Implementation)**
1. **请求体上限为 16MB 而非 32MB**：`LlmProxyController.java:39,182-183` 硬编码 `MAX_BODY_BYTES = 16 * 1024 * 1024`（误拒 16–32MB 请求）；Go `proxy_bridge.go:57` 未加 `http.MaxBytesReader`；`application.yml` 未显式配置 32MB 上限。
2. **失败调用漏记/错记 `llm_usage_logs`**：`LlmProxyController.java:80-86` 的 429、SSRF、超限拦截位于 `try/finally` 外不落库；200 响应后流中断仍误记为 `"OK"`。
3. **Go 转发隐患**：`docker_pool.go:378` 忽略 `StartProxyBridge` 返回错误；`proxy_bridge.go:42` 设置 `http.Client.Timeout = 150s` 会误杀长流式响应。

**Summary:** Standards: 4 hard violations, 4 smell groups (worst: `proxy_bridge.go` 多处未 `%w` 包装、吞掉 `Close`/`w.Write`/`Shutdown` 错误且 goroutine 无退出同步与 `ctx` 绑定); Spec: 4 missing/partial items, 3 incorrect implementations (worst: 跨演练 HMAC 令牌复用完全未校验，`LlmProxyController` 与 `proxy_bridge.go` 未绑定核对来源容器 `exerciseId`).

**已建修复票**：`17-fix-llm-proxy-cross-exercise-binding-and-limits.md`、`18-fix-llm-proxy-streaming-and-go-bridge.md`。
