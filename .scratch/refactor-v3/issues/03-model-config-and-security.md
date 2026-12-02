# 03: 模型配置与安全

**What to build:** 用户在设置页保存模型配置与 API Key，Key 以 AES-256-GCM 加密、用户身份作 AAD；把别人的密文换过来解密失败；私网 / 回环 / 元数据 `base_url` 默认被拦，本地通过显式环境变量放行 Ollama；保存时同步测连通并返回明确结果。

**Blocked by:** 01, 02

**Status:** ready-for-agent

- [ ] 数据库与日志中不出现明文 Key；前端只回显掩码
- [ ] 跨用户替换密文解密被拒，有测试
- [ ] SSRF：私网、回环、链路本地、元数据地址及 DNS 解析到私网的域名被拒；开关打开后本地地址放行
- [ ] 测连通超时不盲目重试；失败原因可读
- [ ] 共享 HTTP/2 连接池，请求体上限 32MB（不再有 16KB `boundedJson` 截断）

## Review scope

- Commits：`1d161cb`（model 部分）、`7722c9e`（SettingsView）
- 删除核对：`a63e141` 中 modelaccess 模块、`54292a5` 中 model-check prompts 与费率表
- 路径：`backend/server/src/main/java/ai/codecraft/model/`、`frontend/src/views/SettingsView.vue`
- 相关文档：`docs/design/model-access-and-security.md`、ADR-0004、0005、0008

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java：`mvn test` 通过（`SecurityInvariantsTest` 5 项含 AES-GCM 跨用户解密拒绝与基础字面量 SSRF 断言，但无 DNS 替身测试与 `ModelGateway` 测试）。
  - Frontend：`npm run typecheck` / `lint` / `test:unit` 通过（无 `SettingsView.vue` 单测）。
