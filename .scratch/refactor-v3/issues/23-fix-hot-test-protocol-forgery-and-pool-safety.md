# 23: 修复 HotTestDaemon 结果协议伪造、资源泄漏与前端测试结果展示缺陷

**What to fix:** 将 `JunitForkRunner` 结构化结果改为通过独立文件描述符/专用结果文件回传（不再依赖候选代码可写入的 stdout `__CC_RESULT__:` 前缀），防止伪造 `PASSED` 或 256KB 输出截断结果；修复 `HotTestDaemon` 子进程/流未在 `finally` 释放、`outputBuf` 数据竞争、`readNBytes` 短读、`_tests/` 路径碰撞与手写 JSON 解析脆弱问题；修复 `ExerciseService.runTestSync()` DB 异常挂死和 `TestResultsPane.vue` 展示缺陷。

**Blocked by:** 05

**Status:** ready-for-agent

**Source:** Standards & Spec review of ticket 05

## Acceptance Criteria
- [ ] `JunitForkRunner` 将 JSON 结果写入由 `HotTestDaemon` 指定的只读不可预测路径或独立 fd，候选代码向 stdout 打印 `__CC_RESULT__:{...PASSED...}` 后 `System.exit(0)` 无法伪造通过，且超 256KB 输出不丢结果
- [ ] `HotTestDaemon` 使用 `try/finally` 确保异常或中断时强制销毁子进程并关闭流；修复 `outputBuf` 并发读写竞争、循环读满请求帧替代单次 `readNBytes`、阻止候选源码覆写 `_tests/` 目录
- [ ] `ExerciseService.launchTest` 在任意分支（含 DB 异常）下均保证 `doneFuture` 正常完成，避免 `runTestSync().join()` 永久挂死
- [ ] `TestResultsPane.vue` 在 `RUNNING`/缺失态下对 `compileMs`/`testMs`/`durationMs` 展示 `-`（区分真实 `0 ms` 与缺失），`SKIPPED` 不显示为红色失败图标，历史按钮补齐 `type="button"` 与 `aria-current`
- [ ] 新增确定性单测覆盖：伪造 `__CC_RESULT__:` 被判失败、`TestResultsPane` 缺失态与 `0 ms` 渲染

## References
- `runner/{HotTestDaemon.java,JunitForkRunner.java}`
- `backend/server/src/main/java/ai/codecraft/exercise/ExerciseService.java:394-453`
- `frontend/src/components/TestResultsPane.vue:40,76,106-126`
- 不变量 #6、#8（`.scratch/refactor-v3/spec.md`）

## Comments
