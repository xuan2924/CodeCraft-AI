# 35: 同步 v3 全仓文档/ADR/术语/协作规范、沉淀演进复盘并补全真实基准台账

**What to fix:** 处理票 01–11 汇总的全部文档冲突，使规范、术语、设计文档、ADR、README 与 `.env.example` 与 v3 架构保持一致；将阶段结论沉淀到 `docs/evolution/`；在相关修复票（尤其票 22 L2 runner 构建）落地后，补全 v3 真实基准台账（区分实测与未测）。

**Blocked by:** 12–34（全数落地后）

**Status:** ready-for-agent

**Source:** Standards & Spec review of tickets 01–11 (doc conflicts aggregation)

## Acceptance Criteria
- [ ] 复核 docs 权威层分支已完成的 `AGENTS.md`、`README.md`、`GLOSSARY.md`、`docs/README.md`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`docs/agents/*` 与 ADR 状态；不重复重写，只做与最终代码一致的增量校验
- [ ] 7 篇 `docs/design/*.md` 从 STALE 翻为 CURRENT：去掉硬编码 LOC/体积/默认值/迁移号/精确类清单/bug 修复流水账；每条 CURRENT 声明可在 v3 代码或测试中找到依据
- [ ] 复核 `docs/adr/0001`（accepted + v3: amended）、`0002~0008`（superseded）与 `docs/adr/0009`（JdbcClient + 物理外键边界），确保与最终代码一致
- [ ] 新增 `docs/evolution/08-v3-refactor.md`，沉淀架构瘦身、红队审查结论与踩坑；只写叙事与取舍，不写当前契约
- [ ] 新建 CURRENT `docs/verification-evidence-ledger.md`（v3 验收矩阵）与 `docs/evolution/08-v3-refactor.md`（HISTORICAL）：v2 台账/实验证据/演进复盘已清退，tag `archive/interview-materials-v2` 可恢复；不在新文件中保留 v2 附录；记录可复现命令、报告路径与基线 commit，禁止 `14,324 LOC`/`135.9 KB` 硬编码
- [ ] `node scripts/verify.mjs --docs` 通过，输出附在 `## Comments`

**Docs impact:** CURRENT update: `docs/design/*`、`docs/adr/0009`、`GLOSSARY.md`、`docs/evolution/08-*`、`docs/verification-evidence-ledger.md`

## References
- `AGENTS.md`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`GLOSSARY.md`、`README.md`、`.env.example`
- `docs/agents/risk-first-delivery.md`、`docs/README.md`、`docs/design/*.md`、`docs/adr/0001~0008`、`docs/evolution/`、`docs/verification-evidence-ledger.md`
- `.scratch/refactor-v3/issues/01..11-*.md`（各票 `## Comments` 文档冲突汇总）

## Comments
