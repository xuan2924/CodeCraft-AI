# 05: Go 执行 active ∪ uncertain 容量核算、工作区级故障隔离与重启重建

**What to build:** Go 执行沙箱将“已知归属、影响面有界的单次执行未知副作用”（如 `container_create_unconfirmed`、`container_start_unconfirmed`、特定容器或专属测试副本清理失败）从全局节点锁死（`blocked = true`）降级为**单风险槽占用 + 所属工作区隔离**：该异常执行持续占用 1 个容量槽（节点已用容量 = `|active ∪ uncertain|`）并拒绝其所属工作区的新执行与冻结完成，但剩余槽位继续正常服务其他工作区；对于无容器 ID 的 `NotFound`（`container_create_unconfirmed`）永不自动解锁，直到迟到容器出现并按原身份标签强制回收；当发生卷身份不匹配、注册表损坏、无主容器/网络或注册表落盘失败时，仍严格执行整节点停收（`blocked = true`），且 Go 进程重启后能从磁盘与 Docker 状态精确重建风险槽占用。

**Blocked by:** 04: 测试首派直读 NodeStatus.hostEpoch 免物理盘点与 Go 单 ID 独立恢复

**Status:** ready-for-agent

- [x] 在 4 槽位配置下，工作区 A 发生 1 次 `container_create_unconfirmed`（无容器 ID 且按名称查询暂不存在）时，工作区 A 后续新测试请求被拒绝，但工作区 B、C、D 仍能正常使用剩余 3 个槽位运行测试并完成清理
- [x] 无容器 ID 的 `container_create_unconfirmed` 不会因一次或多次 `ContainerInspect` 返回 `NotFound` 而自动释放槽位；若迟到容器随后在 Docker 中出现，盘点/恢复逻辑按 `codecraft.execution.id` 标签认领、终止并移除容器及副本后，该风险槽与工作区隔离才被释放；若一直不出现，则保留 1 槽占用与可诊断的隔离原因
- [x] Go 沙箱进程重启后，`inventory()` 从持久化记录与 Docker 容器列表重建 `uncertain` 风险槽与工作区锁，重启前后占用的风险槽数量与被隔离的工作区集合保持严格一致
- [x] 当出现卷身份不匹配、注册表文件损坏、存在无法对应到已知注册记录的野生容器/网络、或本地注册表写入失败时，节点立即进入全局 `blocked` 状态，新执行准入次数为 0

## Comments

- 使用带标签的 Engine 替身与临时持久注册表：重复 NotFound、重启后占 1 槽并锁定原工作区，迟到容器出现后核验、删除并完成副本清理才释放。另测同 ID 的 active/uncertain 不重复占槽、其余三槽可用。
- Go 交叉编译 Linux 测试二进制后在 WSL Ubuntu 实跑 count=1：execution 顶层 46 通过 / 18 跳过，workspace 72 通过 / 1 跳过。未宣称实跑真实 Docker 故障注入。
