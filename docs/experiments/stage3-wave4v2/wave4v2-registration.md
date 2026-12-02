# Wave 4 二期事前登记（先登记、后预检；与一期不合并）

> 文档状态：HISTORICAL（历史记录，不描述现行实现）｜ 基线：v2（2026-11）


- 生产 HEAD `69fe8d8f6788df3e98be416d2cfab6385d17e9c9`。唯一付费服务：`https://api.deepseek.com`，OPENAI_CHAT `deepseek-flash`，thinking OFF，max output 4096，temperature 默认。Windows 子进程仅在内存中刷新 `DeepSeek` 用户变量；固定 origin，预检一次 `GET /models`，需 200 且精确列出模型才派发。401/403 立即停，连续两次 5xx/网络不可达立即停并报告。不写凭据，不把它当模型上下文。
- 修复一：真实 SDK 出站请求只提供 `read/read_evidence/edit/write`，没有 shell、联网、委派或模型侧测试工具；文件路径仍有限制，未经允许的输出在执行前拒绝，记脱敏名字与拒绝类别，不记参数。每次 `.jsonl` 的 `localBaselineInput` 为这个**4 schema** 请求的本地未校准估算；PG `copilot_turn.estimated_input_tokens` 为生产 **14 schema** 的规划/动态校准估算，不能当作同一请求的估算，只有 SDK usage 是提供商返回的实际数量（亦非费用账单）。
- 修复二：4B 本地容器直接运行 `alpine:3.21 sha256sum`，不经 `sh -c` 或宿主引号解析；真实工作区内容进 stdin，仅留期望/实测 SHA256、exit 及判定。非零退出或非法摘要是夹具错误，不算模型内容错误。先离线执行已知输入对照。
- 题包 `sliding-window-rate-limiter@1.0.0`。只允许公开 README 和 `initial/` 六个普通文件：`AGENTS.md`、`pom.xml`、`src/main/java/limiter/{AGENTS.md,QuotaKey.java,Rule.java,SlidingWindow.java}`。汇总 SHA256 `c354e23dc2d512adddc0ac68a9afab572b2783deb5acc139e7c6ba4a9eb69bb2`，README `6a32956bb93260c39956c626e252a9071a332199941f1cfca0dabd4018b51a95`；逐文件摘要及算法（按路径排序、无空格 JSON 映射的 SHA256）见 [public-digests.json](public-digests.json)。只可改 SlidingWindow.java；隐藏 reference/challenge/验收源码、Docker 日志和测试结果不进模型请求。测试运行器在独占数据库中省略额外模型兼容性探针。
- 顺序 `A1, A2, B1-on, B2-off, B3-off, B4-on`；每轮独立用户/会话/工作区/任务族，最多 12 次模型派发 / 32 工具步 / 5 分钟。预算耗尽、中断、缺失 usage、无回读或判错均原样保留，不替换样本。A1/A2 必须真实读、提交后由本地独立 Docker base 验收 9/9；不以模板成绩或 JUnit 退出码代替。B 使用相同强制定位早期代码注释的任务；ON 保留最近 1 个完整单元，OFF 保留 20 个；要求提交结果逐字节匹配期望文件；回读/折叠是否发生另外计数，不预设改进。
- 登记产物目录 `docs/experiments/stage3-wave4v2/live`，只允许新建。记录各轮 SDK I/O/T、两种估算、实际 read window、`read_evidence`、账本 usage 缺失与回执、容器断言、墙钟。运行结束在宿主内存扫描专用 DB `pg_dump --data-only` 与归档；销毁专用 Compose 资源，最后运行 180s quick 门禁。一期 `stage2/` 只读，执行前文件清单摘要（Git Bash `find ... |sort|xargs sha256sum|sha256sum`）为 `ddbdb59bebebf100e65153ad94e660b1d4420dd976f2ca8cc5fc06874281a25b`。
