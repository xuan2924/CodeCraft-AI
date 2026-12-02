# 后端通用编码规范

## 架构与数据边界

- **扁平包与单向依赖**：代码按领域放在 `ai.codecraft.{ai,auth,common,copilot,exercise,health,model,redis,sandbox,skill}`；跨包调用走公开 Service，不直接读写别家内部表。
- **持久化**：使用 Spring `JdbcClient` + 手写 SQL 与行映射；不引入 ORM。SQL 参数化，动态排序走白名单，集合读写防 N+1。
- **Schema**：Flyway 基线为单文件 `V1__init.sql`；已发布迁移不可篡改，新增迁移只追加。物理外键是现行契约；CASCADE 仅用于严格归属父聚合且无独立审计价值的子表，账单/审计引用默认用 `SET NULL`/`RESTRICT`（`llm_usage_logs.user_id` 是已确认例外：随用户删除，隐私优先，见 ADR-0009）；无触发器。每条级联边界由 `SchemaCascadeIntegrationTest` 在真实 PG17 验证。
- **契约唯一来源**：Protobuf 是跨端生成代码的唯一来源，删除字段保留编号不复用；应用配置集中绑定到 `@ConfigurationProperties`，不在业务代码散落读取环境变量。
- **数据安全与幂等**：外部调用透传超时与取消，流/队列有界；副作用结果未知时先对账，不盲目重放。

## Java 规范

- **分层**：Controller 管路由、入参校验与响应映射；Service 管业务编排、授权与短事务；`JdbcClient` 的 SQL 放在 `@Repository`/`*Store` 或 Service 的短事务方法中，不包纯透传层。默认写具体类，仅在需要多实现或隔离契约时抽接口。
- **数据载体**：请求/响应 `XxxRequest` / `XxxResponse`，内部传值 `XxxDTO`，不可变对象优先 `record`；携带密钥的类型必须在 `toString()` 脱敏。
- **事务边界（核心红线）**：`@Transactional` 只标在 Service `public` 方法上（注意 Spring 代理与同类自调用失效问题）。**事务内禁止调用大模型、外部 HTTP/gRPC 或做大文件耗时解析**；需独立短事务时由专门的 `*Store` 承担。
- **并发与异常**：默认虚拟线程（`spring.threads.virtual.enabled: true`、`Executors.newVirtualThreadPerTaskExecutor()`）；仅在外部资源边界用信号量/许可限流，不引入无依据的固定线程池。业务异常用 `BusinessException` + 错误码；资源用 try-with-resources，日志用 SLF4J 参数化且不打印凭证/Cookie/原始敏感 SQL。

## Go 规范

- **简洁与接口**：按使用方需要定义小接口，不预建多余接口；导出 API 写明用途注释。
- **Context 与错误**：阻塞/IO 调用首参传 `ctx context.Context` 沿链透传；error 用 `fmt.Errorf("...: %w", err)` 包装并用 `errors.Is/As` 判定，不在普通流程吞掉 `Close`/刷新错误。
- **并发与资源**：Goroutine 明确退出路径与所有者，channel 由写入关闭方负责关闭；共享可变状态加锁且带锁值不复制；循环内资源及时释放（`defer` 放单次操作作用域）。
- **工作区安全**：路径/符号链接防御、Git 提交串行化、`revision`/`fenceEpoch` 校验不可绕过。

## 验证

- 后端：`./backend/server/mvnw.cmd -f backend/server/pom.xml -q validate`（Checkstyle）、`go -C backend/sandbox test ./...`、`go -C backend/sandbox vet ./...`。
- 文档：`node scripts/verify.mjs --docs`。
