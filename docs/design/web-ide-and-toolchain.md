# Web IDE 交互、前端状态与工程验证

## 前端分层

- **路由与页面**：`frontend/src/router.ts` 集中定义登录、题库、设置与演练工作台；页面组件负责组合布局与交互。
- **服务端数据**：可查询数据使用 TanStack Vue Query；mutation 成功后失效相关缓存。`frontend/src/lib/api.ts` 统一封装 HTTP 请求、Cookie、`X-Control-Token`、错误码与响应信封校验。
- **当前演练状态**：Pinia `auth` 保存登录用户与会话引导；`workspace` 保存当前演练快照、控制令牌/代次、编辑器基线、Copilot/面试官/报告流式视图状态。控制令牌仅存内存，不持久化。
- **实时通道**：所有 SSE 走 `frontend/src/lib/sse.ts`；唯一允许直接创建 WebSocket 的文件是 `frontend/src/components/TerminalPane.vue`，新增网络原语需要评审并更新文档检查白名单。
- **本地草稿**：编辑器未保存内容只保留在页面内存；刷新、关闭标签页或切换演练会丢失未保存修改。平台不提供离线草稿库或删除墓碑。

## 编辑与保存

- 打开文件时记录服务端内容、文件 `revision` 与打开请求序号；较早的异步读取结果不会覆盖后一次打开或已重置的页面。
- 编辑缓冲区与服务端基线分离，`dirty` 由当前内容与基线比较得出。保存提交 `path + content + expectedRevision`；成功后才推进基线，**保存在途期间继续输入不会被响应覆盖**。
- 并发保存调用会合并到同一在途 Promise，随后若仍有新输入再保存一次。
- 运行测试、结束演练、发送 Copilot 请求、带回 BTW 结论前均先 `ensureSaved()`；保存失败则阻止后续动作并展示错误。
- 保存返回 `REVISION_CONFLICT` 时保留本地内容并提示重新读取；`STALE_CONTROL` 时停止写操作并要求接管。
- `workspace_updated` 事件更新快照、路径与哈希；当前文件只在“没有未保存修改且路径在更新列表中”时自动重载，避免覆盖用户输入。

## 多标签页交互

- 进入工作台先申请控制权；`ACQUIRED` 时才允许保存、测试、命令、终端与 Copilot 写操作。
- 返回 `HELD` 时页面进入只读浏览；用户点击“接管控制权”后携带当前代次调用 takeover，成功后刷新令牌。
- 控制权被其他标签页接管时，SSE `control_changed` 使当前页进入 `STALE`，写操作与服务端一致地返回 `STALE_CONTROL`；终端会被服务端断开并提示重新接管。

## 实时更新与重连

- 每个演练只建立一个 SSE 连接；连接状态在 `connecting`、`connected`、`reconnecting`、`closed` 之间变化。
- 断线后按指数退避重连；重新收到 `connected` 时触发一次完整对账：重新拉取演练快照、Copilot 会话详情、面试官消息与报告，清空可能重复的流式尾部。
- 页面没有空闲轮询定时器；测试日志与报告增量只在事件到达时追加。
- SSE 事件是展示提示，最终状态以快照接口与数据库记录为准。

## 终端

- xterm 按需加载；终端组件在挂载时连接 WebSocket，卸载时释放 socket、ResizeObserver 与 xterm 实例。
- 控制令牌放在连接后的第一帧认证消息中，不放 URL；服务端返回 `opened` 后进入已连接状态。
- 输入、resize、手动“同步文件变更”分别发送 `input`、`resize`、`sync`；`kicked`、`exit`、`error` 与关闭码 4001/4002 会显示明确原因。
- 终端历史与输出属于运行视图，不进入编辑器基线；终端退出后的文件变化通过 `workspace_updated` 回到前端。

## Markdown 与内容安全

- AI 输出、报告与聊天正文统一经 `marked` 解析后由 DOMPurify 净化，再渲染到页面；不直接信任模型生成的 HTML。
- 流式渲染按动画帧节流，结束后立即刷新；卸载时取消待执行渲染。
- 用户输入、代码、日志都按文本或净化后的 Markdown 展示，不拼接到可执行上下文。

## 页面结构

- 题库页展示题目标题、难度、时长、Base/Challenge 用例数与创建入口；删除演练前先获取控制权。
- 工作台包含文件树、编辑器、测试结果、终端、Copilot 会话/审批/跟进/BTW、面试官与报告面板；布局与标签切换属于组件局部状态。
- 设置页管理个人模型、平台角色模型、Skill 与用量；保存模型后展示同步探测结果。

## 脚本与验证分层

仓库固定四个顶层脚本：

- `scripts/generate-proto.mjs`：从 `backend/proto/sandbox.proto` 生成 Go gRPC 绑定；Java stub 由 Maven 编译期生成。
- `scripts/build-runner.mjs`：构建 L2 runner 镜像；镜像不包含 `problems/`。
- `scripts/dev.mjs`：解析未跟踪 `.env`，先 `docker compose up -d --wait postgres redis`，再启动 Go、Java 与 Vite；停机时终止整个子进程树。
- `scripts/verify.mjs`：文档检查与代码门禁。

验证入口：

- `node scripts/verify.mjs --docs`：只依赖 Node 内置模块，检查文档状态标记、本地链接、反引号路径、退役文件、后端依赖边界、前端网络白名单与脚本引用。
- `node scripts/verify.mjs --quick`：Java Checkstyle+单测、runner 源码 `javac`、Go 测试/vet、前端 typecheck/lint/单测。
- `node scripts/verify.mjs --quick --build`：在 quick 基础上增加前端生产构建、入口 chunk 体积门禁与生产 LOC 审计。
- 真实 Docker 证据使用 `node scripts/build-runner.mjs` 与受 `CODECRAFT_REAL_DOCKER_TEST=1` 保护的 Go 集成测试；命令与实测结果登记在 `docs/verification-evidence-ledger.md`。

日常不依赖收费模型或浏览器自动化；仓库不再提供独立的全链路 Playwright 脚本。

## 关键源码入口

- 路由与页面：`frontend/src/router.ts`、`frontend/src/views/`、`frontend/src/components/`
- 请求与实时：`frontend/src/lib/api.ts`、`frontend/src/lib/sse.ts`
- 状态：`frontend/src/stores/auth.ts`、`frontend/src/stores/workspace.ts`
- 编辑与终端：`frontend/src/components/MonacoEditor.vue`、`frontend/src/components/TerminalPane.vue`
- 脚本：`scripts/dev.mjs`、`scripts/build-runner.mjs`、`scripts/generate-proto.mjs`、`scripts/verify.mjs`
