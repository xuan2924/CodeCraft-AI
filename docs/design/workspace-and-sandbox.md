# 不可变工作区、Docker 沙箱与题包隔离

## 所有权与磁盘布局

Go 执行节点拥有工作区的全部物理事实，Java 只在 PostgreSQL 保存 `revision` 投影与执行记录：

- `workspaces/<exerciseId>/`：当前可编辑工作树，仅该目录会挂载进开发容器。
- `git/<exerciseId>.git/`：独立 Git 目录，不位于工作树内，因此开发容器看不到 `.git`。
- `meta/<exerciseId>.json`：工作区所属题目标识，用于节点重启后恢复可编辑范围。
- `cache/`：开发容器共享依赖缓存；`sockets/`：热测与代理 Unix Socket。

Go 不连接 PostgreSQL，也不能从 `NOT_FOUND` 推断 Java 侧意图；所有工作区操作都以 `exerciseId` 为幂等键。

## 工作区生命周期

1. **创建**：读取 `problems/<id>/problem.json` 与 `starter/`，复制初始工程，初始化独立 Git 仓库并提交初始版本；`revision` 从 1 开始，同时记录题目的 `editableRoots` 与运行时资源。
2. **读取/快照**：`GetWorkspace` 返回当前 `revision`、路径列表与每文件 `contentSha256`；`ReadFile` 返回内容、哈希与读取时的 `revision`。
3. **删除**：先关闭对应容器，再删除内存状态、元数据、Git 目录与工作树。Java 侧删除演练后以最佳努力调用；失败不回滚已提交的业务删除。

## 写路径、乐观并发与提交点

所有写入走 `ApplyBatch`：

1. 校验 `expectedRevision` 必须等于当前版本（0 不是通配符，直接冲突）。
2. 校验 `fenceEpoch` 写栅栏：0 表示未携带授权；小于已记录水位返回 `STALE_FENCE`；更大则推进水位。Java 用当前页面控制代次作为该值。
3. 校验路径：拒绝空值、NUL、绝对路径、盘符、`..` 穿越、`.git` 段、符号链接/联接点与超出 `editableRoots` 的路径；每个路径分量都在工作区根内检查。
4. 校验容量：文件数、目录数、总字节与单文件大小有固定上限（见 `manager.go` 常量），在落盘前一次性计算。
5. 预校验全部变更后才写盘；使用临时文件加重命名提交单文件，避免半写入。
6. 仅当文件内容真实变化时递增 `revision`；相同内容保存返回未变化。成功后异步排队 Git 提交（提交信息带 `[rev:N]`），不阻塞保存热路径。

`SyncExternalChanges` 在开发命令/PTY 结束后重新扫描工作树，按哈希差异更新索引并在有变化时递增 `revision`；开发容器产生的改动因此进入与普通保存相同的版本序列。

`RestoreRevision` 先刷新 Git 队列，校验 `expectedRevision` 与 `fenceEpoch`，再以指定提交或 `HEAD~1`（`UNDO`）恢复工作树，重新扫描并递增 `revision`；恢复本身也产生新提交，不抹除历史。

## 读、检索与历史

- `Grep` 在 Go 内以文本或 RE2 正则扫描工作树，支持路径前缀、上下文行与结果上限；正则语法由 Go 唯一裁定。
- `History` 读取 Git 日志并可按提交返回 diff；diff 超长时截断。
- 读取与检索都经过同一符号链接与路径校验，并返回当前 `revision`；Java 在返回前再次核对演练归属。

## L2 权威测试容器

