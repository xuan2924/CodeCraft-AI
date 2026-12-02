package runner

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	dockertypes "github.com/docker/docker/api/types"
	"github.com/docker/docker/api/types/container"
	"github.com/docker/docker/api/types/filters"
	"github.com/docker/docker/api/types/network"
	ocispec "github.com/opencontainers/image-spec/specs-go/v1"
)

// fakeClock is a controllable Clock for deterministic idle-eviction tests.
type fakeClock struct {
	mu  sync.Mutex
	now time.Time
}

func newFakeClock(now time.Time) *fakeClock { return &fakeClock{now: now} }

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) Advance(d time.Duration) {
	c.mu.Lock()
	c.now = c.now.Add(d)
	c.mu.Unlock()
}

// fakeDockerClient is a scriptable dockerClient used to test pool lifecycle without Docker.
type fakeDockerClient struct {
	mu sync.Mutex

	createGate    chan struct{}
	onCreateStart chan struct{}
	createCalls   int
	nextID        int

	startErr  error
	removeErr error
	removed   []string

	listResult  []container.Summary
	listFilters filters.Args

	execCreateErr error
	execAttachFn  func(execID string) (dockertypes.HijackedResponse, error)
	attachStarted chan struct{}
	resizeErr     error
	inspect       container.ExecInspect
	inspectErr    error

	pingErr    error
	closeCalls int

	sockListeners map[string]net.Listener
	sockPaths     map[string]string
}

func (f *fakeDockerClient) Ping(context.Context) (dockertypes.Ping, error) {
	return dockertypes.Ping{}, f.pingErr
}

func (f *fakeDockerClient) ContainerCreate(
	_ context.Context, cfg *container.Config, hostConfig *container.HostConfig, _ *network.NetworkingConfig,
	_ *ocispec.Platform, _ string,
) (container.CreateResponse, error) {
	f.mu.Lock()
	f.createCalls++
	if f.onCreateStart != nil {
		select {
		case f.onCreateStart <- struct{}{}:
		default:
		}
	}
	gate := f.createGate
	f.mu.Unlock()
	if gate != nil {
		<-gate
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.nextID++
	id := "container-" + string(rune('0'+f.nextID))
	// Emulate the HotTestDaemon Unix socket for offline test containers so waitForSocket succeeds.
	if cfg != nil && cfg.Labels[labelKind] == "test" && hostConfig != nil {
		for _, m := range hostConfig.Mounts {
			if m.Target != "/run/codecraft" {
				continue
			}
			sockPath := filepath.Join(m.Source, "test.sock")
			ln, err := net.Listen("unix", sockPath)
			if err != nil {
				continue
			}
			if f.sockListeners == nil {
				f.sockListeners = make(map[string]net.Listener)
				f.sockPaths = make(map[string]string)
			}
			f.sockListeners[id] = ln
			f.sockPaths[id] = sockPath
			go func() {
				for {
					conn, acceptErr := ln.Accept()
					if acceptErr != nil {
						return
					}
					_ = conn.Close()
				}
			}()
		}
	}
	return container.CreateResponse{ID: id}, nil
}

func (f *fakeDockerClient) ContainerStart(context.Context, string, container.StartOptions) error {
	return f.startErr
}

func (f *fakeDockerClient) ContainerRemove(_ context.Context, containerID string, _ container.RemoveOptions) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.removeErr != nil {
		return f.removeErr
	}
	if ln := f.sockListeners[containerID]; ln != nil {
		_ = ln.Close()
		delete(f.sockListeners, containerID)
	}
	f.removed = append(f.removed, containerID)
	return nil
}

func (f *fakeDockerClient) ContainerList(_ context.Context, options container.ListOptions) ([]container.Summary, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.listFilters = options.Filters
	return f.listResult, nil
}

func (f *fakeDockerClient) ContainerExecCreate(context.Context, string, container.ExecOptions) (container.ExecCreateResponse, error) {
	if f.execCreateErr != nil {
		return container.ExecCreateResponse{}, f.execCreateErr
	}
	return container.ExecCreateResponse{ID: "exec-1"}, nil
}

func (f *fakeDockerClient) ContainerExecAttach(_ context.Context, execID string, _ container.ExecAttachOptions) (dockertypes.HijackedResponse, error) {
	if f.attachStarted != nil {
		select {
		case f.attachStarted <- struct{}{}:
		default:
		}
	}
	if f.execAttachFn != nil {
		return f.execAttachFn(execID)
	}
	return dockertypes.HijackedResponse{}, errors.New("attach not configured")
}

