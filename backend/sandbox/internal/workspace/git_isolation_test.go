package workspace

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWorkspaceGitMetadataStoredOutsideMountDir(t *testing.T) {
	problemsDir := setupTestProblems(t)
	dataDir := t.TempDir()

	mgr, err := NewManager(dataDir, problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	snap, err := mgr.Create(context.Background(), "ex-git-iso", "cart-total")
	if err != nil {
		t.Fatalf("Create failed: %v", err)
	}
	if snap.Revision != 1 {
		t.Fatalf("expected revision 1, got %d", snap.Revision)
	}

	wsDir, err := mgr.WorkspaceDir("ex-git-iso")
	if err != nil {
		t.Fatal(err)
	}

	// 1. Mountable workspace directory must contain NO .git entry at all
	if _, err := os.Lstat(filepath.Join(wsDir, ".git")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected NO .git inside workspace dir %q, got stat err=%v", wsDir, err)
	}

	// 2. Git repository metadata must live outside wsDir under <dataDir>/git/<exerciseId>.git
	extGitDir := filepath.Join(dataDir, "git", "ex-git-iso.git")
	if _, err := os.Stat(filepath.Join(extGitDir, "HEAD")); err != nil {
		t.Fatalf("expected external git repo HEAD at %q, got err=%v", extGitDir, err)
	}

	// 3. ApplyBatch -> History -> RestoreRevision -> SyncExternalChanges all work via GIT_DIR/GIT_WORK_TREE
	snap2, changed, err := mgr.ApplyBatch(context.Background(), "ex-git-iso", 1, 1, "add sum method", []FileChange{
		{Path: "src/main/java/interview/CartTotal.java", Kind: "UPDATE", Content: "package interview;\npublic class CartTotal { int sum() { return 7; } }\n"},
	})
	if err != nil || !changed || snap2.Revision != 2 {
		t.Fatalf("ApplyBatch failed: snap=%+v changed=%v err=%v", snap2, changed, err)
	}

	entries, diff, rev, err := mgr.History(context.Background(), "ex-git-iso", 10, "")
	if err != nil || rev != 2 || len(entries) < 2 {
		t.Fatalf("History failed: entries=%d rev=%d err=%v", len(entries), rev, err)
	}
	if _, showDiff, _, err := mgr.History(context.Background(), "ex-git-iso", 10, entries[0].CommitHash); err != nil || !strings.Contains(showDiff, "return 7") {
		t.Fatalf("History show diff failed: diff=%q err=%v (origDiff=%q)", showDiff, err, diff)
	}

	// Still no .git in wsDir after commits
	if _, err := os.Lstat(filepath.Join(wsDir, ".git")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected NO .git inside workspace dir after ApplyBatch, got err=%v", err)
	}

	// External edit inside wsDir (simulating dev container edit) + SyncExternalChanges
	extFile := filepath.Join(wsDir, "src", "main", "java", "interview", "CartTotal.java")
	if err := os.WriteFile(extFile, []byte("package interview;\npublic class CartTotal { int sum() { return 99; } }\n"), 0o640); err != nil {
		t.Fatal(err)
	}
	syncRev, changedPaths, err := mgr.SyncExternalChanges(context.Background(), "ex-git-iso", "terminal")
	if err != nil || syncRev != 3 || len(changedPaths) != 1 {
		t.Fatalf("SyncExternalChanges failed: rev=%d changed=%v err=%v", syncRev, changedPaths, err)
	}

	// Rollback to initial commit works via external GIT_DIR
	initialCommit := entries[len(entries)-1].CommitHash
	restored, changed, err := mgr.RestoreRevision(context.Background(), "ex-git-iso", 3, 1, initialCommit, "ROLLBACK")
	if err != nil || !changed || restored.Revision != 4 {
		t.Fatalf("RestoreRevision failed: snap=%+v changed=%v err=%v", restored, changed, err)
	}
	body, _, _, err := mgr.ReadFile(context.Background(), "ex-git-iso", "src/main/java/interview/CartTotal.java")
	if err != nil || strings.Contains(body, "return 99") || strings.Contains(body, "return 7") {
		t.Fatalf("expected restored starter content, got %q err=%v", body, err)
	}

	// 4. Delete cleans up both workspace dir and external git dir
	if err := mgr.Delete(context.Background(), "ex-git-iso"); err != nil {
		t.Fatalf("Delete failed: %v", err)
	}
	if _, err := os.Stat(wsDir); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected workspace dir removed, got err=%v", err)
	}
	if _, err := os.Stat(extGitDir); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected external git dir removed, got err=%v", err)
	}
}
