# 源码故障面试手册：先找提交点，再问保证在哪里失效

> 基线：`5fcdc4a`。需要业务背景时先读[《面试源码走读》的六条链路](interview-source-walkthrough.md)。本文用于模拟面试：先遮住答案画时序，再打开源码，最后说出一种能推翻自己判断的测试。

**读法：** 文中的**现状**来自源码；**风险**是满足前提才会发生的结果；**改进**不是已交付功能。行号若随代码移动，以函数名定位。

**结构：** 0 答题框架 → 1 盲区 → 2 六道事故 → 3 Git 故事 → 4 防翻车 → 5 三层追问 → 附录 证据。

---

## 0. 故障题的答题框架

| 时间 | 要讲清楚的内容 |
|---|---|
| 30 秒 | 现象是什么；它落在哪个提交点；哪一条保证失效了 |
| 2 分钟 | 时序：请求在哪一步发出、哪一步可能丢失、哪一步先提交；根因是什么；影响边界到哪里 |
| 5 分钟 | 怎么改；用什么测试证明改对了；哪种说法会推翻自己的判断 |

故障题最怕“看起来像”的因果。比如“队列满了所以堆涨”“健康页 200 所以能跑测试”“rename 了所以断电不丢”。每道题都要能指出：**源码支持哪半句，不支持哪半句。**

---

## 1. 盲区扫荡：从哪一行能读出工程判断

### 输入与资源边界

