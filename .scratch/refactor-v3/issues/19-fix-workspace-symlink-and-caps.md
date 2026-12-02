# 19: 修复 Go 工作区中间符号链接逃逸、目录上限、动态配置与 CAS 绕过

**What to fix:** 修复 `workspace/manager.go` 仅对末级路径 `Lstat` 导致工作区内中间符号链接可绕过 `editableRoots` 读写 `pom.xml`/`.git/` 的安全漏洞；补齐 O(1) 目录数量上限、`expectedRev == 0` CAS 拦截、动态 `editableRoots`/`runtime` 生效；补齐符号链接逃逸、并发 CAS 与容量上限确定性测试。

**Blocked by:** 04

**Status:** ready-for-agent

**Source:** Spec review of ticket 04

## Acceptance Criteria
- [ ] 对读写删路径逐级校验目录分量（含 `DELETE`），阻断任意工作区内中间符号链接绕过 `editableRoots` 读写 `pom.xml` 或 `.git/`；`isForbiddenRel` 同时拦 `/.git` 结尾路径
- [ ] 实现并维护 O(1) 目录数量上限（与文件数、总字节数一致），超限时明确报错
- [ ] 写文件/批量编辑不再对 `expectedRev == 0` 静默跳过 CAS（或由显式标志区分初始化），避免缺省 `0` 绕过乐观锁
- [ ] `ReadCandidateSources`、`getOrLoadState` 与容器资源限额从 `problem.json` 动态读取 `editableRoots` 与 `runtime`，不再硬编码 `src/main/java/` 与固定 CPU/内存/PIDs
- [ ] 补齐 Go 单元测试：`os.Symlink` 逃逸失败（含中间目录）、多 goroutine 相同 `expected_revision` 并发保存仅一方成功、文件数/目录数/总字节数 O(1) 上限触发
- [ ] `go test -race ./...` 与 `go vet ./...` 通过

## References
- `backend/sandbox/internal/workspace/{manager.go,manager_test.go}`
- `backend/sandbox/internal/runner/docker_pool.go:310,323-325,380,400-402`
- 不变量 #1、#2、#6、#8（`.scratch/refactor-v3/spec.md`）

## Comments
