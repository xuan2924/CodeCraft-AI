# 04: 测试首派直读 NodeStatus.hostEpoch 免物理盘点与 Go 单 ID 独立恢复

**What to build:** 测试任务在首次派发时，Java 协调器直接从工作区已绑定节点的有效 `NodeStatus` 快照中获取 `(storageId, hostEpoch)`，不再为了拿一个代次号而调用触发 Go 沙箱物理扫盘与孤儿检查的 `ListExecutions` 接口；Go `StartTest` 依然在登记前严格校验 `hostEpoch`，拒绝过时代次；同时在 Go 执行 `Runner` 中引入未确认副作用的风险槽只读投影，并解耦恢复入口在任意任务运行中（`running == true`）时直接退出的全局限制，允许按 `executionId` 对其他已完成或待清理的任务独立执行恢复。

**Blocked by:** 03: 控制面防饥饿（end/stop 纯异步化、CLI 代理并发闸门、Outbox 暂缓分账）

**Status:** ready-for-agent

- [x] 健康节点上首次派发测试任务时，触发 Go 完整执行盘点（`ListExecutions / RefreshEvidence`）的次数为 0；完整盘点仅在节点启动初始化与已派发任务失联找不到记录需要二次确认时触发
- [x] 当 Go 节点重启导致 `hostEpoch` 换代时，携带旧 `hostEpoch` 的首派请求在 Go 登记前被拒绝（启动次数为 0），Java 刷新节点状态后可按规程收敛
- [x] Go `Runner` 新增只读风险槽投影（记录 `executionId`、`workspaceId`、阻断原因与关联容器标识），在不破坏现有准入安全性的前提下暴露每个未决异常的归属信息
- [x] 当节点上某一个工作区的测试容器正在运行（`active` 非空）时，针对另一个不同 `executionId` 的恢复与副本清理请求不再被静默跳过，能够独立完成状态收敛与副本释放

## Comments

- Java 定向 15/15，首派测试与命令均断言 0 次 inventoryFor。
- Linux 测试二进制用 Go 1.26.5 交叉编译，在 WSL Ubuntu 实跑 internal/execution（count=1）：顶层 44 通过、18 跳过。含旧 hostEpoch 登记前拒绝、A 清理挂起时 B 独立恢复。没有运行真实 Docker 集成。
- 风险槽是只读诊断投影；本票未放宽全局阻断。
