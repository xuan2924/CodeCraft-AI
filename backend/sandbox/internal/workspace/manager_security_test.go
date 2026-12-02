package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
)

func createDirLinkForTest(t *testing.T, targetRelOrAbs, linkPath string) {
	t.Helper()
	if err := os.Symlink(targetRelOrAbs, linkPath); err == nil {
		return
	} else if runtime.GOOS != "windows" {
		t.Fatalf("os.Symlink(%q, %q) failed: %v", targetRelOrAbs, linkPath, err)
	}
	// On unprivileged Windows, NTFS directory junctions work without elevation
	// and expose the same intermediate-directory escape surface.
	absTarget := targetRelOrAbs
	if !filepath.IsAbs(absTarget) {
		absTarget = filepath.Clean(filepath.Join(filepath.Dir(linkPath), targetRelOrAbs))
	}
	out, err := exec.Command("cmd", "/c", "mklink", "/J", linkPath, absTarget).CombinedOutput()
	if err != nil {
		t.Fatalf("mklink /J %q -> %q failed: %v (%s)", linkPath, absTarget, err, string(out))
	}
}

func TestForbiddenGitSuffixPathsBlocked(t *testing.T) {
	problemsDir := setupTestProblems(t)
	mgr, err := NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := mgr.Create(context.Background(), "ex-git", "cart-total"); err != nil {
		t.Fatal(err)
	}

	forbidden := []string{
		".git",
		".git/config",
		"src/main/java/.git",
		"src/main/java/sub/.git",
		"src/main/java/sub/.git/HEAD",
	}
	for _, p := range forbidden {
		if _, _, _, err := mgr.ReadFile(context.Background(), "ex-git", p); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("ReadFile(%q): expected ErrInvalidPath, got %v", p, err)
		}
		if _, _, err := mgr.ApplyBatch(context.Background(), "ex-git", 1, 1, "bad git", []FileChange{
			{Path: p, Kind: "CREATE", Content: "x"},
		}); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("ApplyBatch CREATE(%q): expected ErrInvalidPath, got %v", p, err)
		}
		if _, _, err := mgr.ApplyBatch(context.Background(), "ex-git", 1, 1, "bad git del", []FileChange{
			{Path: p, Kind: "DELETE"},
		}); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("ApplyBatch DELETE(%q): expected ErrInvalidPath, got %v", p, err)
		}
	}

	// .gitignore inside editable roots must still be allowed (not falsely blocked as .git)
	snap, changed, err := mgr.ApplyBatch(context.Background(), "ex-git", 1, 1, "allow gitignore", []FileChange{
		{Path: "src/main/java/.gitignore", Kind: "CREATE", Content: "*.tmp\n"},
	})
	if err != nil || !changed || snap.Revision != 2 {
		t.Fatalf("expected .gitignore allowed, got snap=%+v changed=%v err=%v", snap, changed, err)
	}
}

