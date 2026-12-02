# 04: 开始演练与编辑保存

**What to build:** 用户从扁平题库选题开始演练，状态走 READY → ACTIVE → ENDED，演练绑定 `sandbox_node_id` 并按亲和路由到 Go 节点；在 Web IDE 中编辑保存，Go 工作区拦截 `../`、符号链接与 `.git/`；并发保存靠 `revision` CAS 互斥，前端在途输入不被服务端响应覆盖。

**Blocked by:** 01, 02

**Status:** ready-for-agent

- [ ] `problem.json` 动态声明 `editableRoots` / `runtime`，工作区只含 starter，隐藏测试与 reference 不可见
- [ ] 非法状态迁移被拒；ENDED 后写请求被拒
- [ ] 路径逃逸（`../`、符号链接、`.git/`、构建文件）均有失败测试
- [ ] 两个写者用同一 `expected_revision` 并发保存，只有一方成功，另一方得到冲突
- [ ] O(1) 文件 / 目录数量上限生效
- [ ] 配置 1 个与 2 个 Go 节点时路由均正确；节点不可达时报错明确
- [ ] 前端 `baseContent = submitted`，在途输入保留

## Review scope

- Commits：`166335c`（题库部分）、`47e8c04`（workspace 部分）、`d37dde1`（exercise、sandbox 路由）、`7722c9e`（DashboardView、WorkspaceView、stores/workspace）
- 删除核对：`a63e141` 中 workspace 模块
- 路径：`problems/`、`backend/sandbox/internal/{workspace,security}/`、`backend/server/src/main/java/ai/codecraft/{exercise,sandbox}/`、`frontend/src/views/{DashboardView,WorkspaceView}.vue`、`frontend/src/stores/workspace.ts`
- 相关文档：`docs/design/workspace-and-sandbox.md`、ADR-0006、0007

## Comments

### 开审前验证（2026-12-02）
- **单测/编译（本机）**：
  - Java：`mvn test` 通过（`CopilotAndExerciseInvariantsTest` 仅含 2 节点 `pickNodeId()` 轮询，无状态机、ENDED 拒写、1 节点路由或节点不可达单测）。
  - Go：`go test -v ./...` & `go vet ./...` 通过（`internal/workspace`: `TestWorkspaceSecurityAndInvariants` 通过；`internal/server`: `TestGrpcServerLifecycleAndAuth` 通过；但缺符号链接、目录数上限与并发 CAS 测试）。
  - Frontend：`npm run typecheck` / `lint` / `test:unit` 通过（`workspace.test.ts` 3 用例验证 `baseContent = submitted` 在途输入保留）。
- **真实 Docker 实跑**：不适用（本票主要依赖本机 Java/Go/FE 单测）。

### Code Review（基准点 `c2c34d4`）

## Standards
**硬违规 (Hard Violations)**
1. **`ExerciseService.java:130-155`**（`backend/AGENTS.md` 事务边界红线）：`@Transactional` 内同步调用 gRPC `sandbox.createWorkspace`（15s 超时）且 DB 回滚时无远端清理；`start`/`advanceChallenge`/`end`（L157-194）亦在事务内调外部 Redis。
2. **`SandboxRouter.java:109-118,135`**（节点亲和；`backend/AGENTS.md` 密钥脱敏）：未知 `nodeId` 静默回退 `nodeIds.getFirst()` 破坏亲和且令 L114-116 变死代码；`record HeaderInterceptor(String rpcKey)` 自动 `toString()` 暴露密钥。
3. **`git_worker.go:56-99,126` & `grpc_server.go:388-436`**（`backend/AGENTS.md` Go 并发与 Context）：`EnqueueCommit`/`Flush` 放锁后写 `ch` 与 `Drop`/`Close` 竞态可致 send-on-closed-channel panic；`AttachTerminal` 异常返回未等 `<-readDone` 存在 `stream.Send` 竞态；`runGit` 与 `WaitExit` 硬编码 `context.Background()`，`grpc_server.go:82-208` 全链路丢弃 `ctx`。
4. **`manager.go:259,294,381,524,586,639,720-757` & `grpc_server.go:323,427,434`**（`backend/AGENTS.md` Go 错误处理）：吞掉 `root.Close()`、`git.Flush()`、`SyncExternalChanges` 错误；`ReadFile` 裸返 `ErrNotFound` 未 `%w` 包装；`scanWorkspaceLocked` 用 `WalkDir`+`os.ReadFile` 而非 `os.OpenRoot`。
5. **`workspace.ts:20-50,86,96,106,109-117,165-355`**（`frontend/AGENTS.md` 状态/凭证/类型边界）：Pinia 存服务端实体与 `controlToken` 并写入 `sessionStorage`；`openFile` 缺异步归属校验；`applySseEvent` 对未校验 SSE 载荷大量裸 `as` 断言。
6. **`MonacoEditor.vue:34-62,94-97` & `WorkspaceView.vue:104-143`**（`frontend/AGENTS.md` 生命周期清理）：异步 `onMounted` 无卸载守卫，早卸载泄露 Monaco 实例与 SSE `EventSource`；`loadAll` 未传 `signal`。
7. **`DashboardView.vue:27,180,185-190` & `WorkspaceView.vue:595-641,683-711`**（`frontend/AGENTS.md` 路由与 a11y）：硬编码 `/exercises/${id}` 未用命名路由；纯图标删除按钮及 5 个 `<select>` 缺 `aria-label`/`<label>`。

