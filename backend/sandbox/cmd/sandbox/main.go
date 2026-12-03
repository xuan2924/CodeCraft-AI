package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	sandboxv1 "codecraft.local/sandbox/internal/gen"
	"codecraft.local/sandbox/internal/runner"
	"codecraft.local/sandbox/internal/server"
	"codecraft.local/sandbox/internal/workspace"
	"google.golang.org/grpc"
)

func main() {
	listenAddr := envOr("SANDBOX_LISTEN", "127.0.0.1:9090")
	nodeID := envOr("SANDBOX_NODE_ID", "default")
	dataDir := envOr("SANDBOX_DATA_DIR", ".sandbox-data")
	problemsDir := envOr("PROBLEMS_DIR", "problems")
	runnerImage := envOr("SANDBOX_RUNNER_IMAGE", "codecraft-runner:latest")
	devImage := envOr("SANDBOX_DEV_IMAGE", runnerImage)
	internalNet := envOr("SANDBOX_INTERNAL_NETWORK", "codecraft_sandbox_internal")
	javaInternalURL := envOr("JAVA_INTERNAL_URL", "http://127.0.0.1:8080")
	rpcKey := os.Getenv("SANDBOX_RPC_KEY")
	containerUser := os.Getenv("SANDBOX_CONTAINER_USER")
	maxContainers, err := parsePositiveInt(envOr("SANDBOX_MAX_CONTAINERS", "16"))
	if err != nil {
		log.Fatalf("invalid SANDBOX_MAX_CONTAINERS: %v", err)
	}

	wsMgr, err := workspace.NewManager(dataDir, problemsDir)
	if err != nil {
		log.Fatalf("init workspace manager: %v", err)
	}
	defer wsMgr.Close()

	ctx := context.Background()
	pool, err := runner.NewDockerPool(ctx, runner.Config{
		DataDir:         dataDir,
		ProblemsDir:     problemsDir,
		RunnerImage:     runnerImage,
		DevImage:        devImage,
		InternalNetwork: internalNet,
		JavaInternalURL: javaInternalURL,
		RpcKey:          rpcKey,
		MaxContainers:   maxContainers,
		ContainerUser:   containerUser,
		LookupRuntime: func(problemID string) (runner.RuntimeLimits, bool) {
			spec, ok := wsMgr.Problem(problemID)
			if !ok {
				return runner.RuntimeLimits{}, false
			}
			return runner.RuntimeLimits{
				CPUs:      spec.Runtime.CPUs,
				MemoryMiB: int64(spec.Runtime.MemoryMiB),
				PIDs:      int64(spec.Runtime.PIDs),
			}, true
		},
	})
	if err != nil {
		log.Fatalf("init docker pool: %v", err)
	}

	grpcSrv := grpc.NewServer(
		grpc.MaxRecvMsgSize(32*1024*1024),
		grpc.MaxSendMsgSize(32*1024*1024),
		grpc.UnaryInterceptor(server.AuthUnaryInterceptor(rpcKey)),
		grpc.StreamInterceptor(server.AuthStreamInterceptor(rpcKey)),
	)
	sandboxv1.RegisterSandboxServiceServer(grpcSrv, server.New(nodeID, wsMgr, pool))

	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		log.Fatalf("listen %s: %v", listenAddr, err)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		sig := <-sigCh
		log.Printf("received %s, shutting down sandbox node %s...", sig, nodeID)
		done := make(chan struct{})
		go func() {
			grpcSrv.GracefulStop()
			close(done)
		}()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			grpcSrv.Stop()
		}
		cleanCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		pool.Close(cleanCtx)
	}()

	log.Printf("CodeCraft sandbox node=%s listening on %s (problems=%v)", nodeID, listenAddr, wsMgr.LoadedProblems())
	if err := grpcSrv.Serve(ln); err != nil {
		log.Fatalf("grpc serve: %v", err)
	}
}

func envOr(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func parsePositiveInt(value string) (int, error) {
	n, err := strconv.Atoi(value)
	if err != nil {
		return 0, fmt.Errorf("parse %q: %w", value, err)
	}
	if n <= 0 {
		return 0, fmt.Errorf("must be positive: %d", n)
	}
	return n, nil
}