func TestIntermediateSymlinkEscapeBlockedOnReadWriteDelete(t *testing.T) {
	problemsDir := setupTestProblems(t)
	mgr, err := NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := mgr.Create(context.Background(), "ex-sym", "cart-total"); err != nil {
		t.Fatal(err)
	}
	wsDir, err := mgr.WorkspaceDir("ex-sym")
	if err != nil {
		t.Fatal(err)
	}

	// Create an intermediate symlink inside editable root pointing back to workspace root.
	escapeLink := filepath.Join(wsDir, "src", "main", "java", "escape")
	createDirLinkForTest(t, "../../..", escapeLink)

	// 1. Read through intermediate symlink to pom.xml or .git/config must fail with ErrInvalidPath.
	for _, p := range []string{"src/main/java/escape/pom.xml", "src/main/java/escape/.git/config"} {
		if _, _, _, err := mgr.ReadFile(context.Background(), "ex-sym", p); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("ReadFile(%q): expected ErrInvalidPath, got %v", p, err)
		}
	}

	// 2. Write through intermediate symlink to pom.xml must fail with ErrInvalidPath and leave pom.xml intact.
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-sym", 1, 1, "tamper via symlink", []FileChange{
		{Path: "src/main/java/escape/pom.xml", Kind: "UPDATE", Content: "<pwned/>"},
	}); !errors.Is(err, ErrInvalidPath) {
		t.Fatalf("ApplyBatch UPDATE via intermediate symlink: expected ErrInvalidPath, got %v", err)
	}
	pomAfterWrite, err := os.ReadFile(filepath.Join(wsDir, "pom.xml"))
	if err != nil || string(pomAfterWrite) != "<project/>" {
		t.Fatalf("pom.xml was modified through symlink: %q (err=%v)", string(pomAfterWrite), err)
	}

	// 3. Create a new file in a subdir through intermediate symlink must fail with ErrInvalidPath.
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-sym", 1, 1, "create via symlink", []FileChange{
		{Path: "src/main/java/escape/evil/Hack.java", Kind: "CREATE", Content: "evil"},
	}); !errors.Is(err, ErrInvalidPath) {
		t.Fatalf("ApplyBatch CREATE via intermediate symlink: expected ErrInvalidPath, got %v", err)
	}
	if _, err := os.Stat(filepath.Join(wsDir, "evil", "Hack.java")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("evil/Hack.java should not have been created through symlink")
	}

	// 4. DELETE through intermediate symlink must fail with ErrInvalidPath and leave pom.xml intact.
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-sym", 1, 1, "delete via symlink", []FileChange{
		{Path: "src/main/java/escape/pom.xml", Kind: "DELETE"},
	}); !errors.Is(err, ErrInvalidPath) {
		t.Fatalf("ApplyBatch DELETE via intermediate symlink: expected ErrInvalidPath, got %v", err)
	}
	if _, err := os.Stat(filepath.Join(wsDir, "pom.xml")); err != nil {
		t.Fatalf("pom.xml was deleted through symlink: %v", err)
	}

	// 5. Direct file symlink pointing to pom.xml (tested whenever os.Symlink is permitted).
	directLink := filepath.Join(wsDir, "src", "main", "java", "direct_pom.java")
	if err := os.Symlink(filepath.Join("..", "..", "..", "pom.xml"), directLink); err == nil {
		if _, _, _, err := mgr.ReadFile(context.Background(), "ex-sym", "src/main/java/direct_pom.java"); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("ReadFile on direct symlink: expected ErrInvalidPath, got %v", err)
		}
		if _, _, err := mgr.ApplyBatch(context.Background(), "ex-sym", 1, 1, "write direct symlink", []FileChange{
			{Path: "src/main/java/direct_pom.java", Kind: "UPDATE", Content: "<evil/>"},
		}); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("ApplyBatch UPDATE on direct symlink: expected ErrInvalidPath, got %v", err)
		}
		if _, _, err := mgr.ApplyBatch(context.Background(), "ex-sym", 1, 1, "delete direct symlink", []FileChange{
			{Path: "src/main/java/direct_pom.java", Kind: "DELETE"},
		}); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("ApplyBatch DELETE on direct symlink: expected ErrInvalidPath, got %v", err)
		}
		if data, err := os.ReadFile(filepath.Join(wsDir, "pom.xml")); err != nil || strings.TrimSpace(string(data)) != "<project/>" {
			t.Fatalf("pom.xml corrupted via direct symlink: %q err=%v", string(data), err)
		}
	}
}

