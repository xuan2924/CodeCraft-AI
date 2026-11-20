# 01: CI Linux 存储测试看门、题包触发与死锁/保留策略顺手修

**What to build:** 开发者在本地或 CI 运行快速验证时，Linux 环境真实执行工作区 CAS 存储与冻结恢复测试（Windows 环境自动完成 Linux 测试交叉编译校验），修改任意题包 Markdown 文档均会触发 CI 契约流水线；同时消除仓库悬空文档与无用前端依赖，用统一字典序加锁根治管理员反馈回复与密码重置的跨事务死锁环，并确保 30 天模型检查清理不会误删当前生效配置版本的唯一能力证明。

**Blocked by:** None (can start immediately)

**Status:** ready-for-agent

- [x] Linux 环境下运行快速验证时实际执行工作区存储测试套件，`TestManifestCapacityIndependentOfSourceLimit` 与 `TestFreezeSurvivesRestartAndPermanentlyRejectsOpen` 均实际运行并通过；Windows 环境下快速验证保持通过且包含 Linux 存储测试编译检查
- [x] CI 工作流精确忽略说明类文档目录，仅修改题包目录下的 Markdown 文件也会触发验证流水线
- [x] 移除未使用的前端动画依赖并通过类型检查、Lint 与构建；补齐风险优先实施说明文档，消除协作规范中的悬空链接
- [x] 管理员回复反馈与用户/管理员重置密码同时涉及同一对用户时，按统一的用户 ID 顺序获取资源所有者锁，消除循环等待死锁
- [x] 时钟推进超过 30 天并执行模型检查过期清理后，未修改配置版本的模型仍可通过有效能力校验；一旦连接或模型配置版本递增，旧证明不再被沿用

## Comments

- Windows 交叉编译通过；同一 Linux 测试二进制在 WSL Ubuntu 实跑 workspace 全包通过，含 manifest 容量与冻结后重启两例。
- 专项 Java 单测 11/11 通过。一次性 PostgreSQL 17 上实跑保留策略 IT：推进 31 天，最新证明保留，清理复用记录后仍有效；配置换版后旧记录可清理。
- Windows quick 使用 CI 的 180 秒上限，64.11 秒通过；默认 60 秒门限超时。前端 375 项通过，类型检查、Lint 和构建通过。
- 依 brief-01，本次未运行重型浏览器黄金链路，故最后一项未勾选。
