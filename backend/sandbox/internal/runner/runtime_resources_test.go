package runner

import (
	"os"
	"path/filepath"
	"testing"

	"codecraft.local/sandbox/internal/workspace"
)

func TestDynamicRuntimeContainerResourcesFromProblemJSON(t *testing.T) {
	problemsDir := t.TempDir()
	writeProblem := func(id, rawJSON string) {
		t.Helper()
		dir := filepath.Join(problemsDir, id)
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "problem.json"), []byte(rawJSON), 0o644); err != nil {
			t.Fatal(err)
		}
	}

	writeProblem("heavy-prob", `{"id":"heavy-prob","runtime":{"cpus":2,"memoryMiB":1536,"pids":320,"timeoutSeconds":45}}`)
	writeProblem("fractional-cpu", `{"id":"fractional-cpu","runtime":{"cpus":0.5,"memoryMiB":512,"pids":64}}`)
	writeProblem("minimal-prob", `{"id":"minimal-prob","runtime":{"timeoutSeconds":20}}`)

	wsMgr, err := workspace.NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer wsMgr.Close()

	pool := &DockerPool{
		cfg: Config{
			ProblemsDir: problemsDir,
			RunnerImage: "codecraft-runner:test",
			DevImage:    "codecraft-dev:test",
			LookupRuntime: func(problemID string) (RuntimeLimits, bool) {
				spec, ok := wsMgr.Problem(problemID)
				if !ok {
					return RuntimeLimits{}, false
				}
				return RuntimeLimits{
					CPUs:      spec.Runtime.CPUs,
					MemoryMiB: int64(spec.Runtime.MemoryMiB),
					PIDs:      int64(spec.Runtime.PIDs),
				}, true
			},
		},
	}

	// 1. Custom problem.json runtime applies to both test and dev container specs
	_, testHost, err := pool.buildTestContainerSpecForProblem("ex-1", "heavy-prob", t.TempDir())
	if err != nil {
		t.Fatalf("buildTestContainerSpecForProblem failed: %v", err)
	}
	_, devHost := pool.buildDevContainerSpecForProblem("ex-1", "heavy-prob", t.TempDir(), t.TempDir(), t.TempDir())
	for kind, res := range map[string]int64{"test": testHost.Memory, "dev": devHost.Memory} {
		if res != 1536*1024*1024 {
			t.Fatalf("%s Memory: want %d, got %d", kind, int64(1536*1024*1024), res)
		}
	}
	if testHost.NanoCPUs != 2_000_000_000 || testHost.PidsLimit == nil || *testHost.PidsLimit != 320 {
		t.Fatalf("test spec resources mismatch: %+v", testHost.Resources)
	}
	if devHost.NanoCPUs != 2_000_000_000 || devHost.PidsLimit == nil || *devHost.PidsLimit != 320 {
		t.Fatalf("dev spec resources mismatch: %+v", devHost.Resources)
	}

	// 2. Fractional CPU & smaller memory/pids honored
	frac := pool.containerResources("fractional-cpu", "test")
	if frac.NanoCPUs != 500_000_000 || frac.Memory != 512*1024*1024 || frac.PidsLimit == nil || *frac.PidsLimit != 64 {
		t.Fatalf("unexpected fractional runtime resources: %+v", frac)
	}

	// 3. Omitted runtime fields or unknown problem fall back to safe per-kind defaults
	for _, pid := range []string{"minimal-prob", "unknown-problem"} {
		testDef := pool.containerResources(pid, "test")
		if testDef.NanoCPUs != 1_000_000_000 || testDef.Memory != 768*1024*1024 || testDef.PidsLimit == nil || *testDef.PidsLimit != 128 {
			t.Fatalf("%s test default mismatch: %+v", pid, testDef)
		}
		devDef := pool.containerResources(pid, "dev")
		if devDef.NanoCPUs != 1_000_000_000 || devDef.Memory != 1024*1024*1024 || devDef.PidsLimit == nil || *devDef.PidsLimit != 256 {
			t.Fatalf("%s dev default mismatch: %+v", pid, devDef)
		}
	}
}