func (f *fakeDockerClient) ContainerExecResize(context.Context, string, container.ResizeOptions) error {
	return f.resizeErr
}

func (f *fakeDockerClient) ContainerExecInspect(context.Context, string) (container.ExecInspect, error) {
	return f.inspect, f.inspectErr
}

func (f *fakeDockerClient) Close() error {
	f.mu.Lock()
	f.closeCalls++
	for id, ln := range f.sockListeners {
		_ = ln.Close()
		delete(f.sockListeners, id)
	}
	f.mu.Unlock()
	return nil
}

func (f *fakeDockerClient) NetworkInspect(context.Context, string, network.InspectOptions) (network.Inspect, error) {
	return network.Inspect{Name: "none", Internal: true}, nil
}

func (f *fakeDockerClient) NetworkCreate(context.Context, string, network.CreateOptions) (network.CreateResponse, error) {
	return network.CreateResponse{}, nil
}

func (f *fakeDockerClient) createCallCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.createCalls
}

func (f *fakeDockerClient) removedIDs() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.removed...)
}

func (f *fakeDockerClient) listFilterArgs() filters.Args {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.listFilters
}

func newTestDockerPool(t *testing.T, cli *fakeDockerClient, clock Clock, max int) *DockerPool {
	t.Helper()
	if max <= 0 {
		max = 4
	}
	p := &DockerPool{
		cfg: Config{
			DataDir:         t.TempDir(),
			ProblemsDir:     t.TempDir(),
			RunnerImage:     "codecraft-runner:test",
			DevImage:        "codecraft-runner:test",
			InternalNetwork: "none",
			MaxContainers:   max,
		},
		cli:        cli,
		netCli:     cli,
		clock:      clock,
		waitSocket: func(context.Context, string, time.Duration) error { return nil },
		startBridge: func(string, string, string, string) (*ProxyBridge, error) {
			return nil, nil
		},
		sem:        make(chan struct{}, max),
		stopCh:     make(chan struct{}),
		reaperDone: make(chan struct{}),
		testPool:   make(map[string]*managedContainer),
		devPool:    make(map[string]*managedContainer),
		creating:   make(map[string]*containerCreation),
	}
	go p.reaperLoop()
	t.Cleanup(func() { p.Close(context.Background()) })
	return p
}

func semaphoreLen(p *DockerPool) int { return len(p.sem) }

func TestEnsureTestContainerDedupesConcurrentCreationPerExercise(t *testing.T) {
	gate := make(chan struct{})
	createStarted := make(chan struct{}, 1)
	cli := &fakeDockerClient{createGate: gate, onCreateStart: createStarted}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 4)

	type result struct {
		mc  *managedContainer
		err error
	}
	results := make(chan result, 2)
	go func() {
		mc, err := p.ensureTestContainer(context.Background(), "ex-1", "cart-total")
		results <- result{mc, err}
	}()
	<-createStarted

	secondStarted := make(chan struct{})
	go func() {
		close(secondStarted)
		mc, err := p.ensureTestContainer(context.Background(), "ex-1", "cart-total")
		results <- result{mc, err}
	}()
	<-secondStarted
	// Wait until the second caller has registered as a waiter (deterministic, no sleeps).
	deadline := time.Now().Add(2 * time.Second)
	for {
		p.mu.Lock()
		_, waiting := p.creating[creationKey("test", "ex-1")]
		p.mu.Unlock()
		if waiting || time.Now().After(deadline) {
			break
		}
		time.Sleep(time.Millisecond)
	}

	close(gate)
	first := <-results
	second := <-results
	if first.err != nil || second.err != nil {
		t.Fatalf("ensureTestContainer errors: %v / %v", first.err, second.err)
	}
	if first.mc == nil || first.mc != second.mc {
		t.Fatalf("expected both callers to share one container handle, got %p and %p", first.mc, second.mc)
	}
	if got := cli.createCallCount(); got != 1 {
		t.Fatalf("expected exactly 1 ContainerCreate for concurrent ensure, got %d", got)
	}
}