- **真实 Docker 实跑**：不适用（本票主要依赖本机单测与可控 HTTP/DNS 替身）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`ModelController.java:87-92`（缺少管理员授权）**（`AGENTS.md` §2、`backend/AGENTS.md`）：`POST /api/admin/models/{roleBinding}/test` 未调 `AuthService.requireAdmin(admin)`，且 `resolvePlatformRole` 不查角色，普通用户可越权触发平台模型调用。
2. **`ModelDtos.java:36-50`（密钥载体未脱敏）**（`backend/AGENTS.md:13`）：`record ModelConfigRequest` 含明文 `apiKey` 未重写 `toString()`。
3. **`SecretCipher.java:62-67` & `ModelGateway.java:154-156`（凭证泄露风险）**（`backend/AGENTS.md:15`）：`SecretCipher.mask` 对 7 位密钥输出 `0..3 + **** + 3..7`（泄露全部字符）；`ModelGateway` 将上游异常原文未经 Key 脱敏写入 `LOG.warn` 并返回客户端。
4. **`ModelGateway.java:130-159`（外部调用未透传取消）**（`backend/AGENTS.md:8`）：`done.get` 超时或线程中断后未取消底层流式 HTTP 请求，后台回调继续运行并脱离 `concurrencyGate` 管控。
5. **`SettingsView.vue:199-237,274-279,336-341`（表单可访问性与异常处理）**（`frontend/AGENTS.md:14`）：输入/下拉框缺 `<label>`/`aria-label`，删除图标按钮缺 `aria-label` 与 `type="button"`，缺空态；`deleteModel`/`testModel`/`deleteSkill`（`59-66,93-96`）无异常捕获。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Duplicated Code*：`ModelConfigService.java:33-54,91-120,179-210` 17 列 `SELECT` 重复 6 处，`updateRow` 两分支重复绑定 14 参数。
- *Refused Bequest*：`ModelGateway.java:361-379` `PrebuiltHttpClientBuilder` 静默忽略 10 个 `HttpClient.Builder` setter。
- *Divergent Change*：`SettingsView.vue:1-441` 耦合 5 页签，`platform` 页签复用已隐藏的 `modelForm` 且保存后未清 `apiKey`。
- *Primitive Obsession*：`ModelConfigService.java:60-74` `scope`/`roleBinding` 用裸字符串且 `upsertPlatform` 先查后写无并发冲突处理；`SsrfGuard.java:50-72` 未拦 IPv6 ULA `fc00::/7` 与 URI fragment。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `ADR-0004` & `model-access-and-security.md` §3（仅 HTTPS、不拦内网）与 v3 `SsrfGuard` + `allowLocalModelUrls` 冲突。
- `ADR-0005`/`0008` & `model-access-and-security.md` §2-4（多连接下挂多模型、密钥环轮换、显式修订、缺失 usage 不标零）与 v3 单表 `model_configs` + 单主密钥 + 缺失记 `0` 冲突。
- `backend/AGENTS.md` & `frontend/AGENTS.md` 旧包结构/MyBatis/前端旧目录引用过时。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **保存未同步测连通**（Ticket 03）：`ModelController.java:38-50,78-85` 与 `SettingsView.vue:46-57,68-77` 保存个人/平台模型仅落库不测连通；平台模型页无测试按钮且表单绑定指向隐藏 Tab。
2. **关键失败分支单测缺失**：`SecurityInvariantsTest.java:61-81` 缺“域名解析到私网 IP”的可控 DNS 替身测试及 `0.0.0.0`/`::1`/IPv6 ULA 用例；`ModelGateway` 零测试（未验证超时不盲目重试与失败可读性）。
3. **主密钥无 fail-closed**：`SecretCipher.java:81-83` 在 `APP_ENCRYPTION_KEY` 默认为空（`application.yml:42`）时静默回退硬编码开发密钥 `codecraft-local-dev-key`。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- 删除核对通过：`a63e141` 已移除旧 `modules/modelaccess/`、`boundedJson`、`RequestBodyAdmission`；`54292a5` 已删 `deepseek-2026-11-15.json` 与 `model-check/*.txt`；`AppConfig.java:20,30-34,46-54` 已落地 32MB Jackson 限额、共享 HTTP/2 池与 `Redirect.NEVER`。
- 遗留清理：`backend/server/src/main/resources/prompts/platform/check.txt` 无引用残留。

**(c) 实现有误 (Incorrect Implementation)**
1. **SSRF 默认开关倒置**（Ticket 03 / 不变量 #4）：`application.yml:43` 将 `allow-local-model-urls` 默认设为 `true`，且 `SsrfGuard.java:44-46` 在 `allowLocal=true` 时跳过全部私网检查（连 `169.254.169.254` 元数据一并放行）。
2. **SSRF IPv6 与 DNS Rebinding 缺口**：`SsrfGuard.java:57-65` 漏拦 IPv6 ULA `fc00::/7`（含 `fd00:ec2::254`），且校验后丢弃解析 IP 存在 DNS Rebinding TOCTOU。
3. **Anthropic 思考模式测连通必败**：`ModelGateway.java:168` 传 `maxOutputOverride=Math.min(64, maxOut)`，触发 `buildAnthropic`（`:205-208`）校验 `budget(>=1024) >= maxOut` 必抛异常。
4. **探测超时与脱敏**：`ModelGateway.java:130,154-156` 测连通沿用 `120s` 读超时且超时不取消在途请求，错误消息未脱敏 `apiKey`。

**Summary:** Standards: 5 hard violations, 4 smell groups (worst: `ModelController.java:87-92` `testPlatform` 缺少 ADMIN 鉴权校验); Spec: 3 missing/partial items, 4 incorrect implementations (worst: `application.yml:43` 将 `allow-local-model-urls` 默认设为 `true` 导致 SSRF 防护默认失效).

**已建修复票**：`12-fix-admin-authz-and-origin-boundary.md`（共享越权修复）、`15-fix-ssrf-default-and-ipv6-bypass.md`、`16-fix-model-save-probe-and-gateway-safety.md`。
