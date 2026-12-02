package runner

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	dockertypes "github.com/docker/docker/api/types"
	"github.com/docker/docker/api/types/container"
	"github.com/docker/docker/api/types/filters"
	"github.com/docker/docker/api/types/mount"
	"github.com/docker/docker/api/types/network"
	"github.com/docker/docker/client"
	"github.com/docker/docker/pkg/stdcopy"
	ocispec "github.com/opencontainers/image-spec/specs-go/v1"
)

const (
	labelManaged  = "codecraft.managed"
	labelExercise = "codecraft.exercise"
	labelKind     = "codecraft.kind"
	idleTTL       = 15 * time.Minute
	maxLogBytes   = 512 * 1024
)

// Clock abstracts time so idle eviction can be driven deterministically in tests.
type Clock interface {
	Now() time.Time
}

type realClock struct{}

func (realClock) Now() time.Time { return time.Now() }

// RuntimeLimits defines per-problem container resource limits loaded from problem.json.
type RuntimeLimits struct {
	CPUs      float64
	MemoryMiB int64
	PIDs      int64
}

type Config struct {
	DataDir         string
	ProblemsDir     string
	RunnerImage     string
	DevImage        string
	InternalNetwork string
	JavaInternalURL string
	RpcKey          string
	MaxContainers   int
	// ContainerUser optionally overrides the image user ("uid:gid"). Align it with the
	// host user when bind-mounted workspaces or Unix sockets must be shared across UIDs.
	ContainerUser string
	LookupRuntime func(problemID string) (RuntimeLimits, bool)
}

type managedContainer struct {
	id          string
	kind        string // "test" or "dev"
	sockDir     string
	sockPath    string
	proxyBridge *ProxyBridge
	lastUsed    atomic.Int64 // UnixNano
	slotOnce    sync.Once
}

func (mc *managedContainer) touch(clock Clock) {
	if mc == nil {
		return
	}
	mc.lastUsed.Store(clock.Now().UnixNano())
}

func (mc *managedContainer) idleFor(clock Clock) time.Duration {
	return clock.Now().Sub(time.Unix(0, mc.lastUsed.Load()))
}

func (mc *managedContainer) releaseSlot(p *DockerPool) {
	mc.slotOnce.Do(p.releaseSlot)
}

// containerCreation dedupes concurrent container creation for the same exercise+kind.
// waiters is test-observable bookkeeping so races can be driven deterministically.
type containerCreation struct {
	done    chan struct{}
	mc      *managedContainer
	err     error
	waiters int
}

func creationKey(kind, exerciseID string) string {
	return kind + "\x00" + exerciseID
}

type dockerNetworkClient interface {
	NetworkInspect(ctx context.Context, networkID string, options network.InspectOptions) (network.Inspect, error)
	NetworkCreate(ctx context.Context, name string, options network.CreateOptions) (network.CreateResponse, error)
}

// dockerClient is the subset of the Docker API used by DockerPool, allowing deterministic fakes in tests.
type dockerClient interface {
	dockerNetworkClient
	Ping(ctx context.Context) (dockertypes.Ping, error)
	ContainerCreate(ctx context.Context, config *container.Config, hostConfig *container.HostConfig, networkingConfig *network.NetworkingConfig, platform *ocispec.Platform, containerName string) (container.CreateResponse, error)
	ContainerStart(ctx context.Context, containerID string, options container.StartOptions) error
	ContainerRemove(ctx context.Context, containerID string, options container.RemoveOptions) error
	ContainerList(ctx context.Context, options container.ListOptions) ([]container.Summary, error)
	ContainerExecCreate(ctx context.Context, containerID string, options container.ExecOptions) (container.ExecCreateResponse, error)
	ContainerExecAttach(ctx context.Context, execID string, config container.ExecAttachOptions) (dockertypes.HijackedResponse, error)
	ContainerExecResize(ctx context.Context, execID string, options container.ResizeOptions) error
	ContainerExecInspect(ctx context.Context, execID string) (container.ExecInspect, error)
	Close() error
}

// DockerPool manages per-exercise L2 offline hot-test containers and static-internal resident dev containers.
type DockerPool struct {
	cfg    Config
	cli    dockerClient
	netCli dockerNetworkClient
	clock  Clock
	sem    chan struct{}
	stopCh chan struct{}

	reaperDone chan struct{}
	closeOnce  sync.Once

	// waitSocket and startBridge are seams for deterministic unit tests of the container lifecycle;
	// production uses waitForSocket and StartProxyBridge.
	waitSocket  func(ctx context.Context, sockPath string, maxWait time.Duration) error
	startBridge func(sockPath, javaInternalBaseURL, exerciseID, rpcKey string) (*ProxyBridge, error)

	netMu    sync.Mutex
	mu       sync.Mutex
	testPool map[string]*managedContainer
	devPool  map[string]*managedContainer
	creating map[string]*containerCreation
	dockerUp bool
	closed   bool
}

func (p *DockerPool) waitForTestSocket(ctx context.Context, sockPath string) error {
	if p.waitSocket != nil {
		return p.waitSocket(ctx, sockPath, 10*time.Second)
	}
	return waitForSocket(ctx, sockPath, 10*time.Second)
}

