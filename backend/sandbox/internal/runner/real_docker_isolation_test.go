package runner

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"codecraft.local/sandbox/internal/workspace"
	"github.com/docker/docker/api/types/network"
)

func TestRealDockerDevContainerGitIsolationAndInternalNetwork(t *testing.T) {
	if os.Getenv("CODECRAFT_REAL_DOCKER_TEST") != "1" {
		t.Skip("set CODECRAFT_REAL_DOCKER_TEST=1 to run real Docker isolation verification")
	}

	problemsDir := filepath.Join("..", "..", "..", "..", "problems")
	if _, err := os.Stat(filepath.Join(problemsDir, "cart-total", "problem.json")); err != nil {
		t.Fatalf("problems dir not found at %q: %v", problemsDir, err)
	}

	dataDir, err := os.MkdirTemp("", "cc24-")
	if err != nil {
		t.Fatalf("MkdirTemp: %v", err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dataDir) })
	mgr, err := workspace.NewManager(dataDir, problemsDir)
	if err != nil {
		t.Fatalf("NewManager: %v", err)
	}
	defer mgr.Close()

	const exerciseID = "ex24"
	if _, err := mgr.Create(context.Background(), exerciseID, "cart-total"); err != nil {
		t.Fatalf("Create workspace: %v", err)
	}
	wsDir, err := mgr.WorkspaceDir(exerciseID)
	if err != nil {
		t.Fatalf("WorkspaceDir: %v", err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	pool, err := NewDockerPool(ctx, Config{
		DataDir:         dataDir,
		ProblemsDir:     problemsDir,
		RunnerImage:     "codecraft-runner:latest",
		DevImage:        "codecraft-runner:latest",
		InternalNetwork: "codecraft_sandbox_internal",
		JavaInternalURL: "http://127.0.0.1:8080",
		RpcKey:          "real-docker-test-key",
		ContainerUser:   os.Getenv("SANDBOX_CONTAINER_USER"),
	})
	if err != nil {
		t.Fatalf("NewDockerPool: %v", err)
	}
	defer pool.Close(context.Background())

	netInfo, err := pool.cli.NetworkInspect(ctx, "codecraft_sandbox_internal", network.InspectOptions{})
	if err != nil {
		t.Fatalf("NetworkInspect codecraft_sandbox_internal: %v", err)
	}
	if !netInfo.Internal {
		t.Fatalf("expected codecraft_sandbox_internal Internal=true, got false")
	}

	// 1. Verify /workspace is mounted and /workspace/.git does NOT exist inside the real container
	var outBuf, errBuf strings.Builder
	res, err := pool.RunCommand(ctx, exerciseID, "cart-total", wsDir, "ls -la /workspace/pom.xml && ls -la /workspace/.git", "", "", func(ch string, data []byte) {
		if ch == "stdout" {
			outBuf.Write(data)
		} else {
			errBuf.Write(data)
		}
	})
	if err != nil {
		t.Fatalf("RunCommand git check: %v", err)
	}
	if res.ExitCode == 0 {
		t.Fatalf("expected ls -la /workspace/.git to FAIL (exit != 0), got exit=0 stdout=%q stderr=%q", outBuf.String(), errBuf.String())
	}
	if !strings.Contains(outBuf.String(), "/workspace/pom.xml") {
		t.Fatalf("expected /workspace/pom.xml mounted, got stdout=%q stderr=%q", outBuf.String(), errBuf.String())
	}
	if !strings.Contains(errBuf.String(), "No such file or directory") {
		t.Fatalf("expected /workspace/.git missing error, got stderr=%q", errBuf.String())
	}
	t.Logf("Real Docker /workspace/.git check: exit=%d stdout=%q stderr=%q", res.ExitCode, strings.TrimSpace(outBuf.String()), strings.TrimSpace(errBuf.String()))

	// 2. Verify internal=true network blocks PG (5432), Redis (6379), Java control plane (8080), and external internet
	probeCmd := `
for target in \
  "postgres:5432" \
  "172.17.0.1:5432" \
  "host.docker.internal:5432" \
  "127.0.0.1:5432" \
  "redis:6379" \
  "172.17.0.1:6379" \
  "host.docker.internal:6379" \
  "127.0.0.1:6379" \
  "172.17.0.1:8080" \
  "host.docker.internal:8080" \
  "127.0.0.1:8080" \
  "1.1.1.1:443"; do
  if curl -sS --connect-timeout 2 "http://$target/" >/dev/null 2>&1; then
    echo "UNEXPECTED_REACHABLE:$target"
    exit 1
  fi
  echo "BLOCKED:$target"
done
`
	outBuf.Reset()
	errBuf.Reset()
	netRes, err := pool.RunCommand(ctx, exerciseID, "cart-total", wsDir, probeCmd, "", "", func(ch string, data []byte) {
		if ch == "stdout" {
			outBuf.Write(data)
		} else {
			errBuf.Write(data)
		}
	})
	if err != nil {
		t.Fatalf("RunCommand network probe: %v", err)
	}
	if netRes.ExitCode != 0 {
		t.Fatalf("network isolation probe failed (exit=%d): stdout=%q stderr=%q", netRes.ExitCode, outBuf.String(), errBuf.String())
	}
	if strings.Contains(outBuf.String(), "UNEXPECTED_REACHABLE") {
		t.Fatalf("dev container reached forbidden endpoint: %s", outBuf.String())
	}
	t.Logf("Real Docker internal network isolation probes:\n%s", strings.TrimSpace(outBuf.String()))
}
