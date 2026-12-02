# 领域文档约定

## 文档状态

- **CURRENT**：已按当前实现核对，可作为实现依据；只写边界、契约、不变量与稳定入口。
- **STALE**：已知过时，禁止作为实现依据；只允许改状态与指向重写票，不得追加新事实。
- **SUPERSEDED**：ADR 决策历史；保留原文与推翻原因，不删除。
- **HISTORICAL**：阶段复盘与实验证据；不参与导航，不描述现行实现。

CURRENT 文档不加状态 marker。非 CURRENT 文档的 marker 放在 H1 之后、前 20 行内：

- STALE：`> 文档状态：STALE（已过时，禁止作为实现依据）｜ 重写跟踪：<新票> ｜ 最后适用基线：<commit>`
- HISTORICAL：`> 文档状态：HISTORICAL（历史记录，不描述现行实现）｜ 基线：<commit>`
- ADR：frontmatter `status: accepted|superseded`；`superseded` 需 `superseded-by`，`accepted` 可用 `v3: amended|current`。

`docs/design/*` 与 `docs/verification-evidence-ledger.md` 为 CURRENT，`docs/evolution/*` 必须标 HISTORICAL。`docs/verification-evidence-ledger.md` 是带日期的证据快照，允许保留当次实测数字。

## 写什么 / 不写什么

CURRENT 应写：

- 事实所有权与提交点（PostgreSQL / Go / 前端）
- 状态机与枚举（`READY` / `ACTIVE` / `ENDED`、`BASE` / `CHALLENGE`）
- 协议字段、错误码、幂等与恢复不变量
- 安全语义（AES-GCM + AAD、SSRF 边界、代理令牌绑定）
- 稳定目录与入口（不列精确类清单）

CURRENT 不应写：

- 可调默认值（超时、并发、队列、缓存、字节上限、探测间隔）；指向 `application.yml`、`AppProperties`、常量或测试
- LOC、文件数、首屏体积、P50/P95、基准快照；只放在生成报告、证据台账或 git 历史/tag，不写进其他 CURRENT 文档
- 迁移编号、精确类清单/行号
- bug 修复流水账、事故复盘；移到 ADR 或 `docs/evolution/` 复盘
- 未实现的“以后可能/计划中”

## 文档检查

`node scripts/verify.mjs --docs` 检查状态 marker、本地链接、反引号路径、CURRENT 禁用词、退役文件、后端依赖边界与前端网络白名单。