- 每个演练复用一个热测容器，同一演练的并发创建被去重；容器从固定 runner 镜像启动，`NetworkMode=none`，`CapDrop=ALL`，`no-new-privileges`。
- 容器默认使用镜像内的非 root 用户；需要与宿主 Go 进程共享 bind mount 的工作区或 Unix Socket 时，用 `SANDBOX_CONTAINER_USER=<uid>:<gid>` 对齐 UID/GID（测试与 Linux 开发环境）。
- 只读挂载题目根到 `/opt/problems`；**不把题目复制进镜像**，开发容器也永远看不到该挂载。
- Go 通过 Unix Socket 发送 `problemId`、`target`（`BASE` / `CHALLENGE`）、超时与候选文件；`HotTestDaemon` 只接受候选 `src/main/java/**` 源码，权威测试从题包 `tests/base` 或 `tests/challenge` 复制，用户自写测试不参与判定。
- 编译在常驻 JVM 内完成；测试在隔离子 JVM 中运行，结果通过独立结果文件回传，避免标准输出伪造或截断。超时会强制终止子进程并返回 `TIMEOUT`；容器异常或取消后销毁该演练容器，下一次重新创建。
- **已知残余风险**：`HotTestDaemon` 与候选测试在同一容器、同一 UID 下运行，独立结果文件只阻断标准输出伪造，无法阻止同 UID 进程篡改结果文件；该风险由容器隔离、题包只读挂载与一次性容器销毁约束，当前接受为残余风险。
- 返回 `TestSummary` 的 `state`、通过/失败/错误/跳过计数、编译与测试耗时、编译错误与用例列表。`expectedRevision` 非 0 且与当前版本不一致时返回 `REVISION_CONFLICT`。

## 常驻开发容器

- 每个演练最多一个开发容器，挂载工作树到 `/workspace`、共享缓存到 `/cache`，并挂载代理 Socket 目录到 `/run/codecraft`；不挂载题目、Git 目录或提交收据。
- 仅接入静态 `internal` Docker 网络；网络缺失时自动创建；已存在但 `internal=false` 时拒绝挂载。容器无公网直连路由。
- 资源和 CPU/PID 上限来自 `problem.json` 的 `runtime`（Java 创建时校验，Go 再次应用），并保留 `CapDrop=ALL` 与 `no-new-privileges`。
- 命令通过 `bash -lc` 在 `/workspace` 或受控子目录执行；目录拒绝绝对路径与 `..`。stdout/stderr 有界回传，超时或取消返回 `TIMEOUT` / `CANCELLED`。Docker 没有单次 exec 的 kill API：取消只会关闭 exec attach 流，命令是否终止取决于容器内进程与容器生命周期（必要时通过销毁容器终止）。
- 交互终端使用 TTY exec，支持原始输入、resize 与退出码；终端退出后同样执行外部变更同步。
- 容器空闲由后台回收；启动时按 `codecraft.managed=true` 标签清扫遗留容器。节点以信号量限制并发容器数，销毁确认后才释放槽位。

## 题包与阶段隔离

- 题包是 `problems/<id>/problem.json`、`README.md`、`CHALLENGE.md`、`starter/` 与 `tests/base|challenge/` 的目录约定；`ProblemCatalog` 启动时扫描并按 `problem.json` 动态读取标题、时长、可编辑根与运行时资源。
- `BASE` 与 `CHALLENGE` 使用各自的权威测试目录；进入 `CHALLENGE` 后测试目标切换为挑战套件。开发容器无论阶段都不挂载任何权威测试目录。
- 工作区只包含 `starter/` 内容；用户可编辑范围由 `editableRoots` 限定，构建描述文件与只读说明不在默认可编辑范围内。

## 多节点亲和

- Java 配置多个 Go 节点；创建演练时选择节点并把 `sandbox_node_id` 持久化。之后该演练的读写、测试、命令、终端、删除都路由到同一节点，不做跨节点迁移或重分配。
- 节点 `Health` 报告 `node_id`、`ready`、活动/最大容器数与已加载题目列表；Java 在创建时使用节点清单，未知节点显式报错，不从其他节点的 `NOT_FOUND` 推断状态。
- 节点重启后从磁盘元数据恢复工作区状态；容器不续接旧 PTY，旧执行按登记取消或等待清理。

## 错误映射

Go 错误到 Java 错误码的稳定映射：

- `ErrRevisionConflict` → `REVISION_CONFLICT`
- `ErrStaleFence` → `STALE_CONTROL`
- `ErrInvalidPath` / `ErrNotEditable` → `FORBIDDEN`
- `ErrCapacityExceeded` → `RATE_LIMITED`
- 不存在 → `NOT_FOUND`；其余 → `SANDBOX_ERROR`

## 关键源码入口

- 工作区与 Git：`backend/sandbox/internal/workspace/`
- 容器、代理桥与测试执行器：`backend/sandbox/internal/runner/`
- gRPC 服务：`backend/sandbox/internal/server/`
- Java 路由与网关：`backend/server/src/main/java/ai/codecraft/sandbox/`
- 题包：`problems/<id>/problem.json`