**判断建议 / 坏味道 (Judgement Calls / Smells)**
- *Divergent Change / God Class*：`ExerciseService.java`（739 行）、`manager.go`（932 行）、`WorkspaceView.vue`（726 行）、`workspace.ts:164-358`（195 行 switch）。
- *Duplicated Code*：`ExerciseService.java:96-128` 重复 3 次 15 列 SQL，`launchTest`/`launchCommand` 异步模板重复；`manager.go` 重复加锁样板。
- *Primitive Obsession*：裸字符串（`ACTIVE`/`CHALLENGE`/`DELETE`）代替枚举。
- *Concurrency / Silent Errors*：`ProblemCatalog.java:55,76,80` 读写 `LinkedHashMap` 无同步；`WorkspaceView.vue:189-265` 多处 handler 缺 `try/catch`；`main.go:29` 忽略 `strconv.Atoi` 错误。

**文档冲突 (Doc Conflicts，汇总至票 11)**
- `backend/AGENTS.md`（`modules`/MyBatis）、`frontend/AGENTS.md`（旧目录）、`docs/design/workspace-and-sandbox.md`（CAS Blob/`manifest.json`/`NodeStatus`）、`ADR-0006`（512MiB 预留账本）、`ADR-0007`（免凭证安全停止与 IndexedDB 草稿）均已被 v3 取代。

## Spec
**(a) 缺失或部分实现 (Missing / Partial)**
1. **动态 `editableRoots`/`runtime` 仅部分生效**：`docker_pool.go:310,323-325,380,400-402` 硬编码容器资源限额忽略 `problem.json` 的 `runtime`；`manager.go:298` 硬编码 `src/main/java/` 与 `.java`；`manager.go:685` 重载硬编码 `editableRoots`。
2. **O(1) 目录数量上限缺失**：`manager.go` 无目录计数与上限；`manager_test.go` 未测文件/字节/目录数上限。
3. **必选失败测试缺失**：无符号链接逃逸测试、无并发 `expected_revision` CAS 测试、无 `ExerciseService` 非法状态迁移与 `ENDED` 拒写测试、缺 1 节点与不可达报错路由测试。

**(b) 计划外新增或误删核对 (Scope Creep / Deletion Audit)**
- `a63e141` 与 `18e0124` 已彻底清理旧配额、暂停、冻结终审、工单、IndexedDB 草稿（全仓零残留）；无核心功能误删或明显范围蔓延。

**(c) 实现有误 (Incorrect Implementation)**
1. **工作区内符号链接绕过隔离（`manager.go:261,391,412,804`）**：仅对末级路径 `Lstat` 未检中间目录，内部符号链接可绕过 `editableRoots` 读写 `pom.xml` 或 `.git/`；`DELETE` 未检符号链接；`isForbiddenRel` 漏拦 `/.git` 结尾路径。
2. **多节点亲和路由静默回退（`SandboxRouter.java:55-68,109-118`）**：未知 `nodeId` 回退 `getFirst()` 使抛错成死代码；无 `nodeId@` 前缀多节点覆盖 `"default"` 键并泄漏 Channel。
3. **状态机与写拦截缺口（`ExerciseService.java:192-240`）**：`end()` 允许 `READY → ENDED` 跳级并触发报告入队；`updateSettings()` 在 `ENDED` 后仍可写且未校控制令牌。
4. **CAS 绕过与前端重入**：`manager.go:331,646` 对 `expectedRev == 0` 跳过 CAS；`stores/workspace.ts:123` `saveCurrentFile` 无 `saving` 重入合并。

**Summary:** Standards: 7 hard violations, 4 smell groups (worst: `ExerciseService.java:130-155` `@Transactional` 内同步调用 gRPC `createWorkspace` 且失败无补偿清理); Spec: 3 missing/partial areas, 4 incorrect implementations (worst: `manager.go` 未拦截中间目录符号链接绕过 `editableRoots` 读写 `pom.xml`/`.git/` 且无符号链接逃逸测试).

**已建修复票**：`19-fix-workspace-symlink-and-caps.md`、`20-fix-exercise-tx-router-and-state-machine.md`、`21-fix-go-workspace-errors-and-frontend-ide-standards.md`。
