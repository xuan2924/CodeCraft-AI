package execution_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"codecraft.local/sandbox/internal/execution"
	"github.com/docker/docker/client"
)

func TestLostCreateSurvivesAbsenceAndRestartUntilOwnedLateContainerRemoved(t *testing.T) {
	ctx := context.Background()
	root := t.TempDir()
	owner := identifier()
	in := recoveryInput()
	in.TaskID, in.ExerciseID, in.ProblemID, in.ProblemVersion = identifier(), identifier(), "cart", "1"
	started := time.Now().UTC()
	cid := strings.Repeat("c", 64)
	writeRegistryFixture(t, root, in.ExecutionID+".json", execution.Result{Input: in, StartedAt: started, FinishedAt: &started, Version: 1, State: "INTERRUPTED", Reason: "container_create_unconfirmed", Cleanup: "FAILED", CopyCleanup: "PENDING"})
	receipt, _ := json.Marshal(map[string]any{"input": in, "startedAt": started, "version": 1})
	labels := map[string]string{"codecraft.execution.id": in.ExecutionID, "codecraft.execution.owner": owner, "codecraft.workspace.id": in.WorkspaceID, "codecraft.exercise.id": in.ExerciseID, "codecraft.task.id": in.TaskID, "codecraft.execution.receipt": string(receipt)}
	var late, removed atomic.Bool
	daemon := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/v1.45/info":
			fmt.Fprint(w, `{"SecurityOptions":["name=seccomp,profile=builtin"]}`)
		case r.URL.Path == "/v1.45/containers/json":
			if late.Load() {
				json.NewEncoder(w).Encode([]any{map[string]any{"Id": cid, "ImageID": in.Image, "Labels": labels}})
			} else {
				fmt.Fprint(w, "[]")
			}
		case strings.HasSuffix(r.URL.Path, "/json") && late.Load():
			json.NewEncoder(w).Encode(map[string]any{"Id": cid, "Image": in.Image, "Config": map[string]any{"Labels": labels}})
		case r.Method == http.MethodDelete && r.URL.Path == "/v1.45/containers/"+cid && late.Swap(false):
			removed.Store(true)
			w.WriteHeader(204)
		default:
			w.WriteHeader(404)
			fmt.Fprint(w, `{"message":"not found"}`)
		}
	}))
	defer daemon.Close()
	engine, err := client.NewClientWithOpts(client.WithHost(daemon.URL), client.WithVersion("1.45"))
	if err != nil {
		t.Fatal(err)
	}
	defer engine.Close()
	for boot := 0; boot < 2; boot++ {
		r, err := execution.New(ctx, engine, root, "vol", owner)
		if err != nil {
			t.Fatal(err)
		}
		for attempt := 0; attempt < 2; attempt++ {
			if used, max, ready := r.Capacity(); used != 1 || max != 4 || !ready {
				t.Fatalf("expected one isolated slot: %d/%d ready=%v", used, max, ready)
			}
			if err = r.Recover(ctx, in.ExecutionID, nil); err != nil {
				t.Fatal(err)
			}
			r.Wait()
		}
		other := recoveryInput()
		other.WorkspaceID = in.WorkspaceID
		other.Subpath = in.WorkspaceID + "/copy-" + other.ExecutionID + "/tree"
		if _, err = r.Run(ctx, other); !errors.Is(err, execution.ErrBusy) {
			t.Fatalf("workspace not isolated: %v", err)
		}
		if boot == 1 {
			late.Store(true)
			if err = r.RefreshEvidence(ctx); err != nil {
				t.Fatal(err)
			}
			if err = r.Recover(ctx, in.ExecutionID, func(context.Context, execution.Result) error { return nil }); err != nil {
				t.Fatal(err)
			}
			r.Wait()
			if used, _, ready := r.Capacity(); used != 0 || !ready || !removed.Load() {
				t.Fatalf("cleanup not confirmed: %d/%v removed=%v", used, ready, removed.Load())
			}
		}
		if err = r.Close(); err != nil {
			t.Fatal(err)
		}
	}
}