func (p *DockerPool) startProxyBridge(sockPath, exerciseID string) (*ProxyBridge, error) {
	if p.startBridge != nil {
		return p.startBridge(sockPath, p.cfg.JavaInternalURL, exerciseID, p.cfg.RpcKey)
	}
	return StartProxyBridge(sockPath, p.cfg.JavaInternalURL, exerciseID, p.cfg.RpcKey)
}

func NewDockerPool(ctx context.Context, cfg Config) (*DockerPool, error) {
	if cfg.MaxContainers <= 0 {
		cfg.MaxContainers = 16
	}
	if cfg.RunnerImage == "" {
		cfg.RunnerImage = "codecraft-runner:latest"
	}
	if cfg.DevImage == "" {
		cfg.DevImage = cfg.RunnerImage
	}
	if cfg.InternalNetwork == "" {
		cfg.InternalNetwork = "codecraft_sandbox_internal"
	}
	if cfg.DataDir != "" {
		if abs, err := filepath.Abs(cfg.DataDir); err == nil {
			cfg.DataDir = abs
		}
	}
	if cfg.ProblemsDir != "" {
		if abs, err := filepath.Abs(cfg.ProblemsDir); err == nil {
			cfg.ProblemsDir = abs
		}
	}
	cli, err := client.NewClientWithOpts(client.FromEnv, client.WithAPIVersionNegotiation())
	if err != nil {
		return nil, fmt.Errorf("create docker client: %w", err)
	}
	p := &DockerPool{
		cfg:        cfg,
		cli:        cli,
		netCli:     cli,
		clock:      realClock{},
		sem:        make(chan struct{}, cfg.MaxContainers),
		stopCh:     make(chan struct{}),
		reaperDone: make(chan struct{}),
		testPool:   make(map[string]*managedContainer),
		devPool:    make(map[string]*managedContainer),
		creating:   make(map[string]*containerCreation),
	}
	if _, err := cli.Ping(ctx); err == nil {
		p.dockerUp = true
		p.cleanupManagedContainers(ctx)
		if netErr := p.ensureInternalNetwork(ctx); netErr != nil {
			log.Printf("ensure internal network %q failed at startup: %v", cfg.InternalNetwork, netErr)
		}
	} else {
		log.Printf("docker daemon unreachable at startup (%v); pool will retry lazily", err)
	}
	go p.reaperLoop()
	return p, nil
}

// Ready reports whether the Docker daemon is reachable, honoring the caller's context.
func (p *DockerPool) Ready(ctx context.Context) bool {
	pingCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	_, err := p.cli.Ping(pingCtx)
	p.mu.Lock()
	p.dockerUp = err == nil
	p.mu.Unlock()
	return err == nil
}

func (p *DockerPool) ActiveContainers() uint32 {
	p.mu.Lock()
	defer p.mu.Unlock()
	return uint32(len(p.testPool) + len(p.devPool))
}

func (p *DockerPool) MaxContainers() uint32 {
	return uint32(p.cfg.MaxContainers)
}

// RunTest sends candidate source files to the exercise's exclusive offline L2 HotTestDaemon container over Unix socket.
func (p *DockerPool) RunTest(
	ctx context.Context,
	exerciseID, problemID, target string,
	timeoutSec int,
	files map[string][]byte,
) (*TestResult, error) {
	mc, err := p.ensureTestContainer(ctx, exerciseID, problemID)
	if err != nil {
		return nil, err
	}
	mc.touch(p.clock)

	res, err := sendUnixTestRequest(ctx, mc.sockPath, problemID, target, timeoutSec, files)
	if err != nil {
		// If cancelled or container died, tear down this exercise's test container so next run starts clean
		p.removeTestContainer(context.Background(), exerciseID, mc)
		if errors.Is(ctx.Err(), context.Canceled) {
			return &TestResult{State: "CANCELLED", Output: "Test execution cancelled"}, nil
		}
		return nil, fmt.Errorf("run test in exercise %s: %w", exerciseID, err)
	}
	mc.touch(p.clock)
	return res, nil
}

