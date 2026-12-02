package workspace

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func TestRunGitHonorsCanceledContext(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()

	_, err := runGit(ctx, t.TempDir(), t.TempDir(), "status")
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled from runGit, got %v", err)
	}
}

func TestHistoryHonorsCanceledContext(t *testing.T) {
	problemsDir := setupTestProblems(t)
	mgr, err := NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := mgr.Create(context.Background(), "ex-ctx", "cart-total"); err != nil {
		t.Fatal(err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, _, _, err := mgr.History(ctx, "ex-ctx", 10, ""); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected History to propagate context.Canceled, got %v", err)
	}
}

func TestEnqueuedCommitContinuesAfterCallerContextCanceled(t *testing.T) {
	wsDir := t.TempDir()
	gitDir := filepath.Join(t.TempDir(), "outlive.git")
	if err := initGitRepo(context.Background(), gitDir, wsDir); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(wsDir, "A.java"), []byte("class A {}\n"), 0o640); err != nil {
		t.Fatal(err)
	}

	g := NewGitWorker()
	defer g.Close()

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	g.EnqueueCommit(ctx, "ex-outlive", gitDir, wsDir, "outlive commit")
	if err := g.Flush(context.Background(), "ex-outlive"); err != nil {
		t.Fatalf("Flush failed: %v", err)
	}

	log, err := runGit(context.Background(), gitDir, wsDir, "log", "-1", "--pretty=%s")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(log, "outlive commit") {
		t.Fatalf("expected queued commit to survive caller cancellation, log=%q", log)
	}
}

func TestGitWorkerFlushDropCloseConcurrentDoesNotPanic(t *testing.T) {
	wsDir := t.TempDir()
	gitDir := filepath.Join(t.TempDir(), "race.git")
	if err := initGitRepo(context.Background(), gitDir, wsDir); err != nil {
		t.Fatal(err)
	}

	g := NewGitWorker()
	ctx := context.Background()
	var wg sync.WaitGroup
	for i := 0; i < 32; i++ {
		wg.Add(3)
		go func() {
			defer wg.Done()
			g.EnqueueCommit(ctx, "ex-race", gitDir, wsDir, "race")
		}()
		go func() {
			defer wg.Done()
			_ = g.Flush(ctx, "ex-race")
		}()
		go func() {
			defer wg.Done()
			_ = g.Drop(ctx, "ex-race")
		}()
	}
	wg.Wait()
	g.Close()
}

func TestReadFileWrapsNotFoundCause(t *testing.T) {
	problemsDir := setupTestProblems(t)
	mgr, err := NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := mgr.Create(context.Background(), "ex-wrap", "cart-total"); err != nil {
		t.Fatal(err)
	}
	wsDir, err := mgr.WorkspaceDir("ex-wrap")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(wsDir, "pom.xml")); err != nil {
		t.Fatal(err)
	}

	_, _, _, err = mgr.ReadFile(context.Background(), "ex-wrap", "pom.xml")
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound, got %v", err)
	}
	if !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected wrapped os.ErrNotExist cause, got %v", err)
	}
}

func TestSyncExternalChangesSkipsSymlinkedDirectories(t *testing.T) {
	problemsDir := setupTestProblems(t)
	mgr, err := NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := mgr.Create(context.Background(), "ex-scan-link", "cart-total"); err != nil {
		t.Fatal(err)
	}
	wsDir, err := mgr.WorkspaceDir("ex-scan-link")
	if err != nil {
		t.Fatal(err)
	}

	outsideDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(outsideDir, "secret.java"), []byte("class Secret {}\n"), 0o640); err != nil {
		t.Fatal(err)
	}
	createDirLinkForTest(t, outsideDir, filepath.Join(wsDir, "src", "main", "java", "escape"))

	added := filepath.Join(wsDir, "src", "main", "java", "interview", "Added.java")
	if err := os.WriteFile(added, []byte("package interview;\nclass Added {}\n"), 0o640); err != nil {
		t.Fatal(err)
	}

	_, changed, err := mgr.SyncExternalChanges(context.Background(), "ex-scan-link", "terminal")
	if err != nil {
		t.Fatalf("SyncExternalChanges failed: %v", err)
	}
	if len(changed) != 1 || changed[0] != "src/main/java/interview/Added.java" {
		t.Fatalf("expected only Added.java to change, got %v", changed)
	}

	snap, err := mgr.GetSnapshot(context.Background(), "ex-scan-link")
	if err != nil {
		t.Fatal(err)
	}
	for _, p := range snap.Paths {
		if p == "src/main/java/escape/secret.java" {
			t.Fatalf("scan followed a symlinked directory and leaked external file: %v", snap.Paths)
		}
	}
}