func TestWorkspaceCapacityCapsO1(t *testing.T) {
	problemsDir := setupTestProblems(t)
	mgr, err := NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := mgr.Create(context.Background(), "ex-cap-default", "cart-total"); err != nil {
		t.Fatal(err)
	}
	wsDir, err := mgr.WorkspaceDir("ex-cap-default")
	if err != nil {
		t.Fatal(err)
	}

	// 1. Default MaxWorkspaceDirs cap rejected before touching disk
	dirChanges := make([]FileChange, 0, MaxWorkspaceDirs+1)
	for i := 0; i < MaxWorkspaceDirs+1; i++ {
		dirChanges = append(dirChanges, FileChange{
			Path:    fmt.Sprintf("src/main/java/d%04d/F.java", i),
			Kind:    "CREATE",
			Content: "class F {}",
		})
	}
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-cap-default", 1, 1, "too many dirs", dirChanges); !errors.Is(err, ErrCapacityExceeded) {
		t.Fatalf("expected ErrCapacityExceeded for >MaxWorkspaceDirs (%d), got %v", MaxWorkspaceDirs, err)
	}
	if _, err := os.Stat(filepath.Join(wsDir, "src", "main", "java", "d0000")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("pre-validation failed to prevent disk mutation when dir cap exceeded")
	}

	// 2. Default MaxWorkspaceFiles cap rejected before touching disk
	fileChanges := make([]FileChange, 0, MaxWorkspaceFiles+1)
	for i := 0; i < MaxWorkspaceFiles+1; i++ {
		fileChanges = append(fileChanges, FileChange{
			Path:    fmt.Sprintf("src/main/java/interview/F%04d.java", i),
			Kind:    "CREATE",
			Content: "x",
		})
	}
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-cap-default", 1, 1, "too many files", fileChanges); !errors.Is(err, ErrCapacityExceeded) {
		t.Fatalf("expected ErrCapacityExceeded for >MaxWorkspaceFiles (%d), got %v", MaxWorkspaceFiles, err)
	}

	// 3. Default MaxWorkspaceBytes cap rejected before touching disk
	chunk := strings.Repeat("B", MaxSingleFileSize)
	needFiles := int(MaxWorkspaceBytes/MaxSingleFileSize) + 1
	byteChanges := make([]FileChange, 0, needFiles)
	for i := 0; i < needFiles; i++ {
		byteChanges = append(byteChanges, FileChange{
			Path:    fmt.Sprintf("src/main/java/interview/Big%02d.java", i),
			Kind:    "CREATE",
			Content: chunk,
		})
	}
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-cap-default", 1, 1, "too many bytes", byteChanges); !errors.Is(err, ErrCapacityExceeded) {
		t.Fatalf("expected ErrCapacityExceeded for >MaxWorkspaceBytes (%d), got %v", MaxWorkspaceBytes, err)
	}

	// 4. Incremental O(1) tracking across CREATE / DELETE / UPDATE with bounded limits
	mgr.SetLimits(Limits{
		MaxFiles:      4,
		MaxDirs:       6,
		MaxBytes:      100,
		MaxSingleFile: 80,
	})
	if _, err := mgr.Create(context.Background(), "ex-cap-inc", "cart-total"); err != nil {
		t.Fatal(err)
	}
	// Starter has 4 dirs (src, src/main, src/main/java, src/main/java/interview), 2 files, 57 bytes.
	snap, _, err := mgr.ApplyBatch(context.Background(), "ex-cap-inc", 1, 1, "add d1/A", []FileChange{
		{Path: "src/main/java/d1/A.java", Kind: "CREATE", Content: "1234567890"}, // dirs=5, files=3, bytes=67
	})
	if err != nil || snap.Revision != 2 {
		t.Fatalf("add d1/A failed: snap=%+v err=%v", snap, err)
	}
	snap, _, err = mgr.ApplyBatch(context.Background(), "ex-cap-inc", 2, 1, "add d2/B", []FileChange{
		{Path: "src/main/java/d2/B.java", Kind: "CREATE", Content: "1234567890"}, // dirs=6, files=4, bytes=77
	})
	if err != nil || snap.Revision != 3 {
		t.Fatalf("add d2/B failed: snap=%+v err=%v", snap, err)
	}
	// File cap (4) exceeded
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-cap-inc", 3, 1, "exceed files", []FileChange{
		{Path: "src/main/java/d2/C.java", Kind: "CREATE", Content: "12345"},
	}); !errors.Is(err, ErrCapacityExceeded) {
		t.Fatalf("expected ErrCapacityExceeded on incremental file cap, got %v", err)
	}
	// Delete frees 1 file slot (files=3, bytes=67, dirs remains 6)
	snap, _, err = mgr.ApplyBatch(context.Background(), "ex-cap-inc", 3, 1, "delete d2/B", []FileChange{
		{Path: "src/main/java/d2/B.java", Kind: "DELETE"},
	})
	if err != nil || snap.Revision != 4 {
		t.Fatalf("delete d2/B failed: snap=%+v err=%v", snap, err)
	}
	// Directory cap (6) exceeded when introducing d3
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-cap-inc", 4, 1, "exceed dirs", []FileChange{
		{Path: "src/main/java/d3/C.java", Kind: "CREATE", Content: "12345"},
	}); !errors.Is(err, ErrCapacityExceeded) {
		t.Fatalf("expected ErrCapacityExceeded on incremental dir cap, got %v", err)
	}
	// Total bytes cap (100) exceeded inside existing dir d2 (67 + 50 = 117 > 100)
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-cap-inc", 4, 1, "exceed bytes", []FileChange{
		{Path: "src/main/java/d2/Big.java", Kind: "CREATE", Content: strings.Repeat("Z", 50)},
	}); !errors.Is(err, ErrCapacityExceeded) {
		t.Fatalf("expected ErrCapacityExceeded on incremental total bytes cap, got %v", err)
	}
	// Fits within all 3 caps (dirs=6, files=4, bytes=87)
	snap, _, err = mgr.ApplyBatch(context.Background(), "ex-cap-inc", 4, 1, "fit all caps", []FileChange{
		{Path: "src/main/java/d2/Small.java", Kind: "CREATE", Content: strings.Repeat("S", 20)},
	})
	if err != nil || snap.Revision != 5 {
		t.Fatalf("expected write within caps to succeed, got snap=%+v err=%v", snap, err)
	}
}

