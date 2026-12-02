# 前端通用编码规范

## 架构与状态边界

- **目录**：`src/router.ts`、`src/lib/{api,sse,types,markdown,reportSummary}.ts`、`src/stores/{auth,workspace}.ts`、`src/views/`、`src/components/`。
- **分层组织**：Vue 3 Composition API + `<script setup lang="ts">`。页面负责布局组合，组件负责展示交互，composable 封装可复用逻辑，`src/lib/api.ts` 封装请求与校验。
- **状态单一事实来源**：可查询的服务端实体由 TanStack Vue Query 管理，mutation 后失效/更新对应缓存；Pinia `auth` 管理会话引导，`workspace` 管理当前演练快照、控制令牌/代次与流式视图状态；表单与弹窗等局部状态留在组件内。控制令牌与会话凭证只保存在内存，不写入 `localStorage`/`sessionStorage`。
- **类型与生命周期**：外部响应校验后使用；`@typescript-eslint/no-explicit-any: error` 已自动化。Monaco、xterm 等第三方有状态实例使用局部引用或 `shallowRef`，由所有者销毁；定时器、事件订阅与 SSE 在组件卸载或作用域失效时清理，异步回调应用前核对当前页面/账号归属。

## 网络、安全与交互

- **统一请求与错误边界**：所有 HTTP 走 `src/lib/api.ts`，集中处理 Cookie、控制令牌、响应信封校验与结构化错误码；版本冲突、控制权过期与结果未知时不自动重放写操作，先查询或让用户显式重试。
- **统一 SSE 管理**：所有 SSE 走 `src/lib/sse.ts`，订阅、去重与重连对齐服务端快照；连接中断与任务终态分开表达。
- **终端例外**：`src/components/TerminalPane.vue` 是唯一允许直接创建 WebSocket 的文件；新增传输入口必须评审并更新 `verify.mjs --docs` 白名单。
- **路由与主题**：路由集中在 `src/router.ts` 定义，跳转使用命名路由；Tailwind v4 通过 `src/style.css` 与 `@tailwindcss/vite` 生效，不覆盖组件库或编辑器内部布局样式。
- **安全与可用性**：非可信文本（如 AI 输出、日志、代码）按文本渲染，Markdown 渲染走净化防护 XSS；凭证不进 URL、日志或 `localStorage`；表单具备完整可访问性与键盘可用性，缺失值明确展示 `-` 或空态，区分有效 `0` 与缺失。

## 验证

- 改完后跑对应范围的 `typecheck`、`lint`、`test:unit`；路由、打包或全局样式调整时跑 `npm --prefix frontend run build`。状态流与交互测试覆盖正常、空态、失败与卸载清理分支。
