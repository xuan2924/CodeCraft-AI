# 15: 修复 SSRF 默认放行倒置、IPv6/DNS 绕过与主密钥静默回退

**What to fix:** 将 `allow-local-model-urls` 默认值修正为 `false`，且开启本地开关时仅放行显式回环/Ollama 目标而不放行云元数据（`169.254.169.254`/`fd00:ec2::254`）；补齐 IPv6 ULA `fc00::/7` 拦截与 DNS Rebinding 防护；非开发环境下 `APP_ENCRYPTION_KEY` 为空必须 fail-closed；补齐可控 DNS 替身单测。

**Blocked by:** 03

**Status:** done

**Source:** Spec & Standards review of ticket 03

## Acceptance Criteria
- [x] `application.yml` 中 `app.security.allow-local-model-urls` 默认为 `false`（`${ALLOW_LOCAL_MODEL_URLS:false}`）
- [x] `SsrfGuard` 拦截私网、回环、链路本地、云元数据（含 `169.254.169.254`、`0.0.0.0`、`::1`、IPv6 ULA `fc00::/7` / `fd00:ec2::254`、IPv4-mapped IPv6）；即使 `allowLocal=true` 也始终拦截云元数据与链路本地地址
- [x] 校验解析出的 IP 后绑定/固定解析结果（或在连接层校验）以防止 DNS Rebinding TOCTOU
- [x] `SecretCipher` 在非本地开发 profile 下若 `APP_ENCRYPTION_KEY` 为空或弱密钥则启动失败（fail-closed）
- [x] 补齐确定性测试：可控 DNS 替身将公网域名解析到私网 IP 被拒、IPv6 ULA/元数据/`0.0.0.0`/`::1` 被拒、`allowLocal=true` 放行 `localhost` 但仍拒 `169.254.169.254`
- [x] `mvn test` 通过

## References
- `backend/server/src/main/resources/application.yml:42-43`
- `backend/server/src/main/java/ai/codecraft/model/{SsrfGuard,SecretCipher}.java`
- `backend/server/src/test/java/ai/codecraft/SecurityInvariantsTest.java:61-81`
- 不变量 #4（`.scratch/refactor-v3/spec.md`）

## Comments
- 实现要点：
  - `application.yml` 将 `codecraft.allow-local-model-urls` 默认修正为 `${ALLOW_LOCAL_MODEL_URLS:false}`。
  - `SsrfGuard` 补齐 `0.0.0.0/8`、`169.254.0.0/16`、`100.64.0.0/10`、`::`、`fc00::/7`（含 `fd00:ec2::254`）、`fe80::/10`、IPv4-mapped IPv6（`::ffff:0:0/96`）、NAT64/6to4 等全量拦截；`allowLocal=true` 仅放行显式回环与 `ollama`/`host.docker.internal`，仍始终拦截元数据/链路本地/ULA；新增 `ValidatedEndpoint`、`openPinnedConnection` 与 `PinnedSslSocketFactory` 固定解析后 IP 并保留 HTTPS SNI 与证书主机名校验。
  - 将 `SsrfGuard.validateAndResolve` + `openPinnedConnection` 接入真实模型请求调用方 `LlmProxyController` 与 `ModelGateway`（自定义 `PinnedHttpClientBuilder` / `PinnedLangChainHttpClient`），彻底消除二次 DNS 解析导致的 DNS Rebinding TOCTOU。
  - `SecretCipher` 在非 `dev`/`local`/`test` profile 下对空密钥及弱密钥 fail-closed 抛出 `IllegalStateException`。
- 验证结果（纯单测/替身测试，非真实 Docker 环境）：
  - `Push-Location backend\server; mvn test; Pop-Location`：Checkstyle 0 违规；`CopilotAndExerciseInvariantsTest`（4/4）、`SecurityInvariantsTest`（5/5）、`SsrfAndCipherTest`（10/10，含可控 DNS 替身、本地 `HttpServer`/`ServerSocket` 验证 `openPinnedConnection`、`LlmProxyController` 与 `ModelGateway` 抗 DNS Rebinding）共 19/19 全部通过。
