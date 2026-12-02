package server

import (
	"context"
	"net"
	"os"
	"path/filepath"
	"testing"

	sandboxv1 "codecraft.local/sandbox/internal/gen"
	"codecraft.local/sandbox/internal/runner"
	"codecraft.local/sandbox/internal/workspace"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type fakeRunner struct{}

func (fakeRunner) Ready(context.Context) bool            { return true }
func (fakeRunner) ActiveContainers() uint32              { return 1 }
func (fakeRunner) MaxContainers() uint32                 { return 8 }
func (fakeRunner) EvictExercise(context.Context, string) {}
func (fakeRunner) Close(context.Context)                 {}

func (fakeRunner) RunTest(ctx context.Context, exerciseID, problemID, target string, timeoutSec int, files map[string][]byte) (*runner.TestResult, error) {
	return &runner.TestResult{
		State:     "PASSED",
		Passed:    8,
		CompileMs: 24,
		TestMs:    145,
		Cases:     []runner.TestCase{{Name: "emptyCartIsFree", Status: "PASSED", DurationMs: 5}},
		Output:    "OK",
	}, nil
}

func (fakeRunner) RunCommand(ctx context.Context, exerciseID, problemID, wsDir, command, dir, proxyToken string, onOutput func(string, []byte)) (*runner.CommandResult, error) {
	onOutput("stdout", []byte("hello from fake dev container\n"))
	return &runner.CommandResult{State: "EXITED", ExitCode: 0}, nil
}

func (fakeRunner) AttachTerminal(ctx context.Context, exerciseID, problemID, wsDir string, cols, rows uint32, proxyToken string) (runner.TerminalHandle, error) {
	return nil, status.Error(codes.Unimplemented, "fake terminal")
}

func TestGrpcServerLifecycleAndAuth(t *testing.T) {
	problemsDir := t.TempDir()
	starterSrc := filepath.Join(problemsDir, "cart-total", "starter", "src", "main", "java", "interview")
	if err := os.MkdirAll(starterSrc, 0o755); err != nil {
		t.Fatal(err)
	}
	_ = os.WriteFile(filepath.Join(problemsDir, "cart-total", "problem.json"),
		[]byte(`{"id":"cart-total","title":"Cart","editableRoots":["src/main/java"],"runtime":{"timeoutSeconds":15}}`), 0o644)
	_ = os.WriteFile(filepath.Join(starterSrc, "CartTotal.java"), []byte("package interview;\nclass CartTotal {}\n"), 0o644)

	wsMgr, err := workspace.NewManager(t.TempDir(), problemsDir)
	if err != nil {
		t.Fatal(err)
	}
	defer wsMgr.Close()

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	grpcSrv := grpc.NewServer(
		grpc.UnaryInterceptor(AuthUnaryInterceptor("secret-key")),
		grpc.StreamInterceptor(AuthStreamInterceptor("secret-key")),
	)
	sandboxv1.RegisterSandboxServiceServer(grpcSrv, New("node-1", wsMgr, fakeRunner{}))
	go func() { _ = grpcSrv.Serve(ln) }()
	defer grpcSrv.Stop()

	conn, err := grpc.NewClient(ln.Addr().String(), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	cli := sandboxv1.NewSandboxServiceClient(conn)

	// Missing RPC key rejected
	if _, err := cli.Health(context.Background(), &sandboxv1.HealthRequest{}); status.Code(err) != codes.Unauthenticated {
		t.Fatalf("expected Unauthenticated without RPC key, got %v", err)
	}

	ctx := metadata.AppendToOutgoingContext(context.Background(), "x-rpc-key", "secret-key")
	h, err := cli.Health(ctx, &sandboxv1.HealthRequest{})
	if err != nil || !h.Ready || h.NodeId != "node-1" {
		t.Fatalf("unexpected health: %+v err=%v", h, err)
	}

	snap, err := cli.CreateWorkspace(ctx, &sandboxv1.CreateWorkspaceRequest{ExerciseId: "ex-grpc", ProblemId: "cart-total"})
	if err != nil || snap.Revision != 1 {
		t.Fatalf("create workspace failed: %+v err=%v", snap, err)
	}

	stream, err := cli.RunTest(ctx, &sandboxv1.RunTestRequest{
		ExerciseId: "ex-grpc", ExecutionId: "run-1", ProblemId: "cart-total", Target: "BASE", ExpectedRevision: 1, FenceEpoch: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	var gotSummary *sandboxv1.TestSummary
	for {
		ev, err := stream.Recv()
		if err != nil {
			break
		}
		if ev.GetType() == "TEST_DONE" {
			gotSummary = ev.GetTestSummary()
		}
	}
	if gotSummary == nil || gotSummary.State != "PASSED" || gotSummary.CompileMs != 24 || gotSummary.TestMs != 145 {
		t.Fatalf("unexpected test summary: %+v", gotSummary)
	}
}