func (p *DockerPool) RunCommand(
	ctx context.Context,
	exerciseID, problemID, wsDir, command, dir, proxyToken string,
	onOutput func(channel string, data []byte),
) (*CommandResult, error) {
	mc, err := p.ensureDevContainer(ctx, exerciseID, problemID, wsDir)
	if err != nil {
		return nil, err
	}
	mc.touch(p.clock)
	containerID := mc.id

	workDir := "/workspace"
	if dir != "" && !strings.Contains(dir, "..") && !strings.HasPrefix(dir, "/") {
		workDir = "/workspace/" + dir
	}
	execCfg := container.ExecOptions{
		Cmd:          []string{"bash", "-lc", command},
		WorkingDir:   workDir,
		AttachStdout: true,
		AttachStderr: true,
		Env:          devContainerEnv(proxyToken),
	}
	created, err := p.cli.ContainerExecCreate(ctx, containerID, execCfg)
	if err != nil {
		p.dropDevContainer(ctx, exerciseID, mc)
		return nil, fmt.Errorf("create command exec in exercise %s: %w", exerciseID, err)
	}
	attached, err := p.cli.ContainerExecAttach(ctx, created.ID, container.ExecAttachOptions{})
	if err != nil {
		p.dropDevContainer(ctx, exerciseID, mc)
		return nil, fmt.Errorf("attach command exec in exercise %s: %w", exerciseID, err)
	}
	defer attached.Close()

	var totalBytes int64
	outW := &callbackWriter{channel: "stdout", limit: maxLogBytes, written: &totalBytes, fn: onOutput}
	errW := &callbackWriter{channel: "stderr", limit: maxLogBytes, written: &totalBytes, fn: onOutput}

	copyDone := make(chan error, 1)
	go func() {
		_, cpErr := stdcopy.StdCopy(outW, errW, attached.Reader)
		copyDone <- cpErr
	}()

	select {
	case <-ctx.Done():
		// Close the hijacked exec connection, then wait for the child reader to exit.
		attached.Close()
		<-copyDone
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return &CommandResult{State: "TIMEOUT", ExitCode: 124}, nil
		}
		return &CommandResult{State: "CANCELLED", ExitCode: 130}, nil
	case cpErr := <-copyDone:
		if ctx.Err() != nil {
			if errors.Is(ctx.Err(), context.DeadlineExceeded) {
				return &CommandResult{State: "TIMEOUT", ExitCode: 124}, nil
			}
			return &CommandResult{State: "CANCELLED", ExitCode: 130}, nil
		}
		if cpErr != nil {
			return nil, fmt.Errorf("read command output in exercise %s: %w", exerciseID, cpErr)
		}
	}

	inspect, err := p.cli.ContainerExecInspect(context.Background(), created.ID)
	if err != nil {
		return &CommandResult{State: "ERROR", ExitCode: -1}, fmt.Errorf("inspect command exec in exercise %s: %w", exerciseID, err)
	}
	return &CommandResult{State: "EXITED", ExitCode: int32(inspect.ExitCode)}, nil
}

func (p *DockerPool) AttachTerminal(
	ctx context.Context,
	exerciseID, problemID, wsDir string,
	cols, rows uint32,
	proxyToken string,
) (TerminalHandle, error) {
	mc, err := p.ensureDevContainer(ctx, exerciseID, problemID, wsDir)
	if err != nil {
		return nil, err
	}
	mc.touch(p.clock)
	containerID := mc.id

	if cols == 0 {
		cols = 80
	}
	if rows == 0 {
		rows = 24
	}
	execCfg := container.ExecOptions{
		Cmd:          []string{"bash", "-i"},
		WorkingDir:   "/workspace",
		Tty:          true,
		AttachStdin:  true,
		AttachStdout: true,
		AttachStderr: true,
		Env:          append(devContainerEnv(proxyToken), "TERM=xterm-256color"),
	}
	created, err := p.cli.ContainerExecCreate(ctx, containerID, execCfg)
	if err != nil {
		p.dropDevContainer(ctx, exerciseID, mc)
		return nil, fmt.Errorf("create terminal exec in exercise %s: %w", exerciseID, err)
	}
	attached, err := p.cli.ContainerExecAttach(ctx, created.ID, container.ExecAttachOptions{Tty: true})
	if err != nil {
		p.dropDevContainer(ctx, exerciseID, mc)
		return nil, fmt.Errorf("attach terminal exec in exercise %s: %w", exerciseID, err)
	}
	if err := p.cli.ContainerExecResize(ctx, created.ID, container.ResizeOptions{Height: uint(rows), Width: uint(cols)}); err != nil {
		attached.Close()
		return nil, fmt.Errorf("resize terminal exec in exercise %s: %w", exerciseID, err)
	}

	term := &dockerTerminal{
		cli:     p.cli,
		execID:  created.ID,
		conn:    attached.Conn,
		reader:  attached.Reader,
		closeFn: attached.Close,
		mc:      mc,
		clock:   p.clock,
		done:    make(chan struct{}),
	}
	go term.watchContext(ctx)
	return term, nil
}

func (p *DockerPool) EvictExercise(ctx context.Context, exerciseID string) {
	p.mu.Lock()
	tc := p.testPool[exerciseID]
	dc := p.devPool[exerciseID]
	delete(p.testPool, exerciseID)
	delete(p.devPool, exerciseID)
	p.mu.Unlock()
	for _, mc := range []*managedContainer{tc, dc} {
		if err := p.destroyContainer(ctx, mc); err != nil {
			log.Printf("evict exercise %s: %v", exerciseID, err)
		}
	}
}

// Close is idempotent, stops the reaper, and waits for it to exit before releasing Docker resources.
func (p *DockerPool) Close(ctx context.Context) {
	p.closeOnce.Do(func() {
		p.mu.Lock()
		p.closed = true
		close(p.stopCh)
		var all []*managedContainer
		for k, v := range p.testPool {
			all = append(all, v)
			delete(p.testPool, k)
		}
		for k, v := range p.devPool {
			all = append(all, v)
			delete(p.devPool, k)
		}
		p.mu.Unlock()

		<-p.reaperDone
		for _, mc := range all {
			if err := p.destroyContainer(ctx, mc); err != nil {
				log.Printf("close docker pool: %v", err)
			}
		}
		p.cleanupManagedContainers(ctx)
		if err := p.cli.Close(); err != nil {
			log.Printf("close docker client: %v", err)
		}
	})
}

