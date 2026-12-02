# Wave 4 事前登记（首个供应商请求前）

> 文档状态：HISTORICAL（历史记录，不描述现行实现）｜ 基线：v2（2026-11）


- 基线 `69fe8d8`，`https://api.deepseek.com`，固定模型标识 `deepseek-flash`，OPENAI_CHAT、thinking OFF、max output 4096，temperature 默认。先从运行进程直接用 TLS GET `/models` 验证凭据及授权模型是否可见，不跟随重定向；该请求不带代码、提示词或题包。若服务端未列出指定 ID 不自动选择近似型号，报告并请求确认。401/403 立即停，5xx 或网络不可达连续两次即停，不绕开。客户端只归档状态码/耗时/模型 ID，不记录 header 或响应原文。
- 公开输入白名单：`problems/sliding-window-rate-limiter/1.0.0/README.md` 和 `initial/` 中 6 个普通文件。仅使用公开 base 说明，不向模型发送 acceptance、challenge、reference、容器日志、隐藏断言、环境变量或仓库其他内容。隔离新工作区/会话，每轮最多 12 次模型派发、32 工具步、300 秒；超限、无 usage、失败均保留，不替换样本。密钥仅进程内使用，请求仅发往指定 origin；最终扫描本轮产物及隔离数据库逻辑内容，禁止落入日志/报告/明文记录。
- 初始内容摘要：对各文件原字节 SHA256，按相对路径排序的 `path:hex` 映射编码为无空格 JSON，再 SHA256，结果 `c354e23dc2d512adddc0ac68a9afab572b2783deb5acc139e7c6ba4a9eb69bb2`；公开 README SHA256 `6a32956bb93260c39956c626e252a9071a332199941f1cfca0dabd4018b51a95`。包校验回执 `dc9b7908d1e299a62ddf251bdecd023e93ad1165ed8f16fccbbf4bb5496b4a1a`。
- 4A 两轮，从同一初始文件集独立完成公开 base 限流器，成功要求：真实工具读取、提交了修改、本地受限 Docker base 9/9 通过。不开 challenge，隐藏测试结果仅本地记录计数，不反哺提示词。
- 4B 四轮，顺序 ON/OFF/OFF/ON。使用相同的公开源文件，先完整读取 `SlidingWindow.java`，随后分轮读取其他初始文件，最后要求把早期读取的文件中的 acquire 返回语句末尾注释原样复制到一个指定位置，仅改注释。ON 保留最近 1 个完整单元；OFF 保留 20 个（轮次数小于 20）；其余参数不变。比较是否折叠、`read_evidence` 回读次数、调用、全族上报 usage、输入估算与真容器相同的内容断言；若模型提前转述、未折叠、或不回读，注明未触发或偏离，不强行算作压缩有效。新任务只给定位指令，不直接给注释文本。不得把 4B 的特定断言当成完成 4A 限流器。
- 每轮分别记录终态、耗时、模型派发/工具步、实际宽度>1 只读窗口数、provider input/output/total、usage 缺失次数；只将上报且语义相同的值比较，本地估算不代替账单。未进入真实任务的门禁失败不算 6 个失败样本。