func TestEnsureContainerCreationCompletingDuringCloseFailsWaitersAndDestroysContainer(t *testing.T) {
	gate := make(chan struct{})
	createStarted := make(chan struct{}, 1)
	cli := &fakeDockerClient{createGate: gate, onCreateStart: createStarted}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 2)

	type result struct {
		mc  *managedContainer
		err error
	}
	firstResult := make(chan result, 1)
	go func() {
		mc, err := p.ensureTestContainer(context.Background(), "ex-close-race", "cart-total")
		firstResult <- result{mc, err}
	}()
	<-createStarted

	secondResult := make(chan result, 1)
	go func() {
		mc, err := p.ensureTestContainer(context.Background(), "ex-close-race", "cart-total")
		secondResult <- result{mc, err}
	}()

	// Deterministically wait until the second caller is blocked on the shared creation.
	deadline := time.Now().Add(2 * time.Second)
	for {
		p.mu.Lock()
		pending := p.creating[creationKey("test", "ex-close-race")]
		waiters := 0
		if pending != nil {
			waiters = pending.waiters
		}
		p.mu.Unlock()
		if waiters >= 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("second ensureTestContainer caller never registered as a waiter")
		}
		time.Sleep(time.Millisecond)
	}

	closeDone := make(chan struct{})
	go func() {
		p.Close(context.Background())
		close(closeDone)
	}()
	deadline = time.Now().Add(2 * time.Second)
	for {
		p.mu.Lock()
		closed := p.closed
		p.mu.Unlock()
		if closed {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("pool did not enter closed state")
		}
		time.Sleep(time.Millisecond)
	}

	// Creation completes only after Close won the race.
	close(gate)
	first := <-firstResult
	second := <-secondResult
	<-closeDone

	if first.err == nil || second.err == nil {
		t.Fatalf("expected both callers to observe pool-closed error, got %v and %v", first.err, second.err)
	}
	if first.mc != nil || second.mc != nil {
		t.Fatalf("waiters must not receive a container that is being destroyed")
	}
	if got := cli.removedIDs(); len(got) != 1 {
		t.Fatalf("expected the discarded container to be destroyed, removed=%v", got)
	}
	if semaphoreLen(p) != 0 {
		t.Fatalf("expected node slot released after confirmed discard, held=%d", semaphoreLen(p))
	}
	if got := p.ActiveContainers(); got != 0 {
		t.Fatalf("discarded container must not enter the pool, active=%d", got)
	}
}

func TestEvictIdleUsesInjectedClockAndReleasesSlotAfterRemoval(t *testing.T) {
	now := time.Unix(1_700_000_000, 0)
	clock := newFakeClock(now)
	cli := &fakeDockerClient{}
	p := newTestDockerPool(t, cli, clock, 2)

	mc, err := p.ensureTestContainer(context.Background(), "ex-1", "cart-total")
	if err != nil {
		t.Fatalf("ensureTestContainer: %v", err)
	}
	if semaphoreLen(p) != 1 {
		t.Fatalf("expected 1 occupied slot after create, got %d", semaphoreLen(p))
	}

	clock.Advance(idleTTL - time.Minute)
	p.evictIdle()
	if got := p.ActiveContainers(); got != 1 {
		t.Fatalf("container must survive before idle TTL, active=%d", got)
	}

	clock.Advance(2 * time.Minute)
	p.evictIdle()
	if got := p.ActiveContainers(); got != 0 {
		t.Fatalf("expected idle container evicted after TTL, active=%d", got)
	}
	if removed := cli.removedIDs(); len(removed) != 1 || removed[0] != mc.id {
		t.Fatalf("expected container %q removed, got %v", mc.id, removed)
	}
	if semaphoreLen(p) != 0 {
		t.Fatalf("expected slot released after confirmed removal, held=%d", semaphoreLen(p))
	}
	if _, statErr := os.Stat(mc.sockDir); !os.IsNotExist(statErr) {
		t.Fatalf("expected socket dir %q cleaned up, stat err=%v", mc.sockDir, statErr)
	}
}

func TestEnsureContainerBlocksOnNodeSemaphoreAndRetriesAfterEviction(t *testing.T) {
	cli := &fakeDockerClient{}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 1)

	if _, err := p.ensureTestContainer(context.Background(), "ex-1", "cart-total"); err != nil {
		t.Fatalf("first ensureTestContainer: %v", err)
	}
	blockedCtx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
	defer cancel()
	if _, err := p.ensureTestContainer(blockedCtx, "ex-2", "cart-total"); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected second ensure to block on node semaphore until deadline, got %v", err)
	}

	p.EvictExercise(context.Background(), "ex-1")
	if semaphoreLen(p) != 0 {
		t.Fatalf("expected eviction to release slot, held=%d", semaphoreLen(p))
	}
	if _, err := p.ensureTestContainer(context.Background(), "ex-2", "cart-total"); err != nil {
		t.Fatalf("ensureTestContainer after slot release: %v", err)
	}
}