func (p *DockerPool) ensureTestContainer(ctx context.Context, exerciseID, problemID string) (*managedContainer, error) {
	return p.ensureContainer(ctx, "test", exerciseID, func() (*managedContainer, error) {
		return p.createTestContainer(ctx, exerciseID, problemID)
	})
}

func (p *DockerPool) ensureDevContainer(ctx context.Context, exerciseID, problemID, wsDir string) (*managedContainer, error) {
	return p.ensureContainer(ctx, "dev", exerciseID, func() (*managedContainer, error) {
		return p.createDevContainer(ctx, exerciseID, problemID, wsDir)
	})
}

// ensureContainer returns the existing container for an exercise or coordinates a single creation
// among concurrent callers so a duplicate create can never leak a node semaphore slot.
func (p *DockerPool) ensureContainer(
	ctx context.Context,
	kind, exerciseID string,
	create func() (*managedContainer, error),
) (*managedContainer, error) {
	key := creationKey(kind, exerciseID)
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return nil, fmt.Errorf("docker pool is closed")
	}
	if mc := p.pool(kind)[exerciseID]; mc != nil {
		mc.touch(p.clock)
		p.mu.Unlock()
		return mc, nil
	}
	if pending := p.creating[key]; pending != nil {
		pending.waiters++
		p.mu.Unlock()
		select {
		case <-pending.done:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		if pending.mc != nil {
			return pending.mc, nil
		}
		return nil, pending.err
	}
	pending := &containerCreation{done: make(chan struct{})}
	p.creating[key] = pending
	p.mu.Unlock()

	mc, err := create()

	p.mu.Lock()
	delete(p.creating, key)
	discard := err == nil && mc != nil && p.closed
	if discard {
		// Publish the close failure before waking waiters so none receives a container that is being destroyed.
		pending.mc, pending.err = nil, fmt.Errorf("docker pool is closed")
	} else {
		pending.mc, pending.err = mc, err
	}
	close(pending.done)
	if err == nil && mc != nil && !discard {
		p.pool(kind)[exerciseID] = mc
	}
	p.mu.Unlock()

	if discard {
		if rmErr := p.destroyContainer(context.Background(), mc); rmErr != nil {
			log.Printf("discard container created during close: %v", rmErr)
		}
		return nil, fmt.Errorf("docker pool is closed")
	}
	return mc, err
}

func (p *DockerPool) pool(kind string) map[string]*managedContainer {
	if kind == "dev" {
		return p.devPool
	}
	return p.testPool
}

func (p *DockerPool) createTestContainer(ctx context.Context, exerciseID, problemID string) (*managedContainer, error) {
	if err := p.acquireSlot(ctx); err != nil {
		return nil, fmt.Errorf("acquire node slot for exercise %s: %w", exerciseID, err)
	}
	sockDir := filepath.Join(p.cfg.DataDir, "sockets", "test-"+exerciseID)
	if err := os.RemoveAll(sockDir); err != nil {
		p.releaseSlot()
		return nil, fmt.Errorf("clean test socket dir %s: %w", sockDir, err)
	}
	if err := os.MkdirAll(sockDir, 0o777); err != nil {
		p.releaseSlot()
		return nil, fmt.Errorf("create test socket dir %s: %w", sockDir, err)
	}
	sockPath := filepath.Join(sockDir, "test.sock")

	testCfg, testHostCfg, err := p.buildTestContainerSpecForProblem(exerciseID, problemID, sockDir)
	if err != nil {
		p.releaseSlot()
		return nil, fmt.Errorf("build test container spec: %w", err)
	}
	resp, err := p.cli.ContainerCreate(ctx, testCfg, testHostCfg, nil, nil, "")
	if err != nil {
		p.releaseSlot()
		return nil, fmt.Errorf("create test container: %w", err)
	}
	mc := &managedContainer{
		id:       resp.ID,
		kind:     "test",
		sockDir:  sockDir,
		sockPath: sockPath,
	}
	mc.touch(p.clock)
	if err := p.cli.ContainerStart(ctx, resp.ID, container.StartOptions{}); err != nil {
		p.discardContainer(mc)
		return nil, fmt.Errorf("start test container: %w", err)
	}
	// Wait briefly for HotTestDaemon Unix socket to become ready (~300-600ms once on first run)
	if err := p.waitForTestSocket(ctx, sockPath); err != nil {
		p.discardContainer(mc)
		return nil, fmt.Errorf("wait for hot test daemon: %w", err)
	}
	return mc, nil
}