func TestExpectedRevisionZeroRejectedAndConcurrentCAS(t *testing.T) {
	problemsDir := setupTestProblems(t)
	mgr, err := NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	if _, err := mgr.Create(context.Background(), "ex-cas", "cart-total"); err != nil {
		t.Fatal(err)
	}

	// 1. expectedRev == 0 must NOT bypass CAS on ApplyBatch
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-cas", 0, 1, "bypass attempt", []FileChange{
		{Path: "src/main/java/interview/CartTotal.java", Kind: "UPDATE", Content: "package interview;\nclass CartTotal { int bypassed; }\n"},
	}); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("ApplyBatch with expectedRev=0: expected ErrRevisionConflict, got %v", err)
	}

	// 2. expectedRev == 0 must NOT bypass CAS on RestoreRevision
	entries, _, _, err := mgr.History(context.Background(), "ex-cas", 5, "")
	if err != nil || len(entries) == 0 {
		t.Fatalf("History failed: entries=%v err=%v", entries, err)
	}
	if _, _, err := mgr.RestoreRevision(context.Background(), "ex-cas", 0, 1, entries[0].CommitHash, "ROLLBACK"); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("RestoreRevision with expectedRev=0: expected ErrRevisionConflict, got %v", err)
	}

	// 3. Multiple goroutines racing with the same expectedRev=1: strictly 1 wins, N-1 conflict
	const workers = 12
	start := make(chan struct{})
	var wg sync.WaitGroup
	var wins atomic.Int32
	var conflicts atomic.Int32
	var otherErrs atomic.Int32
	var winnerID atomic.Int32

	for i := 0; i < workers; i++ {
		id := i + 1
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			content := fmt.Sprintf("package interview;\npublic class CartTotal { int winner() { return %d; } }\n", id)
			snap, changed, err := mgr.ApplyBatch(context.Background(), "ex-cas", 1, 1, fmt.Sprintf("worker-%d", id), []FileChange{
				{Path: "src/main/java/interview/CartTotal.java", Kind: "UPDATE", Content: content},
			})
			if err == nil {
				if !changed || snap.Revision != 2 {
					otherErrs.Add(1)
					return
				}
				wins.Add(1)
				winnerID.Store(int32(id))
				return
			}
			if errors.Is(err, ErrRevisionConflict) {
				conflicts.Add(1)
				return
			}
			otherErrs.Add(1)
		}()
	}
	close(start)
	wg.Wait()

	if wins.Load() != 1 || conflicts.Load() != workers-1 || otherErrs.Load() != 0 {
		t.Fatalf("concurrent CAS mismatch: wins=%d conflicts=%d otherErrs=%d", wins.Load(), conflicts.Load(), otherErrs.Load())
	}
	finalSnap, err := mgr.GetSnapshot(context.Background(), "ex-cas")
	if err != nil || finalSnap.Revision != 2 {
		t.Fatalf("expected final revision 2, got snap=%+v err=%v", finalSnap, err)
	}
	body, _, rev, err := mgr.ReadFile(context.Background(), "ex-cas", "src/main/java/interview/CartTotal.java")
	wantMarker := fmt.Sprintf("return %d;", winnerID.Load())
	if err != nil || rev != 2 || !strings.Contains(body, wantMarker) {
		t.Fatalf("expected winner %d body in file, got rev=%d body=%q err=%v", winnerID.Load(), rev, body, err)
	}
}