func TestDestroyContainerKeepsSlotWhenRemovalUnconfirmed(t *testing.T) {
	cli := &fakeDockerClient{removeErr: errors.New("docker remove failed")}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 1)

	if _, err := p.ensureTestContainer(context.Background(), "ex-1", "cart-total"); err != nil {
		t.Fatalf("ensureTestContainer: %v", err)
	}
	p.EvictExercise(context.Background(), "ex-1")
	if semaphoreLen(p) != 1 {
		t.Fatalf("slot must stay held until removal is confirmed, held=%d", semaphoreLen(p))
	}

	blockedCtx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	if _, err := p.ensureTestContainer(blockedCtx, "ex-2", "cart-total"); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected unconfirmed removal to keep node slot occupied, got %v", err)
	}
}

func TestCloseIsIdempotentAndWaitsForReaper(t *testing.T) {
	cli := &fakeDockerClient{}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 2)
	if _, err := p.ensureTestContainer(context.Background(), "ex-1", "cart-total"); err != nil {
		t.Fatalf("ensureTestContainer: %v", err)
	}

	p.Close(context.Background())
	p.Close(context.Background()) // must not panic on double close

	cli.mu.Lock()
	closeCalls := cli.closeCalls
	cli.mu.Unlock()
	if closeCalls != 1 {
		t.Fatalf("expected docker client closed exactly once, got %d", closeCalls)
	}
	select {
	case <-p.reaperDone:
	default:
		t.Fatalf("expected Close to wait for reaperLoop to exit")
	}
	if removed := cli.removedIDs(); len(removed) != 1 {
		t.Fatalf("expected pooled container removed on Close, got %v", removed)
	}
}

func TestCleanupManagedContainersSweepsByManagedLabel(t *testing.T) {
	cli := &fakeDockerClient{listResult: []container.Summary{{ID: "orphan-1"}, {ID: "orphan-2"}}}
	p := &DockerPool{cli: cli, clock: newFakeClock(time.Unix(1_700_000_000, 0))}

	p.cleanupManagedContainers(context.Background())

	if removed := cli.removedIDs(); len(removed) != 2 || removed[0] != "orphan-1" || removed[1] != "orphan-2" {
		t.Fatalf("expected both managed orphans removed, got %v", removed)
	}
	labels := cli.listFilterArgs().Get("label")
	if len(labels) != 1 || labels[0] != "codecraft.managed=true" {
		t.Fatalf("expected orphan sweep filtered by codecraft.managed=true, got %v", labels)
	}
}

func TestActiveTerminalIOKeepsContainerAlive(t *testing.T) {
	now := time.Unix(1_700_000_000, 0)
	clock := newFakeClock(now)
	clientSide, serverSide := net.Pipe()
	defer serverSide.Close()
	cli := &fakeDockerClient{
		execAttachFn: func(string) (dockertypes.HijackedResponse, error) {
			return dockertypes.HijackedResponse{Conn: clientSide, Reader: bufio.NewReader(clientSide)}, nil
		},
	}
	p := newTestDockerPool(t, cli, clock, 2)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	term, err := p.AttachTerminal(ctx, "ex-dev", "cart-total", t.TempDir(), 80, 24, "")
	if err != nil {
		t.Fatalf("AttachTerminal: %v", err)
	}
	defer term.Close()
	go func() { _, _ = io.Copy(io.Discard, serverSide) }()

	clock.Advance(idleTTL - time.Minute)
	if _, err := term.Write([]byte("x")); err != nil {
		t.Fatalf("terminal write: %v", err)
	}
	clock.Advance(2 * time.Minute) // past original TTL, still within TTL of last IO
	p.evictIdle()
	if p.ActiveContainers() != 1 {
		t.Fatalf("active PTY IO must renew lastUsed so dev container is not evicted")
	}

	clock.Advance(idleTTL + time.Minute)
	p.evictIdle()
	if p.ActiveContainers() != 0 {
		t.Fatalf("dev container must be evicted once PTY has been idle past TTL")
	}
}