func (p *DockerPool) createDevContainer(ctx context.Context, exerciseID, problemID, wsDir string) (*managedContainer, error) {
	if err := p.ensureInternalNetwork(ctx); err != nil {
		return nil, err
	}
	if err := p.acquireSlot(ctx); err != nil {
		return nil, fmt.Errorf("acquire node slot for exercise %s: %w", exerciseID, err)
	}
	sockDir := filepath.Join(p.cfg.DataDir, "sockets", "dev-"+exerciseID)
	cacheDir := filepath.Join(p.cfg.DataDir, "cache")
	if err := os.MkdirAll(sockDir, 0o755); err != nil {
		p.releaseSlot()
		return nil, fmt.Errorf("create dev socket dir %s: %w", sockDir, err)
	}
	if err := os.MkdirAll(cacheDir, 0o755); err != nil {
		p.releaseSlot()
		return nil, fmt.Errorf("create dev cache dir %s: %w", cacheDir, err)
	}
	proxySock := filepath.Join(sockDir, "proxy.sock")
	bridge, err := p.startProxyBridge(proxySock, exerciseID)
	if err != nil {
		p.releaseSlot()
		return nil, fmt.Errorf("start proxy bridge: %w", err)
	}

	netCfg := &network.NetworkingConfig{
		EndpointsConfig: map[string]*network.EndpointSettings{
			p.cfg.InternalNetwork: {},
		},
	}
	devCfg, devHostCfg := p.buildDevContainerSpecForProblem(exerciseID, problemID, wsDir, cacheDir, sockDir)
	resp, err := p.cli.ContainerCreate(ctx, devCfg, devHostCfg, netCfg, nil, "")
	if err != nil {
		bridge.Close()
		p.releaseSlot()
		return nil, fmt.Errorf("create dev container: %w", err)
	}
	mc := &managedContainer{
		id:          resp.ID,
		kind:        "dev",
		sockDir:     sockDir,
		sockPath:    proxySock,
		proxyBridge: bridge,
	}
	mc.touch(p.clock)
	if err := p.cli.ContainerStart(ctx, resp.ID, container.StartOptions{}); err != nil {
		p.discardContainer(mc)
		return nil, fmt.Errorf("start dev container: %w", err)
	}
	return mc, nil
}

// discardContainer removes a container that never entered the pool.
func (p *DockerPool) discardContainer(mc *managedContainer) {
	if err := p.destroyContainer(context.Background(), mc); err != nil {
		log.Printf("discard container %s: %v", mc.id, err)
	}
}

func (p *DockerPool) ensureInternalNetwork(ctx context.Context) error {
	netName := strings.TrimSpace(p.cfg.InternalNetwork)
	if netName == "" {
		return fmt.Errorf("internal network name is required")
	}
	if netName == "none" {
		return nil
	}
	netCli := p.netCli
	if netCli == nil && p.cli != nil {
		netCli = p.cli
	}
	if netCli == nil {
		return fmt.Errorf("docker network client unavailable")
	}

	p.netMu.Lock()
	defer p.netMu.Unlock()

	info, err := netCli.NetworkInspect(ctx, netName, network.InspectOptions{})
	if err == nil {
		if !info.Internal {
			return fmt.Errorf("docker network %q exists with internal=false; refusing to attach dev container", netName)
		}
		return nil
	}
	if !client.IsErrNotFound(err) {
		return fmt.Errorf("inspect internal network %q: %w", netName, err)
	}

	_, createErr := netCli.NetworkCreate(ctx, netName, network.CreateOptions{
		Driver:   "bridge",
		Internal: true,
		Labels:   map[string]string{labelManaged: "true"},
	})
	if createErr != nil {
		// Handle concurrent creation by another process/goroutine
		if retryInfo, inspectErr := netCli.NetworkInspect(ctx, netName, network.InspectOptions{}); inspectErr == nil {
			if !retryInfo.Internal {
				return fmt.Errorf("docker network %q exists with internal=false; refusing to attach dev container", netName)
			}
			return nil
		}
		return fmt.Errorf("create internal network %q: %w", netName, createErr)
	}
	return nil
}

func (p *DockerPool) containerResources(problemID, kind string) container.Resources {
	cpus := 1.0
	memMiB := int64(768)
	pids := int64(128)
	if kind == "dev" {
		memMiB = 1024
		pids = 256
	}
	if p.cfg.LookupRuntime != nil && problemID != "" {
		if lim, ok := p.cfg.LookupRuntime(problemID); ok {
			if lim.CPUs > 0 {
				cpus = lim.CPUs
			}
			if lim.MemoryMiB > 0 {
				memMiB = lim.MemoryMiB
			}
			if lim.PIDs > 0 {
				pids = lim.PIDs
			}
		}
	}
	return container.Resources{
		Memory:    memMiB * 1024 * 1024,
		NanoCPUs:  int64(cpus * 1_000_000_000),
		PidsLimit: &pids,
	}
}

func (p *DockerPool) buildTestContainerSpec(exerciseID, sockDir string) (*container.Config, *container.HostConfig, error) {
	return p.buildTestContainerSpecForProblem(exerciseID, "", sockDir)
}