| 面试官翻到哪里 | 该解释的代码，而不只是报依赖名 | 边界 |
|---|---|---|
| [`RequestBodyAdmission.admit/LimitedStream`](../backend/server/src/main/java/ai/codecraft/common/web/RequestBodyAdmission.java#L19-L85) | 已知长度先拒绝；未知长度边读边数；大请求没有许可立即拒绝。`getReader()` 也走同一受限流。 | 不保留第二份完整 body，不等于后面的反序列化不占内存。 |
| [`ApplicationConfiguration.copilotToolJson/boundedJson`](../backend/server/src/main/java/ai/codecraft/common/config/ApplicationConfiguration.java#L19-L42)、[`WorkspaceJsonConfiguration.extendMessageConverters`](../backend/server/src/main/java/ai/codecraft/modules/workspace/config/WorkspaceJsonConfiguration.java#L24-L50) | primary 限字符串 4 KiB、文档 16 KiB、深度 16；工具 mapper 单独复制，限字符串/文档各 256 KiB、深度 32；工作区另按 `FileBatchRequest` 类型注册宽 mapper（字符串 4 MiB、文档 64 MiB），不用全局放宽普通 HTTP。 | 一个 [128 KiB 字段的对照测试](../backend/server/src/test/java/ai/codecraft/common/config/CopilotToolJsonTest.java#L10-L22) 同时断言工具可读、primary 不可读；这只证明两套 mapper 的边界，不证明所有大请求都安全。 |
| [`ReportPdfRenderer.render/TextLayout`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/ReportPdfRenderer.java#L55-L119) | 按 Unicode 码点分字形、缓存宽度、缺字显示 `[U+…]`，最多 100 页。`document.save(bytes)` 之后才判 8 MiB，再 `toByteArray()`。 | “输出有界”不能推出“渲染峰值堆 ≤ 8 MiB”。 |
| [`imageTag/ensureImage`](../scripts/docker-images.mjs#L13-L44)、[`parseConfig/serviceEnv`](../scripts/local-config.mjs#L17-L36) | 构建 tag 的哈希含平台与每段字节长度，消除拼接歧义；已有 tag 可直接复用。`.env` 是限制语法的字面量解析，不是 shell。 | 它们分别解决标识输入、避免解释配置，不自动证明构建可重现或宿主环境完全隔离。 |

### 身份与一次性

| 面试官翻到哪里 | 该解释的代码，而不只是报依赖名 | 边界 |
|---|---|---|
| [`IdentitySecrets.matches/fingerprint`](../backend/server/src/main/java/ai/codecraft/modules/identity/service/IdentitySecrets.java#L21-L65) | Argon2 盐长 16、摘要长 32、并行度 1、内存参数 19456 KiB、迭代 2；两个 permit 限制并行散列。未知账号仍走 dummy hash，减少明显的时间差。HMAC 输入先写每段长度，所以 `ab,c` 和 `a,bc` 不同。 | 减少明显时间差，不证明全接口常量时间。 |
| [`CaptchaRepository.consume`](../backend/server/src/main/java/ai/codecraft/modules/identity/repository/CaptchaRepository.java#L17-L24)、[`CaptchaService.verify`](../backend/server/src/main/java/ai/codecraft/modules/identity/service/CaptchaService.java#L48-L64) | 匹配 context 和 id 的 `DELETE ... RETURNING` 先提交，再判答案。错答案也会消耗本次有效挑战；错 context 不会消耗别人的挑战。 | 事务包错层，会把一次性语义变成“答错自动复活”。 |
| [`workspaceLocks.acquire`](../backend/sandbox/internal/workspace/locks_linux.go#L19-L45) | 全局 mutex 只管锁表，容量 1 的 channel 管实例所有权；`users` 包含等待者，取消也减引用。 | 只看持有者就删除锁项，会让旧等待者与新请求拿到同一实例的两把不同锁。 |

### 存储与约束

| 面试官翻到哪里 | 该解释的代码，而不只是报依赖名 | 边界 |
|---|---|---|
| [`SkillPackageParser.parse/frontmatter/utf8Bytes`](../backend/server/src/main/java/ai/codecraft/modules/skills/service/SkillPackageParser.java#L33-L117)、[`SkillProperties`](../backend/server/src/main/java/ai/codecraft/modules/skills/config/SkillProperties.java#L6-L15) | 路径忽略大小写查重、主文件名精确匹配、按严格 UTF-8 编码计量。YAML 除 `SafeConstructor`、深度/别名限制外，还先扫描 `AliasEvent` 拒绝标量别名。默认 32 文件、主文件 64 KiB、包 256 KiB。 | 这是受限文本包，不是任意代码插件。 |
| [`V13` 的 DROP CONSTRAINT](../backend/server/src/main/resources/db/migration/V13__logical_references.sql#L3-L20)、[`LogicalReferencesTest`](../backend/server/src/test/java/ai/codecraft/architecture/LogicalReferencesTest.java#L12-L24) | V13 主动删除跨表外键，没有删除唯一、非空及检查约束。架构测试对新迁移去掉行注释后匹配关键字。 | 它约束的是仓库写法；既不是 SQL 解析器，也不检查数据库是否已有孤儿行。 |

### 前端与命令

| 面试官翻到哪里 | 该解释的代码，而不只是报依赖名 | 边界 |
|---|---|---|
| [`useCommand.run/submit`](../frontend/src/api/useCommand.ts#L11-L59) | Hook 留存 key 和操作闭包，用 generation 拦迟到结果；以前出现过未知结果，后一次拒绝不能抹掉原意图。 | 闭包不自动深拷贝参数，也不跨刷新；它保护的是这一次组件生命周期内的意图。 |
| [`onComposerKeydown`](../frontend/src/copilot/CopilotPanel.vue#L281-L293) | 输入框的裸 Enter 先查 `isComposing` 和 `keyCode===229`。 | 中文输入法确定候选字不会误发消息；这不是全局键盘协议。 |

---

## 2. 六道事故题：预期行为、脆弱点与修复验收

### A. 已设置超时的模型调用，为何还能长时间占着 worker？

**现象。** 在驱动测试里，超时设成 15 ms，但某个模型请求仍可能长时间不释放并发 permit。

**时序。** [`ModelCallDriver.call`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/ModelCallDriver.java#L83-L107) 先同步执行 `model.chat(request).subscribe(subscriber)`，返回后才进入 `result.get(remaining, NANOSECONDS)`。订阅正常返回、后续沉默时，能按剩余预算退出；**同步 `subscribe` 本身卡住时，还没进入 `get`。**

**根因与后果。** [`finally/reapClosedTransports`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/ModelCallDriver.java#L113-L140) 会请求取消，但在 [JDK client 确认终止](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/BoundedModelHttpClientBuilder.java#L41-L52) 前不归还 permit。[配置](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/config/ModelCallProperties.java#L7-L15) 默认且至多 8 个在途调用。长期不收敛会损失可用容量，但**不等于已证实永久泄漏**。

**驱动测试证明了什么。** [驱动测试](../backend/server/src/test/java/ai/codecraft/modules/modelaccess/gateway/ModelCallDriverTest.java#L116-L147) 让订阅同步停留 60 ms，对比 15 ms 的预算：证明不会接受迟到成功，**不是**证明 15 ms 时能抢占任意 Java 调用栈。

**怎么改。** 分开量 `subscribe` 耗时、首事件延迟和 `cancel→terminated`。若启动阶段确会长阻塞，改由独立有界执行单元启动，监督者持 deadline；迟到订阅立即取消。不能只提前 release，留下隐藏的第九个物理请求。

**怎么验。** 分别控制订阅返回、首帧和连接真正关闭三个时刻；断言 permit 只在物理 transport 终止后归还。

---

### B. 一个合规的文件上传，为什么会让管理发布也返回 429？

**现象。** 文件批处理允许 64 MiB，管理发布允许 1 MiB；两者都合规，但同时发生时管理发布可能 429。

**时序。** [文件批处理与管理发布](../backend/server/src/main/java/ai/codecraft/modules/workspace/config/WorkspaceJsonConfiguration.java#L18-L38) 的限制分别是 64 MiB、1 MiB，但共用 [`Semaphore(1)`](../backend/server/src/main/java/ai/codecraft/common/web/RequestBodyAdmission.java#L19-L36)。许可由 try-with-resources 包住 [`chain.doFilter`](../backend/server/src/main/java/ai/codecraft/modules/identity/security/IdentitySecurity.java#L139-L142)，直到下游处理返回才释放；所以下游仍在处理时，其他需要许可的大请求也进不来。

**状态码怎么分。** 已知长度超过路由限制是 **413**；因 permit 忙是 **429**；未知长度不能绕过流量计数。异常包装及归还由 [`RequestBodyAdmissionTest`](../backend/server/src/test/java/ai/codecraft/common/web/RequestBodyAdmissionTest.java#L29-L90) 验证。

**根因。** 大请求许可只有 1 个，且覆盖整个下游处理；慢上传占住许可，管理发布即使只有 1 MiB 也拿不到入口。

**怎么改。** 先区分等上传、解码及业务执行的时间。把解码内存预算和业务执行预算分开，或采用加权许可，给控制类命令留容量。

**怎么验。** 同时模拟慢速合法流、超限流和先结束的小控制请求；不能靠把许可从 1 改为 100 来“支持千并发”。

---

### C. 同一用户连点十次登录；满 1000 条时只是刷新旧验证码，也会失败吗？

**现象。** 满 1000 条时，刷新同一 context 的验证码也会失败；用户看到的是 `AUTH_BUSY`。

**时序。** [`IdentityService.login`](../backend/server/src/main/java/ai/codecraft/modules/identity/service/IdentityService.java#L29-L46) 先限速、再消费验证码、再查用户比密码。十次相同提交未必都过限速；即使到达数据库，匹配同一个有效 context/id 的消费也至多成功一次。[`CaptchaStore.consume`](../backend/server/src/main/java/ai/codecraft/modules/identity/service/CaptchaStore.java#L32-L38) 与答案判定分事务。[已有集成断言](../backend/server/src/test/java/ai/codecraft/modules/identity/IdentityIT.java#L128-L140) 区分错上下文、错答案、过期和重复消费。

**脆弱点在发行。** [`CaptchaStore.replace`](../backend/server/src/main/java/ai/codecraft/modules/identity/service/CaptchaStore.java#L25-L31) 加 admission lock、清过期、查全表数量，满额在 upsert **之前**拒绝。因此满额时刷新既有 context 也失败，尽管不新增行；[图像已先生成](../backend/server/src/main/java/ai/codecraft/modules/identity/service/CaptchaService.java#L33-L46)。验证码与[登录提交](../backend/server/src/main/java/ai/codecraft/modules/identity/service/IdentityTransactionService.java#L144-L158) 还竞争[同一 advisory lock](../backend/server/src/main/java/ai/codecraft/modules/identity/repository/IdentityRepository.java#L17-L19)。

**根因。** 容量检查发生在 upsert 之前，按全表计数判断，没有区分“替换”与“新增”；所以刷新旧 context 也被当成新增来拒绝。

**怎么改。** 在同一事务区分替换与新增，只让新增消耗容量。[上限为 1000](../backend/server/src/main/java/ai/codecraft/modules/identity/service/IdentityPolicy.java#L11-L15)。

**怎么验。** 测试满额刷新、满额新增、剩最后一格时并发新增；分别计量锁等待、渲染忙、限速和表满。

---

### D. Redis 发送变慢：是堆先涨，还是告警先爆？

**现象。** Redis 发送变慢时，日志出现大量 `Task hint dropped` WARN，但本地交付仍在发生。要判断是堆先涨，还是告警先爆。

**时序。** [`TaskRealtimeBus.publish/dropped`](../backend/server/src/main/java/ai/codecraft/infrastructure/stream/TaskRealtimeBus.java#L21-L59) 先本地投递，再向单线程、128 项有界队列提交 Redis 发送。发送慢且积压到上限会拒绝入队，每次失败打一条 WARN。

**源码支持哪半句。** 更支持“远端提示丢失 + 日志量随丢弃次数增长”，不支持“队列无限增长”。同文件 `subscribe` 先 `size()` 再 `add()`，`CopyOnWriteArrayList` 不能把两个调用变成一个原子动作，128 也不是并发注册的严格上限。这是监听器注册路径，不应夸大为每个浏览器请求的竞态。

**根因。** 队列有界且发送单线程；满了只拒绝入队并打 WARN，所以远端提示会丢、日志会随丢弃次数增长。

**怎么改。** 按类型计数丢弃，限频日志，对同任务的瞬态提示合并；若上限是硬约束，同步注册的整个检查和添加。

**怎么验。** 用阻塞发送替身验证：队列不增大、本地交付仍发生、出现计数而不逐条刷屏。

---

### E. 清理命令已读过 publication，为什么 challenge 镜像仍可能入选？

**现象。** 清理预览可能把 challenge 子镜像列进候选，尽管 publication 已经被读取。

**时序。** [`containerInputs`](../scripts/container-inputs.mjs#L13-L24) 将挑战镜像写到 `challenge.identity.execution_image_digest`。[`publicationImageIds`](../scripts/docker-cleanup-policy.mjs#L32-L37) 对数组递归，但遇到对象仅取顶层 `identity.execution_image_digest`。[`clean-docker-images.mjs`](../scripts/clean-docker-images.mjs#L20-L57) 用提取结果组成保护集。

**根因。** 提取器遇到对象只取顶层 `identity.execution_image_digest`，不会进入 `challenge.identity`；所以 challenge 镜像不在保护集里。

**可在仓库根目录验证纯函数**，不访问 daemon，更不需要执行清理：

```sh
node --input-type=module -e "import {publicationImageIds as ids} from './scripts/docker-cleanup-policy.mjs'; const id=c=>'sha256:'+c.repeat(64); const p=ids([{identity:{execution_image_digest:id('a')},challenge:{identity:{execution_image_digest:id('b')}}}]); console.log({basePinned:p.includes(id('a')),childPinned:p.includes(id('b'))})"
```

定向观察：`{ basePinned: true, childPinned: false }`。这只证明提取器漏收。子镜像若受容器、current 指针或 `--keep` 保护，不会因此被删；只有还满足候选条件时才可能误入计划。合法静态题没有执行 digest 时，现提取器又会中止清理。

**修复验收。** 分别解析管理产物与 Go 投影，显式区分静态、基础和挑战，端到端断言 **plan 不含受保护的子镜像**。不能递归收集所有 SHA，因为内容摘要不是镜像 ID。

---

### F. 健康页返回 200，用户为什么还是不能运行测试？

**现象。** 健康页返回 200，但用户启动测试仍可能失败。

**时序。** [`DatabaseStatusMapper.isMigrated`](../backend/server/src/main/java/ai/codecraft/modules/status/mapper/DatabaseStatusMapper.java#L8-L12) 只确认指定 schema 可见；Go [`status.Check`](../backend/sandbox/internal/status/server.go#L15-L19) 对有效 context 返回 `Serving:true`。[`StatusService.check`](../backend/server/src/main/java/ai/codecraft/modules/status/service/StatusService.java#L27-L47) 顺序查 DB 和 gRPC，后者设 1 秒 deadline。[Controller](../backend/server/src/main/java/ai/codecraft/modules/status/controller/StatusController.java#L20-L24) 据此回 200/503。

**这不检查什么。** 最新迁移、Docker 可用性、题包加载或任务槽位都不在检查范围；高频调用也实际消耗 JDBC/servlet 资源。

**根因。** 健康检查只证明 schema 可见和 Go 进程能应答，不证明迁移、执行器、题包和槽位就绪。

**怎么改。** 拆开进程存活、依赖连通和业务就绪三个问题。深检查定时采样并标注采样时间；不让每次负载均衡探测都启动容器。

**怎么验。** 分别让 schema 存在但业务表未就绪、Go 可应答但执行器不可用，检查外部状态能否区分。

---

## 3. 三个 Git 故事：可讲修复，不虚构线上事故

| 提交与 S（旧行为） | T / A（目标及改动） | R（证据与边界） |
|---|---|---|
| **`a475e3f`，父 `bdb255d`**。旧 `prepareContainerInputs` 在最终 digest 目录逐文件 `wx` 写入。文件 A 可见时 B 可能还没写完；文件级排他不是整组提交。 | 目标是并发准备者只看到完整输入。[`persistContainerInputs`](../scripts/container-inputs.mjs#L35-L63) 在同父目录 staging 写全，再 rename 目录。若别人先发布，不猜平台特有错误码，而是核对目标内容；保留发布与清理双重异常。 | [临时目录测试](../scripts/docker-images.test.mjs#L18-L41) 注入写部分内容后失败，断言无半成品；四个并发调用得到同一个完整目录。没有逐文件及父目录 fsync，不能说证明了断电持久性。 |
| **`11a79c4`，父 `5b3e32d`**。旧 `Runner.observe` 每 500 ms 取日志快照并 persist，再检查结果文件，未就绪还 inspect。没有输出也要付 IO 成本。 | 目标是降低空闲写放大，不放弃停止/授权检查。[`tailLog.checkpoint`](../backend/sandbox/internal/execution/evidence.go#L123-L132) 只对 dirty 日志出检查点；[`Runner.observe`](../backend/sandbox/internal/execution/runner_linux.go#L451-L523) 用单个 collector 等完成，tick 仍查意图、权限和预算；退出先 cancel 再 join。 | [手动 tick + 假 daemon](../backend/sandbox/internal/execution/observation_linux_test.go#L17-L105)：安静时版本为 1，新增日志后为 2，取消后返回，daemon 请求计数为 1。是调用次数断言，不是生产 QPS。必要写入仍持 [`stateMu`](../backend/sandbox/internal/execution/registry_linux.go#L374-L388)。 |
| **`7a42ae9`，父 `cfeef7d`**。旧 `FeedbackStore.reply` 先锁管理员再锁 owner，而密码重置按 ID 排序；当 ID 顺序相反，两路径可能互等。 | 目标是统一锁序，又不能在鉴权前查询私有反馈。[`reply`](../backend/server/src/main/java/ai/codecraft/modules/workspace/service/FeedbackStore.java#L83-L97) 先查管理员资格，定位 owner，再用 [`authorizeAdministratorForOwner`](../backend/server/src/main/java/ai/codecraft/modules/identity/service/IdentityTransactionService.java#L82-L95) 取得两行锁并重验身份。底层 [`lockUsers`](../backend/server/src/main/java/ai/codecraft/modules/identity/repository/IdentityRepository.java#L32-L36) 使用 `ORDER BY id FOR UPDATE`，随后再读反馈。 | [FeedbackStoreTest](../backend/server/src/test/java/ai/codecraft/modules/workspace/service/FeedbackStoreTest.java#L104-L120) 检查无权者不查反馈、二次鉴权失败不写回复。Mock 能验证拒绝路径，不证明真实 PG 不再发生任何死锁。 |

复盘时比较的是**父提交与改动后的函数**，而非引用提交标题。可直接运行：

```sh
git diff a475e3f^ a475e3f -- scripts/container-inputs.mjs
git diff 11a79c4^ 11a79c4 -- backend/sandbox/internal/execution/runner_linux.go
git diff 7a42ae9^ 7a42ae9 -- '*FeedbackStore.java' '*IdentityTransactionService.java'
```

### TODO 也要辨义

[答题骨架](../problems/cart-total/1.1.0/initial/src/main/java/interview/CartTotal.java#L13) 的 TODO 是给考生的；[`registry_linux.go:388`](../backend/sandbox/internal/execution/registry_linux.go#L382-L391) 的 `context.TODO()` 是传给[本地注册记录读取](../backend/sandbox/internal/execution/registry_linux.go#L255-L283)的 context，不是挂起的网络请求。应讨论持锁磁盘 IO 的取消和停机边界，而非从关键词推导泄漏。

---

## 4. 防翻车清单：一句话说到保证的边界

| 不要主动声称 | 被问到时准确的回答 |
|---|---|
| 全链路逐 token 背压 | [HTTP body subscriber](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/BoundedModelHttpClient.java#L57-L86) 在交付 buffer 前计量并能取消；[SDK 事件层](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/ModelCallDriver.java#L188-L217) 请求 `Long.MAX_VALUE`，按累计字节拒绝越界，不是逐 token demand。 |
| 支撑千并发而且零丢失 | 文中的 permit、队列、连接数是**准入上限**，不是吞吐。拒绝过载与成功服务这么多请求不是一回事；Redis hint 设计就允许丢。见事故 A–D。 |
| 所有 secret 都被剥离，所有服务都是最小镜像 | [`serviceEnv`](../scripts/local-config.mjs#L83-L99) 从 `{...inherited}` 出发，删除已知配置键再按服务注入；未知宿主变量并不自动清空。环境可见也不等于被 Vite 打进包。[Go](../backend/sandbox/Dockerfile#L1-L7) 用 scratch；[Java](../backend/server/Dockerfile#L1-L6) 用 digest 固定的 Maven base，不是 jlink 运行时。 |
| Compose 接受的参数写进本地 `.env` 就一定生效 | [`compose.yaml`](../compose.yaml#L24-L25) 有 `EXERCISE_MAX_UNFINISHED`、`HOST_LLM_PROXY_TOKEN_TTL`，而 [`local-config.mjs`](../scripts/local-config.mjs#L5-L25) 的字面量解析器拒绝白名单外键；[`dev.mjs`](../scripts/dev.mjs#L12-L13) 实际走后者。应按启动入口验证。 |
| 全模型 Eval 已证明省钱、省延迟 | [`CopilotPersistenceIT.familyEval/evalReads`](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotPersistenceIT.java#L1763-L1829) 统计脚本调用、本地信封字节和估算 token，给读取替身加入 80 ms。[`CopilotReplayEvalTest`](../backend/server/src/test/java/ai/codecraft/modules/copilot/service/CopilotReplayEvalTest.java#L17-L38) 另有 PG 环境门禁。它适合验证预算守恒与执行次序，不是供应商账单或公网测速。 |
| PDF 输出上限就是堆上限；无外键就是无约束；原子 rename 就是断电不丢 | 分别指出限制发生在 `save` 之后、唯一/检查约束仍在、rename 原子可见与 fsync 持久性不同。对应第 1 节与故事 A。 |

---

## 5. 三层追问：回答到哪里才算讲明白？

### 决策一：为什么同时看墙钟、单调钟和 transport 生命周期？

1. **怎么做？** [`ModelCallDriver.call/remaining/reapClosedTransports`](../backend/server/src/main/java/ai/codecraft/modules/modelaccess/gateway/ModelCallDriver.java#L83-L132) 取授权绝对剩余时间与单调耗时剩余预算的较小值；响应返回前再查，物理 transport 终止才还槽。
2. **为什么不是一个 read timeout？** 单次读等待、整个轮次最多耗时、业务还有权交付多久，是三个量。持续有小片段到达不代表业务期限可以滚动续期；墙钟回拨也不应增加本轮单调预算。反例见事故 A，不能声称硬实时抢占。
3. **100 倍时先坏哪？** 先测每次建连/TLS 成本和 `cancel→terminated` 的槽位占用。如果换共享 HTTP client，必须把回收单位改为单请求/流，不能为取消一个请求关闭所有请求共享的 client。用[晚到订阅用例](../backend/server/src/test/java/ai/codecraft/modules/modelaccess/gateway/ModelCallDriverTest.java#L134-L147)作为回归起点。

### 决策二：为什么用部分唯一索引，而不让 Java 先 count 再 insert？

1. **怎么做？** [V19](../backend/server/src/main/resources/db/migration/V19__personal_model_connections.sql#L16-L19) 用 `lower(name)` 与 `WHERE deleted_at IS NULL` 只约束活记录；[V60](../backend/server/src/main/resources/db/migration/V60__copilot_explore_delegation.sql#L8-L14) 把条件唯一索引与 slot 范围检查组合。
2. **为什么不只查数量？** 两个事务可以同时通过预检，唯一索引才在写入时裁决。普通全表 `UNIQUE` 又会禁止软删后合法复用名字。外键解决父记录存在性，不解决“只在 `WAITING` 时每槽一人”。
3. **100 倍时先担心索引体积？** 先查状态演进：新增一种“仍活跃”的状态却没加入[索引谓词](../backend/server/src/main/resources/db/migration/V60__copilot_explore_delegation.sql#L3-L7)，数据量很小时也会静默放松约束。验收要有“状态 × 并发写入”的真实 PG 测试、逻辑引用孤儿检查；吞吐问题再用执行计划和锁等待验证。

### 决策三：既然只有一个 Go 进程，为什么不是一把大锁？

1. **怎么做？** [`workspaceLocks.acquire`](../backend/sandbox/internal/workspace/locks_linux.go#L19-L45) 用短 mutex 保护实例锁生命周期，channel 允许等待者取消；引用计数必须包含尚未取得 token 的调用者。
2. **为什么不是永久 `map[id]*sync.Mutex`？** 大锁让互不相干的演练互相等待；永久 map 增长且普通 mutex 等待不能直接选择 context。当前方案以更复杂的锁项回收换取实例隔离和可取消等待。
3. **100 倍时为什么还像大锁？** [`MeasureExerciseStorage`](../backend/sandbox/internal/workspace/capacity_linux.go#L96-L139) 排序取得多个实例锁后 defer 解锁，再逐目录扫描。排序避免相反顺序的等待环，不保证等待短。测锁集合大小、持锁总时长和取消比例；若改分片扫描，要在结束时核对版本，不能把多个时刻的计量当成一致快照。

---

## 附录：证据账本，哪些结果可以报？

以下是第三轮分析当时的定向记录，基线相同，测试有重叠，不累加成覆盖率，也不代表本文编辑时重新运行。第一、二轮的证据见[《面试源码走读》附录](interview-source-walkthrough.md#附录本文结论的验证边界)。

| 实际执行 | 不能据此声称 |
|---|---|
| Java 第一组 18 项通过；第二组 `ModelCallDriverTest` 26、`TaskRealtimeBusTest` 2 项通过，`CopilotReplayEvalTest` 1 项条件跳过；Node 镜像/配置 17 项通过。另运行事故 E 的纯函数检查。 | 未做 Linux runner 实测、生产误删、真实 PG 死锁复现、千并发压测或供应商账单验证。 |

重跑第三轮定向验证（仓库根目录；Windows 使用 `mvnw.cmd`）：

```sh
(cd backend/server && ./mvnw -B -ntp -Dtest=RequestBodyAdmissionTest,CopilotToolJsonTest,LogicalReferencesTest,SkillPackageParserTest,FeedbackStoreTest,ReportPdfRendererTest,ModelCallDriverTest,TaskRealtimeBusTest,CopilotReplayEvalTest test)
node --test scripts/docker-images.test.mjs scripts/model-config.test.mjs
```
