package workspace

import (
	rpc "codecraft.local/sandbox/internal/gen"
	"context"
	"errors"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func TestCopyReceiptENOSPCLeavesNoPublishedOrStagedInput(t *testing.T) {
	root := t.TempDir()
	parent, err := os.Open(root)
	if err != nil {
		t.Fatal(err)
	}
	defer parent.Close()
	manifest := filepath.Join(root, "manifest.json")
	if err := os.WriteFile(manifest, []byte(`{"revision":7}`), 0600); err != nil {
		t.Fatal(err)
	}
	writes := 0
	err = publishTestCopy(context.Background(), int(parent.Fd()), &testCopyRecord{Receipt: &rpc.TestCopyReceipt{ExecutionInstanceId: "fixture", Revision: 7}}, map[string]string{"Main.java": "saved"}, func(fd int, path string, data []byte) error {
		if path == "receipt.json" {
			return syscall.ENOSPC
		}
		writes++
		return writePath(fd, path, data)
	})
	if !errors.Is(err, syscall.ENOSPC) || writes != 1 {
		t.Fatalf("expected a failed receipt after one file write: writes=%d err=%v", writes, err)
	}
	entries, err := os.ReadDir(root)
	if err != nil || len(entries) != 1 || entries[0].Name() != "manifest.json" {
		t.Fatalf("copy state leaked: %v %v", entries, err)
	}
	data, err := os.ReadFile(manifest)
	if err != nil || string(data) != `{"revision":7}` {
		t.Fatalf("committed manifest changed: %s %v", data, err)
	}
}