func (p *DockerPool) buildTestContainerSpecForProblem(exerciseID, problemID, sockDir string) (*container.Config, *container.HostConfig, error) {
	problemsDir := strings.TrimSpace(p.cfg.ProblemsDir)
	if problemsDir == "" {
		return nil, nil, fmt.Errorf("problems directory is required for offline hot-test container")
	}
	absProblems, err := filepath.Abs(problemsDir)
	if err != nil {
		return nil, nil, fmt.Errorf("resolve problems directory %q: %w", problemsDir, err)
	}
	info, err := os.Stat(absProblems)
	if err != nil {
		return nil, nil, fmt.Errorf("stat problems directory %q: %w", absProblems, err)
	}
	if !info.IsDir() {
		return nil, nil, fmt.Errorf("problems path %q is not a directory", absProblems)
	}

	ccfg := &container.Config{
		Image: p.cfg.RunnerImage,
		User:  p.cfg.ContainerUser,
		Labels: map[string]string{
			labelManaged:  "true",
			labelExercise: exerciseID,
			labelKind:     "test",
		},
	}
	hcfg := &container.HostConfig{
		NetworkMode: "none",
		Resources:   p.containerResources(problemID, "test"),
		CapDrop:     []string{"ALL"},
		SecurityOpt: []string{"no-new-privileges:true"},
		Mounts: []mount.Mount{
			{Type: mount.TypeBind, Source: sockDir, Target: "/run/codecraft"},
			{Type: mount.TypeBind, Source: absProblems, Target: "/opt/problems", ReadOnly: true},
		},
	}
	return ccfg, hcfg, nil
}

func (p *DockerPool) buildDevContainerSpec(exerciseID, wsDir, cacheDir, sockDir string) (*container.Config, *container.HostConfig) {
	return p.buildDevContainerSpecForProblem(exerciseID, "", wsDir, cacheDir, sockDir)
}

func (p *DockerPool) buildDevContainerSpecForProblem(exerciseID, problemID, wsDir, cacheDir, sockDir string) (*container.Config, *container.HostConfig) {
	devImage := p.cfg.DevImage
	if devImage == "" {
		devImage = p.cfg.RunnerImage
	}
	ccfg := &container.Config{
		Image:      devImage,
		User:       p.cfg.ContainerUser,
		Cmd:        devContainerEntrypointCmd(),
		WorkingDir: "/workspace",
		Labels: map[string]string{
			labelManaged:  "true",
			labelExercise: exerciseID,
			labelKind:     "dev",
		},
	}
	hcfg := &container.HostConfig{
		NetworkMode: container.NetworkMode(p.cfg.InternalNetwork),
		Resources:   p.containerResources(problemID, "dev"),
		CapDrop:     []string{"ALL"},
		SecurityOpt: []string{"no-new-privileges:true"},
		Mounts: []mount.Mount{
			{Type: mount.TypeBind, Source: wsDir, Target: "/workspace"},
			{Type: mount.TypeBind, Source: cacheDir, Target: "/cache"},
			{Type: mount.TypeBind, Source: sockDir, Target: "/run/codecraft"},
		},
	}
	return ccfg, hcfg
}

func (p *DockerPool) removeTestContainer(ctx context.Context, exerciseID string, mc *managedContainer) {
	p.mu.Lock()
	if cur, ok := p.testPool[exerciseID]; ok && cur == mc {
		delete(p.testPool, exerciseID)
	}
	p.mu.Unlock()
	if err := p.destroyContainer(ctx, mc); err != nil {
		log.Printf("remove test container for exercise %s: %v", exerciseID, err)
	}
}

// dropDevContainer removes a dead dev container handle so the next command/terminal recreates it.
func (p *DockerPool) dropDevContainer(ctx context.Context, exerciseID string, mc *managedContainer) {
	p.mu.Lock()
	if cur, ok := p.devPool[exerciseID]; ok && cur == mc {
		delete(p.devPool, exerciseID)
	}
	p.mu.Unlock()
	if err := p.destroyContainer(ctx, mc); err != nil {
		log.Printf("drop dev container for exercise %s: %v", exerciseID, err)
	}
}

// destroyContainer removes a container and releases its node semaphore slot only after the
// removal is confirmed (success or already-not-found). The returned error is wrapped.
func (p *DockerPool) destroyContainer(ctx context.Context, mc *managedContainer) error {
	if mc == nil {
		return nil
	}
	if mc.proxyBridge != nil {
		mc.proxyBridge.Close()
	}
	rmCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if err := p.cli.ContainerRemove(rmCtx, mc.id, container.RemoveOptions{Force: true}); err != nil && !client.IsErrNotFound(err) {
		return fmt.Errorf("remove container %s: %w", mc.id, err)
	}
	if mc.sockDir != "" {
		if err := os.RemoveAll(mc.sockDir); err != nil {
			log.Printf("remove socket dir %s: %v", mc.sockDir, err)
		}
	}
	mc.releaseSlot(p)
	return nil
}

func (p *DockerPool) cleanupManagedContainers(ctx context.Context) {
	args := filters.NewArgs(filters.Arg("label", labelManaged+"=true"))
	list, err := p.cli.ContainerList(ctx, container.ListOptions{All: true, Filters: args})
	if err != nil {
		log.Printf("list managed containers: %v", err)
		return
	}
	for _, c := range list {
		if err := p.cli.ContainerRemove(ctx, c.ID, container.RemoveOptions{Force: true}); err != nil && !client.IsErrNotFound(err) {
			log.Printf("remove orphan container %s: %v", c.ID, err)
		}
	}
}

