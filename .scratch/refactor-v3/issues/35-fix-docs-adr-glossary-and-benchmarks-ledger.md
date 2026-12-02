# 35: 同步 v3 全仓文档/ADR/术语/协作规范、沉淀演进复盘并补全真实基准台账

**What to fix:** 处理票 01–11 汇总的全部文档冲突，使规范、术语、设计文档、ADR、README 与 `.env.example` 与 v3 架构保持一致；将阶段结论沉淀到 `docs/evolution/`；在相关修复票（尤其票 22 L2 runner 构建）落地后，补全 v3 真实基准台账（区分实测与未测）。

**Blocked by:** 11, 22

**Status:** ready-for-agent

**Source:** Standards & Spec review of tickets 01–11 (doc conflicts aggregation)

## Acceptance Criteria
- [ ] 更新 `AGENTS.md`（移除已删 `test-execution.mjs`/`test-tracer.mjs`，改为现有 4 脚本）、`backend/AGENTS.md`（对齐扁平包、`JdbcClient`、`V1__init.sql` 物理外键与虚拟线程并发边界）、`frontend/AGENTS.md`（对齐 `src/router.ts`/`src/lib/*`/Tailwind v4/Pinia 边界）与 `docs/agents/risk-first-delivery.md`（移除 `gateEpoch`/`hostEpoch`/`DISPATCHED` 预留结算）
- [ ] 更新 `GLOSSARY.md`（修正 `PAUSING/PAUSED`、IndexedDB 草稿、`X-Operation-Credential`、`gateEpoch`/`meterEpoch` 等过时术语，统一为 3 态与 `X-Control-Token`/`fenceEpoch`）
- [ ] 复核 `docs/adr/0001~0008`：将已被 v3 推翻的 ADR（`0002`、`0003`、`0004`、`0005`、`0006`、`0007`、`0008` 及 `0001` 变更点）标记 `Superseded` 或补充 v3 修订说明
- [ ] 精简同步 `docs/README.md`、7 篇 `docs/design/*.md`、`README.md` 与 `.env.example`，清除对已删模块、脚本、RabbitMQ、PDFBox、512 MiB 配额与旧文件名的引用
- [ ] 在 `docs/evolution/` 新增 v3 重构阶段总结文档，沉淀架构瘦身、踩坑与红队审查结论
- [ ] 更新 `docs/verification-evidence-ledger.md` 记录 v3 完整验收矩阵：手写生产 LOC（当前实测 14,324）、首屏 `index.js`（当前实测 135.9 KB）、8 条不变量失败测试证据、隐藏单测 P50/P95（目标 ≤ 250ms）、单文件保存耗时（目标 ≤ 5ms）、前端静置 60s 空闲请求数（目标 = 0）与 3 题 Base+Challenge 回归（未测项明标“未测”）

## References
- `AGENTS.md`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`GLOSSARY.md`、`README.md`、`.env.example`
- `docs/agents/risk-first-delivery.md`、`docs/README.md`、`docs/design/*.md`、`docs/adr/0001~0008`、`docs/evolution/`、`docs/verification-evidence-ledger.md`
- `.scratch/refactor-v3/issues/01..11-*.md`（各票 `## Comments` 文档冲突汇总）

## Comments
