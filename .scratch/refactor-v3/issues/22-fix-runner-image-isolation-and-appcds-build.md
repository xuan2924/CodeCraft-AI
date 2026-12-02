# 22: 修复共享 Runner 镜像泄露隐藏测试、Dockerfile 构建失败与 AppCDS 失效

**What to fix:** 彻底分离隐藏题库与开发容器镜像（禁止将 `problems/` 打入开发容器可访问的共享镜像，仅对离线热测容器以只读卷挂载 `/opt/problems`）；修复 `runner/Dockerfile:16` 在真实 Docker 中构建失败（`node scripts/build-runner.mjs` 退出码 1）及 `apt-get install maven` 拉入 `openjdk-11` 问题；修复 `HotTestDaemon` 将临时 `outDir` 前置到 `-cp` 首位导致 AppCDS 静默失效的问题，并补齐真实 Docker L2 隔离与性能验证。

**Blocked by:** 05, 06

**Status:** done

**Source:** Standards & Spec review + Real Docker build verification of tickets 05, 06

## Acceptance Criteria
- [x] 移除 `runner/Dockerfile:13` 的 `COPY problems /opt/problems`（或拆分为无题库开发镜像与只读挂载题库的离线热测容器），验证开发容器内完全看不到隐藏测试、`reference/` 与 `CHALLENGE.md`
- [x] 修复 `runner/Dockerfile`：`node scripts/build-runner.mjs` 在真实 Docker 下构建成功（不拉入冲突 JDK 11，打包 JAR 供 `-Xshare:dump` 使用，不再吞掉构建日志）
- [x] 修复 `HotTestDaemon.java:227-229` 的子 JVM `-cp` 顺序，使 AppCDS 共享归档前缀与 dump 阶段一致（`junit.jar` + runner JAR 在前，临时 `outDir` 在后），并用 `-Xlog:cds` 验证归档真实命中
- [x] 在真实 Docker 中执行并记录 L2 回归证据：`while(true)` 超时被杀、`System.exit(0)`、泄漏非守护线程三种用例后下一次测试正常通过，记录真实单测 P50/P95 耗时（目标 ≤ 250ms）

## References
- `runner/Dockerfile:5-29`
- `runner/HotTestDaemon.java:227-229`
- `backend/sandbox/internal/runner/docker_pool.go:388,406-410`
- 不变量 #1、#6（`.scratch/refactor-v3/spec.md`）

## Comments

### Verification Summary (2026-12-02)

#### 1. Unit Tests (Go)
- `go vet ./...` (`backend/sandbox`): PASS
- `go test -count=1 ./...` (`backend/sandbox`): PASS (`internal/runner`: `TestBuildTestContainerSpec_MountsProblemsReadOnlyOffline`, `TestBuildTestContainerSpec_RejectsMissingProblemsDir`, `TestBuildDevContainerSpec_NeverMountsProblems`; plus `internal/server`, `internal/workspace`)
- Note: `go test -race ./...` on this Windows host exits `0xc0000139` across all packages due to host MinGW GCC 8.1.0 runtime DLL mismatch with Go 1.26 race runtime (pre-existing environment issue).

#### 2. Real Docker 29.4.0 Verification
- **Image build (`node scripts/build-runner.mjs`)**: PASS (exit 0). Switched base image to `maven:3.9.15-eclipse-temurin-21` (eliminates `apt-get install maven` pulling `openjdk-11`), removed `COPY problems /opt/problems` and `/opt/problems` creation, packaged `/opt/runner/runner.jar` for `-Xshare:dump` (producing 17M `/opt/runner/junit-appcds.jsa`), removed `> /dev/null` log suppression, and cleared base `ENTRYPOINT []` + set `MAVEN_CONFIG=/cache/m2` for non-root `runner` (uid 10001).
- **Dev container isolation**:
  - `ls /opt/problems` -> `ls: cannot access '/opt/problems': No such file or directory` (`exit 2`)
  - `find / -maxdepth 4 \( -name "CHALLENGE.md" -o -name "problems" -o -name "reference" \)` -> empty
  - `java -version` = Temurin 21.0.11, `mvn -version` = Maven 3.9.15 on JDK 21, `dpkg -l "*openjdk*"` -> no packages found
- **Hot-test container read-only mount**:
  - Mounted `-v <repo>/problems:/opt/problems:ro` with `--network none --cap-drop ALL --security-opt no-new-privileges:true`
  - `touch /opt/problems/.ro-test` -> `Read-only file system`
- **AppCDS real hit (`-Xlog:cds=info -Xlog:class+load=info`)**:
  - `HotTestDaemon.buildChildClasspath(outDir)` verified to output `/opt/runner/junit-platform-console-standalone.jar:/opt/runner/runner.jar:<outDir>`
  - Child JVM opened `/opt/runner/junit-appcds.jsa`, `CDS heap data relocation delta = 0 bytes`, `full module graph: enabled`, **817/819** `org.junit.*` classes and **3/3** `JunitForkRunner` classes loaded from `shared objects file` (0 mismatch warnings).
- **L2 isolation regression over live `HotTestDaemon` Unix socket (`cart-total`, `BASE`)**:
  - `while(true)` (timeout=5s) -> `TIMEOUT` in 5429ms (child JVM killed) -> next run `PASSED` (8/8)
  - `System.exit(0)` -> `ERROR` (`Child test JVM exited unexpectedly (code=0)`) -> next run `PASSED` (8/8)
  - Leaked non-daemon thread (`Thread.sleep(60_000)`) -> `PASSED` without hanging (1281ms) -> next run `PASSED` (8/8)
- **Real Docker latency benchmark (`N=20` consecutive hot runs over live `HotTestDaemon` Unix socket, `--network none --memory 768m --pids-limit 128`, WSL2 Docker Desktop)**:
  - Child JVM JUnit 5 execution (`testMs`, AppCDS enabled): **min=182ms, P50=196ms, P95=209ms, max=226ms** (meets `<= 250ms` target; ~3x faster than `-Xshare:off` baseline 541–876ms)
  - In-process warm `javac` (`compileMs`): **min=51ms, P50=78ms, P95=105ms, max=120ms**
  - End-to-end socket wall time (`wallMs`): **min=271ms, P50=305ms, P95=346ms, max=353ms** (under `--cpus 1` sharing CPU with the in-container Java test client: `testMs` P50=459ms/P95=687ms, `wallMs` P50=626ms/P95=1014ms)
