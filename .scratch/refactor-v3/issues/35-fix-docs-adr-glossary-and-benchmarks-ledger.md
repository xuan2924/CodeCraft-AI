# 35: 同步 v3 全仓文档/ADR/术语/协作规范、沉淀演进复盘并补全真实基准台账

**What to fix:** 处理票 01–11 汇总的全部文档冲突，使规范、术语、设计文档、ADR、README 与 `.env.example` 与 v3 架构保持一致；将阶段结论沉淀到 `docs/evolution/`；在相关修复票（尤其票 22 L2 runner 构建）落地后，补全 v3 真实基准台账（区分实测与未测）。

**Blocked by:** 12–34（全数落地后）

**Status:** done

**Source:** Standards & Spec review of tickets 01–11 (doc conflicts aggregation)

## Acceptance Criteria
- [x] 复核 docs 权威层分支已完成的 `AGENTS.md`、`README.md`、`GLOSSARY.md`、`docs/README.md`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`docs/agents/*` 与 ADR 状态；不重复重写，只做与最终代码一致的增量校验
- [x] 7 篇 `docs/design/*.md` 从 STALE 翻为 CURRENT：去掉硬编码 LOC/体积/默认值/迁移号/精确类清单/bug 修复流水账；每条 CURRENT 声明可在 v3 代码或测试中找到依据
- [x] 复核 `docs/adr/0001`（accepted + v3: amended）、`0002~0008`（superseded）与 `docs/adr/0009`（JdbcClient + 物理外键边界），确保与最终代码一致
- [x] 新增 `docs/evolution/08-v3-refactor.md`，沉淀架构瘦身、红队审查结论与踩坑；只写叙事与取舍，不写当前契约
- [x] 新建 CURRENT `docs/verification-evidence-ledger.md`（v3 验收矩阵）与 `docs/evolution/08-v3-refactor.md`（HISTORICAL）：v2 台账/实验证据/演进复盘已清退，tag `archive/interview-materials-v2` 可恢复；不在新文件中保留 v2 附录；记录可复现命令、报告路径与基线 commit，禁止 `14,324 LOC`/`135.9 KB` 硬编码
- [x] `node scripts/verify.mjs --docs` 通过，输出附在 `## Comments`

**Docs impact:** CURRENT update: `docs/design/*`、`docs/adr/0009`、`GLOSSARY.md`、`docs/evolution/08-*`、`docs/verification-evidence-ledger.md`

## References
- `AGENTS.md`、`backend/AGENTS.md`、`frontend/AGENTS.md`、`GLOSSARY.md`、`README.md`、`.env.example`
- `docs/agents/risk-first-delivery.md`、`docs/README.md`、`docs/design/*.md`、`docs/adr/0001~0008`、`docs/evolution/`、`docs/verification-evidence-ledger.md`
- `.scratch/refactor-v3/issues/01..11-*.md`（各票 `## Comments` 文档冲突汇总）

## Comments

### 实现摘要（2026-12-02）

- **权威层增量校验**：
  - `AGENTS.md`：CURRENT 列表加入 `docs/design/*` 与 `docs/verification-evidence-ledger.md`；移除“docs/design 全部 STALE”表述；导航补充设计文档、证据台账与 `docs/evolution/08`；开发原则改指 CURRENT 设计/ADR 与台账。
  - `README.md`、`docs/README.md`：状态说明与索引改为 CURRENT 设计文档 + CURRENT 台账 + SUPERSEDED ADR 0002~0008 + HISTORICAL 演进复盘；README 的验证入口改指台账。
  - `GLOSSARY.md`：`fenceEpoch` 明确为控制代次投影；审批模式不再声称影响“配额边界”；“用量未知”改为“未返回 usage 按 0 记账并保留真实状态”。
  - `frontend/AGENTS.md`：修正 `src/lib` 文件清单；明确 Pinia `workspace` 持有演练快照/控制令牌/流式状态；删除不存在的“原键恢复”幂等协议，改为版本冲突/控制权过期/未知结果不自动重放。
  - `docs/agents/domain.md`：明确 CURRENT 文档不加状态 marker，`docs/design/*` 与台账为 CURRENT、`docs/evolution/*` 必须 HISTORICAL；`risk-first-delivery.md` 的 Go 所有权改为“工作区 revision/Git + 容器生命周期”。
  - `backend/AGENTS.md`：逐条对照后无需改动（JdbcClient、单基线+追加迁移、物理外键/CASCADE 边界、虚拟线程、验证命令均与最终代码一致）。
  - `.env.example`：补充可选沙箱、代理与演练准入变量说明，不含任何真实密钥。
