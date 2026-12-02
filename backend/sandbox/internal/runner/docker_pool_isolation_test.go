package runner

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/docker/docker/api/types/mount"
)

func TestBuildTestContainerSpec_MountsProblemsReadOnlyOffline(t *testing.T) {
	problemsDir := t.TempDir()
	sockDir := t.TempDir()

	p := &DockerPool{
		cfg: Config{
			ProblemsDir: problemsDir,
			RunnerImage: "codecraft-runner:test",
		},
	}

	ccfg, hcfg, err := p.buildTestContainerSpec("ex-1", sockDir)
	if err != nil {
		t.Fatalf("buildTestContainerSpec returned error: %v", err)
	}
	if ccfg.Image != "codecraft-runner:test" {
		t.Fatalf("expected runner image codecraft-runner:test, got %q", ccfg.Image)
	}
	if string(hcfg.NetworkMode) != "none" {
		t.Fatalf("expected offline hot-test container (NetworkMode=none), got %q", hcfg.NetworkMode)
	}

	wantProblems, err := filepath.Abs(problemsDir)
	if err != nil {
		t.Fatalf("abs problemsDir: %v", err)
	}

	var foundProblems, foundSock bool
	for _, m := range hcfg.Mounts {
		switch m.Target {
		case "/opt/problems":
			foundProblems = true
			if m.Type != mount.TypeBind {
				t.Errorf("expected bind mount for /opt/problems, got %q", m.Type)
			}
			if m.Source != wantProblems {
				t.Errorf("expected /opt/problems source %q, got %q", wantProblems, m.Source)
			}
			if !m.ReadOnly {
				t.Errorf("expected /opt/problems mount to be ReadOnly=true")
			}
		case "/run/codecraft":
			foundSock = true
			if m.ReadOnly {
				t.Errorf("expected /run/codecraft mount to be writable")
			}
		case "/workspace":
			t.Errorf("hot-test container must NOT mount candidate /workspace")
		}
	}
	if !foundProblems {
		t.Fatalf("expected hot-test container to mount /opt/problems read-only, mounts=%+v", hcfg.Mounts)
	}
	if !foundSock {
		t.Fatalf("expected hot-test container to mount /run/codecraft, mounts=%+v", hcfg.Mounts)
	}
}

func TestBuildTestContainerSpec_RejectsMissingProblemsDir(t *testing.T) {
	sockDir := t.TempDir()
	missingDir := filepath.Join(t.TempDir(), "does-not-exist")

	for _, tc := range []struct {
		name string
		dir  string
	}{
		{name: "empty", dir: ""},
		{name: "nonexistent", dir: missingDir},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p := &DockerPool{
				cfg: Config{
					ProblemsDir: tc.dir,
					RunnerImage: "codecraft-runner:test",
				},
			}
			if _, _, err := p.buildTestContainerSpec("ex-1", sockDir); err == nil {
				t.Fatalf("expected error for ProblemsDir=%q, got nil", tc.dir)
			}
		})
	}
}

func TestBuildDevContainerSpec_NeverMountsProblems(t *testing.T) {
	problemsDir := t.TempDir()
	wsDir := t.TempDir()
	cacheDir := t.TempDir()
	sockDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(problemsDir, "CHALLENGE.md"), []byte("secret"), 0o600); err != nil {
		t.Fatalf("write fixture: %v", err)
	}

	p := &DockerPool{
		cfg: Config{
			ProblemsDir:     problemsDir,
			RunnerImage:     "codecraft-runner:test",
			DevImage:        "codecraft-dev:test",
			InternalNetwork: "codecraft_sandbox_internal",
		},
	}

	ccfg, hcfg := p.buildDevContainerSpec("ex-1", wsDir, cacheDir, sockDir)
	if ccfg.Image != "codecraft-dev:test" {
		t.Fatalf("expected dev image codecraft-dev:test, got %q", ccfg.Image)
	}
	if string(hcfg.NetworkMode) != "codecraft_sandbox_internal" {
		t.Fatalf("expected internal network, got %q", hcfg.NetworkMode)
	}

	absProblems, _ := filepath.Abs(problemsDir)
	targets := make(map[string]bool)
	for _, m := range hcfg.Mounts {
		targets[m.Target] = true
		if m.Target == "/opt/problems" || m.Source == problemsDir || m.Source == absProblems {
			t.Fatalf("dev container must NEVER mount problems dir: %+v", m)
		}
	}
	for _, want := range []string{"/workspace", "/cache", "/run/codecraft"} {
		if !targets[want] {
			t.Errorf("expected dev container mount target %q, got %+v", want, hcfg.Mounts)
		}
	}
	if len(hcfg.Mounts) != 3 {
		t.Errorf("expected exactly 3 dev mounts (/workspace, /cache, /run/codecraft), got %d: %+v", len(hcfg.Mounts), hcfg.Mounts)
	}
}