func TestDynamicEditableRootsAcrossReloadAndCandidateSources(t *testing.T) {
	problemsDir := t.TempDir()
	pDir := filepath.Join(problemsDir, "py-service")
	if err := os.MkdirAll(filepath.Join(pDir, "starter", "app", "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(pDir, "starter", "lib"), 0o755); err != nil {
		t.Fatal(err)
	}
	problemJSON := `{"id":"py-service","title":"Python Service","language":"python","editableRoots":["app/src","lib"],"runtime":{"cpus":2,"memoryMiB":1536,"pids":256,"timeoutSeconds":45}}`
	if err := os.WriteFile(filepath.Join(pDir, "problem.json"), []byte(problemJSON), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(pDir, "starter", "config.toml"), []byte("readonly = true\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(pDir, "starter", "app", "src", "handler.py"), []byte("def handle(): return 0\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(pDir, "starter", "lib", "util.py"), []byte("VERSION = 1\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	dataDir := t.TempDir()
	mgr1, err := NewManager(dataDir, problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := mgr1.Create(context.Background(), "ex-dyn", "py-service"); err != nil {
		mgr1.Close()
		t.Fatal(err)
	}

	// 1. ReadCandidateSources must honor editableRoots from problem.json (not hardcoded src/main/java/*.java)
	sources, rev, err := mgr1.ReadCandidateSources(context.Background(), "ex-dyn")
	if err != nil || rev != 1 {
		mgr1.Close()
		t.Fatalf("ReadCandidateSources failed: rev=%d err=%v", rev, err)
	}
	if _, ok := sources["app/src/handler.py"]; !ok {
		mgr1.Close()
		t.Fatalf("expected app/src/handler.py in candidate sources, got keys=%v", sources)
	}
	if _, ok := sources["lib/util.py"]; !ok {
		mgr1.Close()
		t.Fatalf("expected lib/util.py in candidate sources, got keys=%v", sources)
	}
	if _, leaked := sources["config.toml"]; leaked {
		mgr1.Close()
		t.Fatalf("non-editable config.toml leaked into candidate sources")
	}
	mgr1.Close()

	// 2. Cold reload via a fresh Manager must recover editableRoots from problem.json (not hardcoded src/main/java)
	mgr2, err := NewManager(dataDir, problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr2.Close()

	snap, changed, err := mgr2.ApplyBatch(context.Background(), "ex-dyn", 1, 1, "update python handler", []FileChange{
		{Path: "app/src/handler.py", Kind: "UPDATE", Content: "def handle(): return 200\n"},
	})
	if err != nil || !changed || snap.Revision != 2 {
		t.Fatalf("expected edit inside dynamic editableRoot after reload to succeed, got snap=%+v changed=%v err=%v", snap, changed, err)
	}
	if _, _, err := mgr2.ApplyBatch(context.Background(), "ex-dyn", 2, 1, "hardcoded java root", []FileChange{
		{Path: "src/main/java/Evil.java", Kind: "CREATE", Content: "class Evil {}"},
	}); !errors.Is(err, ErrNotEditable) {
		t.Fatalf("expected hardcoded src/main/java rejected after reload, got %v", err)
	}

	sources2, rev2, err := mgr2.ReadCandidateSources(context.Background(), "ex-dyn")
	if err != nil || rev2 != 2 || string(sources2["app/src/handler.py"]) != "def handle(): return 200\n" {
		t.Fatalf("unexpected candidate sources after reload: rev=%d sources=%v err=%v", rev2, sources2, err)
	}
	if _, leaked := sources2["config.toml"]; leaked {
		t.Fatalf("non-editable config.toml leaked after reload")
	}
}
