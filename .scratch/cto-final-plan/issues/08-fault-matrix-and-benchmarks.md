# 08: 10 切点确定性故障注入矩阵与控制面/存储轻量基准

**What to build:** 构建可一键复现的确定性故障注入测试矩阵与轻量性能基准：不在随机时间盲杀进程，而是精确切在跨 PG、Go CAS、Docker 与模型调用的 10 个核心提交边界上验证恢复不变量；同时通过轻量对比实验实测“Go 延迟 3 秒下 `stop/end` 受理延迟解耦效果”、“首派测试免物理盘点（`1 → 0`）”以及“PG 17 表配额锁与 Go CAS manifest 随历史增长的读写开销”，并将实测结论同步更新至架构决策文档（`ADR-0006`）与验证证据台账。

**Blocked by:** 05: Go 执行 active ∪ uncertain 容量核算、工作区级故障隔离与重启重建, 07: Copilot 安全点让出与任务族入队序号公平调度

**Status:** ready-for-agent

- [x] 自动化测试覆盖全部 10 个确定性提交切点：① PG 意图落库前后崩溃 ② Go CAS rename 前后及回执丢失 ③ 关门（`CloseGate`）与迟到写竞争 ④ Docker `ContainerCreate` 未知与迟到出现 ⑤ Docker `ContainerStart` 未知与 `fenceStart` ⑥ 容器退出后清理失败 ⑦ 模型 `DISPATCHED` 后断流 ⑧ 旧 worker 租约过期后迟到写回 ⑨ 用户 `stop` 与测试自然完成同刻竞争 ⑩ 测试副本 `ENOSPC`
- [ ] 上述故障矩阵验证结果满足：重复提交数 = 0、假成功数 = 0、无主未登记资源数 = 0，且应保留的 `UNKNOWN` 风险槽与预算占用 100% 吻合
- [ ] 产出控制面与存储轻量基准数据：证明 Go 注入 3 秒延迟时 `stop/end` HTTP 受理延迟不受叠加（`< 1s`），健康首派 `RefreshEvidence` 次数从 1 降为 0，并给出 PG 配额锁 `EXPLAIN (ANALYZE, BUFFERS)` 与 Go manifest 随回执历史增长的实测解释
- [x] 同步更新 `ADR-0006`（将“O(1) 准入”修正为“低水位轻操作免 Go 扫盘，PG 持配额锁汇总表项”）及 `docs/verification-evidence-ledger.md`（标注真实运行环境、提交 SHA 与分母）

## Comments

- 十个切点均映射至具名用例；本轮 Java 15/15（含 PG17），WSL execution、workspace 分别 46、73 项顶层 PASS。真实容器 Start/stop 竞态子用例未重跑，不将代码覆盖冒充本轮全矩阵零错误，第二项保留未勾选。
- end/stop 服务入口 <200 ms，未测真实 HTTP 全链路，第三项保留未勾选。PG17 配额锁与 17 分支汇总 EXPLAIN、manifest 三档历史规模实测见证据台账。
