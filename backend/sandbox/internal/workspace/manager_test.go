package workspace

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func setupTestProblems(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	pDir := filepath.Join(dir, "cart-total")
	starterSrc := filepath.Join(pDir, "starter", "src", "main", "java", "interview")
	if err := os.MkdirAll(starterSrc, 0o755); err != nil {
		t.Fatal(err)
	}
	problemJSON := `{"id":"cart-total","title":"Cart Total","language":"java","editableRoots":["src/main/java","src/test/java"],"runtime":{"cpus":1,"memoryMiB":768,"pids":128,"timeoutSeconds":30}}`
	if err := os.WriteFile(filepath.Join(pDir, "problem.json"), []byte(problemJSON), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(pDir, "starter", "pom.xml"), []byte("<project/>"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(starterSrc, "CartTotal.java"), []byte("package interview;\npublic class CartTotal { }\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	return dir
}

func TestWorkspaceSecurityAndInvariants(t *testing.T) {
	problemsDir := setupTestProblems(t)
	dataDir := t.TempDir()
	mgr, err := NewManager(dataDir, problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer mgr.Close()

	snap, err := mgr.Create(context.Background(), "ex-001", "cart-total")
	if err != nil {
		t.Fatalf("Create failed: %v", err)
	}
	if snap.Revision != 1 {
		t.Fatalf("expected revision 1, got %d", snap.Revision)
	}
	for _, p := range snap.Paths {
		if strings.HasPrefix(p, ".git") {
			t.Fatalf(".git leaked into snapshot paths: %s", p)
		}
	}

	// 1. Path traversal & .git isolation
	for _, bad := range []string{"../secret", ".git/config", ".git/HEAD", "/etc/passwd", "src/../../pom.xml"} {
		if _, _, _, err := mgr.ReadFile(context.Background(), "ex-001", bad); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("expected ErrInvalidPath reading %q, got %v", bad, err)
		}
		if _, _, err := mgr.ApplyBatch(context.Background(), "ex-001", 1, 1, "bad", []FileChange{{Path: bad, Kind: "UPDATE", Content: "x"}}); !errors.Is(err, ErrInvalidPath) {
			t.Fatalf("expected ErrInvalidPath writing %q, got %v", bad, err)
		}
	}

	// 2. Non-editable root (pom.xml) read allowed, write forbidden
	if content, _, _, err := mgr.ReadFile(context.Background(), "ex-001", "pom.xml"); err != nil || content != "<project/>" {
		t.Fatalf("expected pom.xml readable, got content=%q err=%v", content, err)
	}
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-001", 1, 1, "tamper pom", []FileChange{{Path: "pom.xml", Kind: "UPDATE", Content: "<evil/>"}}); !errors.Is(err, ErrNotEditable) {
		t.Fatalf("expected ErrNotEditable writing pom.xml, got %v", err)
	}

	// 3. Valid edit advances revision & fenceEpoch
	snap2, changed, err := mgr.ApplyBatch(context.Background(), "ex-001", 1, 5, "implement cart", []FileChange{
		{Path: "src/main/java/interview/CartTotal.java", Kind: "UPDATE", Content: "package interview;\npublic class CartTotal { int sum() { return 42; } }\n"},
	})
	if err != nil || !changed || snap2.Revision != 2 || snap2.FenceEpoch != 5 {
		t.Fatalf("expected rev=2 fence=5 changed=true, got rev=%d fence=%d changed=%v err=%v", snap2.Revision, snap2.FenceEpoch, changed, err)
	}

	// 4. Stale fence rejected
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-001", 2, 4, "stale tab", []FileChange{
		{Path: "src/main/java/interview/CartTotal.java", Kind: "UPDATE", Content: "stale"},
	}); !errors.Is(err, ErrStaleFence) {
		t.Fatalf("expected ErrStaleFence, got %v", err)
	}

	// 5. Revision CAS conflict rejected
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-001", 1, 5, "stale rev", []FileChange{
		{Path: "src/main/java/interview/CartTotal.java", Kind: "UPDATE", Content: "stale"},
	}); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("expected ErrRevisionConflict, got %v", err)
	}

	// 6. Capacity cap (>2MB single file) rejected
	huge := strings.Repeat("A", MaxSingleFileSize+10)
	if _, _, err := mgr.ApplyBatch(context.Background(), "ex-001", 2, 5, "huge", []FileChange{
		{Path: "src/main/java/interview/Huge.java", Kind: "CREATE", Content: huge},
	}); !errors.Is(err, ErrCapacityExceeded) {
		t.Fatalf("expected ErrCapacityExceeded, got %v", err)
	}

	// 7. Grep finds match and never leaks .git
	lines, rev, trunc, err := mgr.Grep(context.Background(), "ex-001", "return 42", "", false, 0, 20)
	if err != nil || rev != 2 || trunc || len(lines) != 1 {
		t.Fatalf("unexpected grep result: lines=%v rev=%d trunc=%v err=%v", lines, rev, trunc, err)
	}

	// 8. History & RestoreRevision
	entries, _, _, err := mgr.History(context.Background(), "ex-001", 10, "")
	if err != nil || len(entries) < 2 {
		t.Fatalf("expected >=2 history entries, got %d err=%v", len(entries), err)
	}
	initialCommit := entries[len(entries)-1].CommitHash
	restored, changed, err := mgr.RestoreRevision(context.Background(), "ex-001", 2, 5, initialCommit, "ROLLBACK")
	if err != nil || !changed || restored.Revision != 3 {
		t.Fatalf("restore failed: snap=%+v changed=%v err=%v", restored, changed, err)
	}
	content, _, _, err := mgr.ReadFile(context.Background(), "ex-001", "src/main/java/interview/CartTotal.java")
	if err != nil || strings.Contains(content, "return 42") {
		t.Fatalf("expected initial file after rollback, got %q err=%v", content, err)
	}
}