func (p *DockerPool) reaperLoop() {
	defer close(p.reaperDone)
	ticker := time.NewTicker(1 * time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-p.stopCh:
			return
		case <-ticker.C:
			p.evictIdle()
		}
	}
}

func (p *DockerPool) evictIdle() {
	var stale []*managedContainer
	p.mu.Lock()
	for id, mc := range p.testPool {
		if mc.idleFor(p.clock) > idleTTL {
			stale = append(stale, mc)
			delete(p.testPool, id)
		}
	}
	for id, mc := range p.devPool {
		if mc.idleFor(p.clock) > idleTTL {
			stale = append(stale, mc)
			delete(p.devPool, id)
		}
	}
	p.mu.Unlock()
	for _, mc := range stale {
		if err := p.destroyContainer(context.Background(), mc); err != nil {
			log.Printf("evict idle container %s: %v", mc.id, err)
		}
	}
}

func (p *DockerPool) acquireSlot(ctx context.Context) error {
	select {
	case p.sem <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (p *DockerPool) releaseSlot() {
	select {
	case <-p.sem:
	default:
	}
}

func sendUnixTestRequest(
	ctx context.Context,
	sockPath, problemID, target string,
	timeoutSec int,
	files map[string][]byte,
) (*TestResult, error) {
	var d net.Dialer
	conn, err := d.DialContext(ctx, "unix", sockPath)
	if err != nil {
		return nil, fmt.Errorf("dial hot test socket: %w", err)
	}
	defer conn.Close()
	return sendTestRequestOnConn(ctx, conn, problemID, target, timeoutSec, files)
}

func sendTestRequestOnConn(
	ctx context.Context,
	conn net.Conn,
	problemID, target string,
	timeoutSec int,
	files map[string][]byte,
) (*TestResult, error) {
	stopWatch := make(chan struct{})
	defer close(stopWatch)
	// Abort a blocked read/write immediately on cancellation (StopExecution) instead of
	// waiting for the socket deadline.
	go func() {
		select {
		case <-ctx.Done():
			_ = conn.Close()
		case <-stopWatch:
		}
	}()
	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	} else {
		_ = conn.SetDeadline(time.Now().Add(time.Duration(timeoutSec+10) * time.Second))
	}

	header, err := json.Marshal(map[string]any{
		"problemId":      problemID,
		"target":         target,
		"timeoutSeconds": timeoutSec,
		"fileCount":      len(files),
	})
	if err != nil {
		return nil, fmt.Errorf("encode test request header: %w", err)
	}
	bw := bufio.NewWriter(conn)
	if err := writeLenBytes(bw, header); err != nil {
		return nil, fmt.Errorf("write test request header: %w", err)
	}
	for rel, content := range files {
		if err := writeLenBytes(bw, []byte(rel)); err != nil {
			return nil, fmt.Errorf("write test file name %q: %w", rel, err)
		}
		if err := writeLenBytes(bw, content); err != nil {
			return nil, fmt.Errorf("write test file %q: %w", rel, err)
		}
	}
	if err := bw.Flush(); err != nil {
		return nil, fmt.Errorf("flush test request: %w", err)
	}
	if err := ctx.Err(); err != nil {
		return nil, fmt.Errorf("send test request: %w", err)
	}

	var respLen uint32
	if err := binary.Read(conn, binary.BigEndian, &respLen); err != nil {
		return nil, fmt.Errorf("read test response header: %w", err)
	}
	if respLen == 0 || respLen > 4*1024*1024 {
		return nil, fmt.Errorf("invalid test response length: %d", respLen)
	}
	buf := make([]byte, respLen)
	if _, err := io.ReadFull(conn, buf); err != nil {
		return nil, fmt.Errorf("read test response body: %w", err)
	}
	var res TestResult
	if err := json.Unmarshal(buf, &res); err != nil {
		return nil, fmt.Errorf("decode test result: %w", err)
	}
	return &res, nil
}

func writeLenBytes(w io.Writer, b []byte) error {
	if err := binary.Write(w, binary.BigEndian, uint32(len(b))); err != nil {
		return err
	}
	_, err := w.Write(b)
	return err
}

func waitForSocket(ctx context.Context, sockPath string, maxWait time.Duration) error {
	deadline := time.Now().Add(maxWait)
	for time.Now().Before(deadline) {
		if conn, err := net.DialTimeout("unix", sockPath, 200*time.Millisecond); err == nil {
			_ = conn.Close()
			return nil
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(50 * time.Millisecond):
		}
	}
	return fmt.Errorf("timed out waiting for HotTestDaemon socket %s", sockPath)
}

const (
	containerProxySockPath = "/run/codecraft/proxy.sock"
	containerProxyHTTPPort = "18080"
	containerProxyBaseURL  = "http://127.0.0.1:" + containerProxyHTTPPort
)

const devProxyRelayJavaSource = `import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

public class ProxyRelay {
  public static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 18080;
    String sock = args.length > 1 ? args[1] : "/run/codecraft/proxy.sock";
    var uds = UnixDomainSocketAddress.of(sock);
    var ss = ServerSocketChannel.open();
    ss.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
    while (true) {
      SocketChannel client = ss.accept();
      Thread.startVirtualThread(() -> handle(client, uds));
    }
  }

  static void handle(SocketChannel client, UnixDomainSocketAddress uds) {
    try (client; SocketChannel upstream = SocketChannel.open(uds)) {
      Thread reqPump = Thread.startVirtualThread(() -> {
        try {
          pump(client, upstream);
          upstream.shutdownOutput();
        } catch (IOException ignored) {
          closeQuiet(upstream);
        }
      });
      pump(upstream, client);
      closeQuiet(client);
      reqPump.join();
    } catch (Exception ignored) {
    }
  }

  static void pump(SocketChannel src, SocketChannel dst) throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(8192);
    while (src.read(buf) != -1) {
      buf.flip();
      while (buf.hasRemaining()) {
        dst.write(buf);
      }
      buf.clear();
    }
  }

  static void closeQuiet(SocketChannel ch) {
    try { ch.close(); } catch (IOException ignored) {}
  }
}`

func devContainerEntrypointCmd() []string {
	script := fmt.Sprintf(
		"if command -v java >/dev/null 2>&1; then\n"+
			"  cat <<'EOF' > /tmp/ProxyRelay.java\n%s\nEOF\n"+
			"  java -Xmx64m /tmp/ProxyRelay.java %s %s >/tmp/proxy-relay.log 2>&1 &\n"+
			"fi\n"+
			"exec sleep infinity",
		devProxyRelayJavaSource, containerProxyHTTPPort, containerProxySockPath,
	)
	return []string{"sh", "-c", script}
}

// devContainerEnv constructs container exec environment variables for the Host LLM Proxy.
// Real provider API keys never enter containers; only the short-lived HMAC proxyToken is injected.
// Clients can use UDS (CODECRAFT_LLM_PROXY_SOCK) or standard OPENAI_BASE_URL / ANTHROPIC_BASE_URL conventions.
func devContainerEnv(proxyToken string) []string {
	env := []string{
		"MAVEN_OPTS=-Dmaven.repo.local=/cache/m2",
		"CODECRAFT_LLM_PROXY_SOCK=" + containerProxySockPath,
		"CODECRAFT_LLM_PROXY_BASE_URL=" + containerProxyBaseURL,
	}
	if proxyToken != "" {
		env = append(env,
			"OPENAI_API_KEY="+proxyToken,
			"OPENAI_BASE_URL="+containerProxyBaseURL+"/v1",
			"ANTHROPIC_API_KEY="+proxyToken,
			"ANTHROPIC_BASE_URL="+containerProxyBaseURL,
			"CODECRAFT_LLM_PROXY_TOKEN="+proxyToken,
		)
	}
	return env
}

type callbackWriter struct {
	channel string
	limit   int64
	written *int64
	fn      func(string, []byte)
}

func (w *callbackWriter) Write(p []byte) (int, error) {
	if w.fn != nil && *w.written < w.limit {
		rem := w.limit - *w.written
		take := int64(len(p))
		if take > rem {
			take = rem
		}
		if take > 0 {
			cp := make([]byte, take)
			copy(cp, p[:take])
			*w.written += take
			w.fn(w.channel, cp)
		}
	}
	return len(p), nil
}

type dockerTerminal struct {
	cli     dockerClient
	execID  string
	conn    net.Conn
	reader  *bufio.Reader
	closeFn func()
	mc      *managedContainer
	clock   Clock
	done    chan struct{}
	once    sync.Once
}

func (t *dockerTerminal) touch() {
	if t.mc != nil && t.clock != nil {
		t.mc.touch(t.clock)
	}
}

func (t *dockerTerminal) Read(p []byte) (int, error) {
	t.touch()
	return t.reader.Read(p)
}

func (t *dockerTerminal) Write(p []byte) (int, error) {
	t.touch()
	return t.conn.Write(p)
}

// Close terminates the exec I/O and is safe to call multiple times; it unblocks the reader and
// any goroutine waiting on watchContext.
func (t *dockerTerminal) Close() error {
	t.once.Do(func() {
		if t.closeFn != nil {
			t.closeFn()
		}
		close(t.done)
	})
	return nil
}

// watchContext closes the terminal when the gRPC stream context is cancelled, unblocking Read.
func (t *dockerTerminal) watchContext(ctx context.Context) {
	select {
	case <-ctx.Done():
		_ = t.Close()
	case <-t.done:
	}
}

func (t *dockerTerminal) Resize(ctx context.Context, cols, rows uint32) error {
	if err := t.cli.ContainerExecResize(ctx, t.execID, container.ResizeOptions{Height: uint(rows), Width: uint(cols)}); err != nil {
		return fmt.Errorf("resize terminal %s: %w", t.execID, err)
	}
	return nil
}

func (t *dockerTerminal) WaitExit(ctx context.Context) int32 {
	inspect, err := t.cli.ContainerExecInspect(ctx, t.execID)
	if err != nil {
		return -1
	}
	return int32(inspect.ExitCode)
}