func TestAttachTerminalCancellationClosesExecAndPropagatesResizeError(t *testing.T) {
	clientSide, serverSide := net.Pipe()
	defer serverSide.Close()
	cli := &fakeDockerClient{
		execAttachFn: func(string) (dockertypes.HijackedResponse, error) {
			return dockertypes.HijackedResponse{Conn: clientSide, Reader: bufio.NewReader(clientSide)}, nil
		},
	}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 2)
	ctx, cancel := context.WithCancel(context.Background())
	term, err := p.AttachTerminal(ctx, "ex-dev", "cart-total", t.TempDir(), 80, 24, "")
	if err != nil {
		t.Fatalf("AttachTerminal: %v", err)
	}
	cancel()

	readDone := make(chan error, 1)
	go func() {
		buf := make([]byte, 8)
		_, readErr := term.Read(buf)
		readDone <- readErr
	}()
	select {
	case readErr := <-readDone:
		if readErr == nil {
			t.Fatalf("expected terminal read to fail after exec connection closed")
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("terminal read stayed blocked after context cancellation")
	}
	if err := term.Close(); err != nil {
		t.Fatalf("terminal Close: %v", err)
	}

	cli.resizeErr = errors.New("resize rejected")
	if _, err := p.AttachTerminal(context.Background(), "ex-dev2", "cart-total", t.TempDir(), 80, 24, ""); err == nil {
		t.Fatalf("expected initial PTY resize failure to be propagated")
	}
}

func TestRunCommandCancellationWaitsForReaderAndReturnsCancelled(t *testing.T) {
	clientSide, serverSide := net.Pipe()
	defer serverSide.Close()
	attachStarted := make(chan struct{}, 1)
	cli := &fakeDockerClient{
		attachStarted: attachStarted,
		execAttachFn: func(string) (dockertypes.HijackedResponse, error) {
			return dockertypes.HijackedResponse{Conn: clientSide, Reader: bufio.NewReader(clientSide)}, nil
		},
	}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 2)
	ctx, cancel := context.WithCancel(context.Background())

	done := make(chan struct{})
	var res *CommandResult
	var runErr error
	go func() {
		defer close(done)
		res, runErr = p.RunCommand(ctx, "ex-dev", "cart-total", t.TempDir(), "sleep 100", "", "", nil)
	}()
	<-attachStarted
	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatalf("RunCommand did not return after context cancellation")
	}
	if runErr != nil {
		t.Fatalf("RunCommand returned error: %v", runErr)
	}
	if res == nil || res.State != "CANCELLED" {
		t.Fatalf("expected CANCELLED result, got %+v", res)
	}
}

func TestDeadDevContainerHandleIsDroppedWhenExecFails(t *testing.T) {
	cli := &fakeDockerClient{execCreateErr: errors.New("container is not running")}
	p := newTestDockerPool(t, cli, newFakeClock(time.Unix(1_700_000_000, 0)), 2)

	if _, err := p.RunCommand(context.Background(), "ex-dev", "cart-total", t.TempDir(), "ls", "", "", nil); err == nil {
		t.Fatalf("expected exec failure for a dead dev container")
	}
	if got := p.ActiveContainers(); got != 0 {
		t.Fatalf("expected dead dev container handle removed from devPool, active=%d", got)
	}
	if removed := cli.removedIDs(); len(removed) != 1 {
		t.Fatalf("expected dead dev container removed, got %v", removed)
	}
	if semaphoreLen(p) != 0 {
		t.Fatalf("expected node slot released after confirmed dev container removal, held=%d", semaphoreLen(p))
	}
}

func TestSendTestRequestStopsPromptlyOnContextCancel(t *testing.T) {
	clientSide, serverSide := net.Pipe()
	defer serverSide.Close()
	requestReceived := make(chan struct{})
	go func() {
		// Read the request but never respond: the client must abort the blocked response read.
		buf := make([]byte, 4)
		if _, err := io.ReadFull(serverSide, buf); err == nil {
			close(requestReceived)
			_, _ = io.Copy(io.Discard, serverSide)
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		_, err := sendTestRequestOnConn(ctx, clientSide, "cart-total", "BASE", 30,
			map[string][]byte{"A.java": []byte("class A {}")})
		done <- err
	}()
	select {
	case <-requestReceived:
	case <-time.After(2 * time.Second):
		t.Fatalf("test request was not written to the connection")
	}
	start := time.Now()
	cancel()
	select {
	case err := <-done:
		if err == nil {
			t.Fatalf("expected error after context cancellation")
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("sendTestRequestOnConn did not honor ctx.Done promptly")
	}
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Fatalf("sendTestRequestOnConn cancellation took %s", elapsed)
	}
}

var _ dockerClient = (*fakeDockerClient)(nil)
var _ Clock = (*fakeClock)(nil)
