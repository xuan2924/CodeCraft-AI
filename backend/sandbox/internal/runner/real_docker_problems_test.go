package runner

import (
	"context"
	"encoding/json"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

// TestRealDockerBaseChallengeAllProblems runs the reference solution for every problem
// and target through the production DockerPool.RunTest path. It closes the documented
// gap that only cart-total had a real-Docker regression.
func TestRealDockerBaseChallengeAllProblems(t *testing.T) {
	if os.Getenv("CODECRAFT_REAL_DOCKER_TEST") != "1" {
		t.Skip("set CODECRAFT_REAL_DOCKER_TEST=1 to run real Docker problem regression")
	}
	if runtime.GOOS == "windows" {
		t.Skip("Docker Desktop bind-mounted Unix sockets are not supported on Windows; run this test on Linux")
	}

	problemsDir := filepath.Join("..", "..", "..", "..", "problems")
	if _, err := os.Stat(problemsDir); err != nil {
		t.Fatalf("problems dir not found at %q: %v", problemsDir, err)
	}
	dataDir, err := os.MkdirTemp("", "cc-problems-")
	if err != nil {
		t.Fatalf("MkdirTemp: %v", err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dataDir) })

	pool, err := NewDockerPool(context.Background(), Config{
		DataDir:         dataDir,
		ProblemsDir:     problemsDir,
		RunnerImage:     "codecraft-runner:latest",
		InternalNetwork: "codecraft_sandbox_internal",
		RpcKey:          "real-docker-test-key",
		ContainerUser:   os.Getenv("SANDBOX_CONTAINER_USER"),
	})
	if err != nil {
		t.Fatalf("NewDockerPool: %v", err)
	}
	defer pool.Close(context.Background())

	problems := []string{"cart-total", "order-settlement-engine", "sliding-window-rate-limiter"}
	suites := []struct {
		dir    string
		target string
	}{
		{dir: "base", target: "BASE"},
		{dir: "challenge", target: "CHALLENGE"},
	}

	for _, problemID := range problems {
		problemID := problemID
		spec := loadProblemSpec(t, filepath.Join(problemsDir, problemID, "problem.json"))
		exerciseID := "real-" + problemID

		for _, suite := range suites {
			suite := suite
			t.Run(problemID+"/"+suite.dir, func(t *testing.T) {
				files := loadReferenceFiles(t, filepath.Join(problemsDir, problemID, "reference", suite.dir))
				if len(files) == 0 {
					t.Fatalf("no reference sources for %s/%s", problemID, suite.dir)
				}
				want := len(spec.Suites[suite.dir].Tests)
				if want == 0 {
					t.Fatalf("suite %s has no tests in problem.json", suite.dir)
				}

				ctx, cancel := context.WithTimeout(context.Background(), 120*time.Second)
				defer cancel()
				res, err := pool.RunTest(ctx, exerciseID, problemID, suite.target, 30, files)
				if err != nil {
					t.Fatalf("RunTest(%s, %s): %v", problemID, suite.target, err)
				}
				if res.State != "PASSED" || int(res.Passed) != want || res.Failed != 0 || res.Errors != 0 {
					t.Fatalf("unexpected result for %s/%s: state=%s passed=%d failed=%d errors=%d want=%d output=%s",
						problemID, suite.dir, res.State, res.Passed, res.Failed, res.Errors, want, res.Output)
				}
				t.Logf("%s/%s: passed=%d compileMs=%d testMs=%d", problemID, suite.dir, res.Passed, res.CompileMs, res.TestMs)
			})
		}
		pool.EvictExercise(context.Background(), exerciseID)
	}
}

type problemSpec struct {
	Suites map[string]struct {
		Tests []string `json:"tests"`
	} `json:"suites"`
}

func loadProblemSpec(t *testing.T, path string) problemSpec {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read problem spec %s: %v", path, err)
	}
	var spec problemSpec
	if err := json.Unmarshal(data, &spec); err != nil {
		t.Fatalf("decode problem spec %s: %v", path, err)
	}
	return spec
}

func loadReferenceFiles(t *testing.T, dir string) map[string][]byte {
	t.Helper()
	files := make(map[string][]byte)
	err := filepath.WalkDir(dir, func(path string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".java") {
			return nil
		}
		rel, err := filepath.Rel(dir, path)
		if err != nil {
			return err
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		files[filepath.ToSlash(rel)] = data
		return nil
	})
	if err != nil {
		t.Fatalf("walk reference dir %s: %v", dir, err)
	}
	return files
}
