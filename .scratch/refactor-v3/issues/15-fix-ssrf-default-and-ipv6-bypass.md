# 15: 修复 SSRF 默认放行倒置、IPv6/DNS 绕过与主密钥静默回退

**What to fix:** 将 `allow-local-model-urls` 默认值修正为 `false`，且开启本地开关时仅放行显式回环/Ollama 目标而不放行云元数据（`169.254.169.254`/`fd00:ec2::254`）；补齐 IPv6 ULA `fc00::/7` 拦截与 DNS Rebinding 防护；非开发环境下 `APP_ENCRYPTION_KEY` 为空必须 fail-closed；补齐可控 DNS 替身单测。

**Blocked by:** 03

**Status:** ready-for-agent

**Source:** Spec & Standards review of ticket 03

## Acceptance Criteria
- [ ] `application.yml` 中 `app.security.allow-local-model-urls` 默认为 `false`（`${ALLOW_LOCAL_MODEL_URLS:false}`）
- [ ] `SsrfGuard` 拦截私网、回环、链路本地、云元数据（含 `169.254.169.254`、`0.0.0.0`、`::1`、IPv6 ULA `fc00::/7` / `fd00:ec2::254`、IPv4-mapped IPv6）；即使 `allowLocal=true` 也始终拦截云元数据与链路本地地址
- [ ] 校验解析出的 IP 后绑定/固定解析结果（或在连接层校验）以防止 DNS Rebinding TOCTOU
- [ ] `SecretCipher` 在非本地开发 profile 下若 `APP_ENCRYPTION_KEY` 为空或弱密钥则启动失败（fail-closed）
- [ ] 补齐确定性测试：可控 DNS 替身将公网域名解析到私网 IP 被拒、IPv6 ULA/元数据/`0.0.0.0`/`::1` 被拒、`allowLocal=true` 放行 `localhost` 但仍拒 `169.254.169.254`
- [ ] `mvn test` 通过

## References
- `backend/server/src/main/resources/application.yml:42-43`
- `backend/server/src/main/java/ai/codecraft/model/{SsrfGuard,SecretCipher}.java`
- `backend/server/src/test/java/ai/codecraft/SecurityInvariantsTest.java:61-81`
- 不变量 #4（`.scratch/refactor-v3/spec.md`）

## Comments