- **设计文档**：7 篇 `docs/design/*.md` 全量重写为 CURRENT，无状态 marker；按最终代码描述所有权/提交点、状态机与枚举、协议/错误码、幂等与恢复不变量、安全语义与稳定入口；未写入 LOC/体积/P50-P95/迁移号/精确类清单/修复流水账。
- **ADR**：`0001` 保持 `accepted` + `v3: amended`，设计文档链接由 STALE 改为 CURRENT；`0002~0008` 复核为 `superseded` + `superseded-by` + 正文说明齐全；`0009` 保持 `accepted` + `v3: current`，将过时的“8 个 JdbcClient/4 处 JOIN”改为“JdbcClient 直写 SQL、当前无 SQL JOIN”，物理外键 20 处（16 CASCADE、4 SET NULL）与 `V1__init.sql` 一致。
- **新文档**：`docs/evolution/08-v3-refactor.md`（HISTORICAL，基线 `e24fb07`，只写瘦身叙事、红队结论与取舍）；`docs/verification-evidence-ledger.md`（CURRENT，记录基线、命令、报告路径、实测/历史实测/未测；未硬编码 `14,324 LOC`/`135.9 KB`，不保留 v2 附录）。
- **`scripts/verify.mjs`**：将 7 篇设计文档与台账加入 `currentDocs`/`currentAllowed`；从 `retiredPaths` 移除台账；状态 marker 检查只覆盖 `docs/evolution/*` 与 `docs/experiments/*`，并新增“`docs/design` 必须列入 CURRENT 清单”检查；其他检查保持不变。

### 验证（基线 `e24fb07`，2026-12-02）

- `cd backend/server && ./mvnw test`：**PASS**，140 tests / 0 failures / 0 errors / 0 skipped，BUILD SUCCESS；`SchemaCascadeIntegrationTest` 9 项连接真实 PostgreSQL 17.12 Testcontainers。报告：`backend/server/target/surefire-reports/`。
- `cd backend/sandbox && go test -count=1 ./...`：**PASS**（`cmd/sandbox`、`internal/runner`、`internal/server`、`internal/workspace`）；`go vet ./...` exit 0。
- `CODECRAFT_REAL_DOCKER_TEST=1 go test -count=1 -run TestRealDockerDevContainerGitIsolationAndInternalNetwork -v ./internal/runner`：**PASS**（2.17s），`/workspace/.git` 不存在，PG/Redis/Java/公网探测全部 `BLOCKED`。
- `node scripts/build-runner.mjs`：**PASS**（exit 0，Docker 29.4.0，命中本机构建缓存）。
- `cd frontend && npm run typecheck && npm run lint && npm run test:unit`：**PASS**，16 个测试文件 / 72 个用例。
- `node scripts/verify.mjs --docs`：**exit 0**，输出：
  ```text
  [check-docs] 0 error(s), 28 docs scanned
  ```

### 未测（如实记录）

- 浏览器静置 60s 空闲请求数：**未测**（无浏览器自动化/抓包脚本）。
- 端到端单文件保存延迟：**未测**（无前端→Java→Go 计时基准脚本）。
- 三题 Base+Challenge 全量回归：**未测**（票 22 的真实 Docker L2 证据只覆盖 `cart-total`）。
- Go `-race`：**未测**（本机 Windows/MinGW 运行时冲突，退出 `0xc0000139`）。
- GitHub Actions 与完整 `node scripts/dev.mjs` 全栈：**未测**（本次仅模块级验证，未触发远端 workflow，也未在宿主机启动长驻全栈）。
