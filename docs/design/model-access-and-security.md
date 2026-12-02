# 多协议模型接入、凭证加密与用量边界

## 配置所有权

模型配置分为两类，由数据库 CHECK 约束强制：

- **`PERSONAL`**：必须属于某个用户，无平台角色绑定；同用户下名称大小写不敏感唯一。
- **`PLATFORM`**：无所有者，`role_binding` 只能是 `INTERVIEWER` 或 `EVALUATOR`；每个平台角色最多一条配置。

支持的协议：`OPENAI_CHAT`、`OPENAI_RESPONSES`、`ANTHROPIC`。协议由用户显式选择，不从 URL 或模型名猜测。`preset` 仅作为供应商提示（如 DeepSeek/自定义），不改变协议语义。

演练通过 `selected_model_id` 引用个人配置；配置被删除时外键置空，下一次请求回退到该用户最早创建的个人配置，仍不存在则返回 `MODEL_UNAVAILABLE`。平台角色解析严格限定 `PLATFORM` 范围，绝不回退到个人 Key。

## 凭证加密与展示

- API Key 使用 AES-256-GCM 加密后存为密文与 IV；AAD 绑定“所有者（平台为固定标识）+ 配置 ID”，防止密文跨记录或跨用户替换。
- 密钥材料来自部署配置；非本地开发 profile 下缺失或明显弱密钥会拒绝启动。本地开发 profile 允许确定性开发密钥，仅用于本机。
- 解密只发生在 Java 发起模型调用或保存探测时。列表接口只返回掩码；携带密钥的请求 DTO 与登录结果 `toString()` 均脱敏；上游错误消息在返回客户端前替换真实 Key。
- 前端、日志、Go 沙箱、Skill 快照与容器环境都不持有真实 Key。

## Base URL 与 SSRF 边界

- 默认只允许 `https://`；拒绝 userinfo、fragment、无 scheme/host 与 IPv6 zone 标识。
- `allowLocalModelUrls` 仅对显式回环地址（`localhost`、`127.0.0.0/8`、`::1`）与显式 Ollama/Docker 主机名放宽 HTTP/私网限制；云元数据主机、链路本地、未指定、保留、多播、IPv6 ULA 等地址始终拒绝。
- 校验时解析全部 DNS 答案并逐项检查；每次连接都复用已验证的 IP（HTTPS 通过固定 IP 的 Socket 工厂，HTTP 通过 IP 直连），不二次解析，防止 DNS rebinding TOCTOU。
- Java 发起的模型连接禁用重定向与代理继承；探测与流式调用共用同一套边界。

## 保存探测与调用

- 创建/更新个人或平台配置后同步执行一次短连接探测，返回 `ok`、耗时、模型名、预览与脱敏错误；探测失败不回滚已保存配置，但会明确展示失败原因。
- 流式调用通过统一网关：按目标模型构建对应协议客户端，限制最大输出，统一连接/读取超时与并发许可；超时或上游错误不自动重试，返回 `MODEL_UNAVAILABLE`。
- 输出达到长度上限返回 `MODEL_OUTPUT_LIMIT`，不把截断响应当成功。
- Anthropic 开启思考时校验思考预算与最大输出关系；DeepSeek 在 `OPENAI_RESPONSES` 下开启思考会显式拒绝。跨协议历史不伪造思考签名，只有同协议且带签名的思考块才会回放。

## 用量账本

- 每次调用尝试写 `llm_usage_logs`：用户、演练、模型配置引用、`scope`（`PERSONAL`/`PLATFORM`）、来源（Copilot、子代理、BTW、压缩、面试官、评测官、代理、连接测试）、模型、协议、输入/缓存/输出 token、耗时与状态。
- 供应商未返回 usage 时按 0 记录，不估算、不虚构费用；状态字段保留 `OK`、`ERROR`、`CANCELLED`、`LENGTH_LIMIT` 等真实结果。
- 个人用量按用户与可选演练汇总；平台用量仅管理员可查，并按平台配置聚合。
- 账本引用用户、演练与模型配置；用户删除时随用户删除（隐私优先），演练/配置删除时引用置空，保留历史统计。

## 容器内 Host LLM Proxy

开发容器不持有真实模型 Key，只拿到短期 HMAC 代理令牌：

1. Java 为终端/命令签发令牌，载荷绑定 `userId`、`exerciseId`、`modelConfigId` 与过期时间，使用进程内密钥签名；重启后旧令牌失效。
2. Go 在创建开发容器时启动 Unix Socket 代理桥，把容器内请求转发到 Java 的 `/internal/llm-proxy/**`；桥接器总是覆盖 `X-Proxy-Exercise-Id`，并用内部 RPC Key 计算 `X-Proxy-Bridge-Sig`，容器无法伪造其他演练绑定。
3. Java 校验令牌签名与过期时间、令牌演练与桥接头一致，并确认演练仍为 `ACTIVE`；配置了 RPC Key 时还校验桥接签名（空 Key 的本地开发不提供这层演练绑定），任何一项失败返回 `FORBIDDEN`/`UNAUTHORIZED`。
4. 上游地址重新经过 SSRF 固定 IP 校验；请求体有界；只透传必要的请求头；真实 Key 由 Java 注入。客户端断开时取消上游连接，已提交的流式响应不回退为新的 HTTP 错误。
5. 只向容器暴露代理地址、Unix Socket 与令牌；真实 Key 不进入容器环境、命令行、日志或 Input。

代理调用同样受限流约束，并按 `PROXY` 来源记入个人用量；响应尾部只做有界 usage 嗅探，不保存完整提示或响应正文。

## 安全边界总结

- 平台角色与个人配置在配置表、解析逻辑与计费 scope 三处隔离。
- 模型地址默认 HTTPS、DNS 固定、禁重定向；本地放宽仅限显式回环/Ollama 主机。
- 凭证 AES-GCM + AAD 加密，展示与日志脱敏，容器只持短期代理令牌。
- 未知用量按 0 记账并保留状态，不自动重试；审批模式与容器隔离不因模型配置变化而放宽。

## 关键源码入口

- 配置与解析：`backend/server/src/main/java/ai/codecraft/model/ModelConfigService.java`
- 加密：`backend/server/src/main/java/ai/codecraft/model/SecretCipher.java`
- SSRF 与固定连接：`backend/server/src/main/java/ai/codecraft/model/SsrfGuard.java`
- 网关：`backend/server/src/main/java/ai/codecraft/model/ModelGateway.java`
- 代理令牌与转发：`backend/server/src/main/java/ai/codecraft/model/ProxyTokenService.java`、`LlmProxyService.java`
- Go 代理桥：`backend/sandbox/internal/runner/proxy_bridge.go`
