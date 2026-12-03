# 本地任务管理约定

仅在需要多步拆分与跨轮次追踪时使用 `.scratch/<feature>/`：

- `.scratch/<feature>/spec.md`：只写阶段目标、核心边界与验收标准。
- `issues/<NN>-<slug>.md`：按可独立交付的功能切片建票，**禁止按 Controller/Service/UI 机械拆层**；`Status:` 使用 [分诊标签](triage-labels.md)，`Blocked by:` 标明前置依赖。
- 每张票必须有 `**Docs impact:**`，取值：`none` / `CURRENT update: <files>` / `STALE cleanup: <files>` / `new ADR`。
- 关键决策与最终验证结论简要记在对应票的 `## Comments`，不记每轮重跑的流水账；票收口时记录 `node scripts/verify.mjs --docs` 的退出码与摘要。
- 阶段收口后把长期价值沉淀到 `docs/evolution/` 与 CURRENT `docs/design/`；收口票必须在依赖的修复票全数落地后执行。
