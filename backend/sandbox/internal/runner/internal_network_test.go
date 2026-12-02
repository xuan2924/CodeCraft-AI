package runner

import (
	"context"
	"errors"
	"strings"
	"testing"

	cerrdefs "github.com/containerd/errdefs"
	"github.com/docker/docker/api/types/network"
)

type fakeNetworkClient struct {
	inspectFn func(ctx context.Context, id string, opts network.InspectOptions) (network.Inspect, error)
	createFn  func(ctx context.Context, name string, opts network.CreateOptions) (network.CreateResponse, error)
}

func (f *fakeNetworkClient) NetworkInspect(ctx context.Context, id string, opts network.InspectOptions) (network.Inspect, error) {
	return f.inspectFn(ctx, id, opts)
}

func (f *fakeNetworkClient) NetworkCreate(ctx context.Context, name string, opts network.CreateOptions) (network.CreateResponse, error) {
	return f.createFn(ctx, name, opts)
}

func TestEnsureInternalNetwork_CreatesInternalBridgeWhenMissing(t *testing.T) {
	var createdName string
	var createdOpts network.CreateOptions
	createCalls := 0

	fake := &fakeNetworkClient{
		inspectFn: func(_ context.Context, id string, _ network.InspectOptions) (network.Inspect, error) {
			return network.Inspect{}, cerrdefs.ErrNotFound.WithMessage("network " + id + " not found")
		},
		createFn: func(_ context.Context, name string, opts network.CreateOptions) (network.CreateResponse, error) {
			createCalls++
			createdName = name
			createdOpts = opts
			return network.CreateResponse{ID: "net-123"}, nil
		},
	}

	p := &DockerPool{
		cfg:    Config{InternalNetwork: "codecraft_sandbox_internal"},
		netCli: fake,
	}
	if err := p.ensureInternalNetwork(context.Background()); err != nil {
		t.Fatalf("ensureInternalNetwork failed: %v", err)
	}
	if createCalls != 1 {
		t.Fatalf("expected 1 NetworkCreate call, got %d", createCalls)
	}
	if createdName != "codecraft_sandbox_internal" {
		t.Fatalf("expected network name codecraft_sandbox_internal, got %q", createdName)
	}
	if !createdOpts.Internal {
		t.Fatalf("expected NetworkCreate Internal=true, got false")
	}
	if createdOpts.Driver != "bridge" {
		t.Fatalf("expected bridge driver, got %q", createdOpts.Driver)
	}
}

func TestEnsureInternalNetwork_ReusesExistingInternalNetwork(t *testing.T) {
	createCalls := 0
	fake := &fakeNetworkClient{
		inspectFn: func(_ context.Context, _ string, _ network.InspectOptions) (network.Inspect, error) {
			return network.Inspect{Name: "codecraft_sandbox_internal", Internal: true}, nil
		},
		createFn: func(_ context.Context, _ string, _ network.CreateOptions) (network.CreateResponse, error) {
			createCalls++
			return network.CreateResponse{}, nil
		},
	}

	p := &DockerPool{
		cfg:    Config{InternalNetwork: "codecraft_sandbox_internal"},
		netCli: fake,
	}
	if err := p.ensureInternalNetwork(context.Background()); err != nil {
		t.Fatalf("ensureInternalNetwork failed: %v", err)
	}
	if createCalls != 0 {
		t.Fatalf("expected 0 NetworkCreate calls when network already exists, got %d", createCalls)
	}
}

func TestEnsureInternalNetwork_RejectsNonInternalExistingNetwork(t *testing.T) {
	createCalls := 0
	fake := &fakeNetworkClient{
		inspectFn: func(_ context.Context, _ string, _ network.InspectOptions) (network.Inspect, error) {
			return network.Inspect{Name: "codecraft_sandbox_internal", Internal: false}, nil
		},
		createFn: func(_ context.Context, _ string, _ network.CreateOptions) (network.CreateResponse, error) {
			createCalls++
			return network.CreateResponse{}, nil
		},
	}

	p := &DockerPool{
		cfg:    Config{InternalNetwork: "codecraft_sandbox_internal"},
		netCli: fake,
	}
	err := p.ensureInternalNetwork(context.Background())
	if err == nil || !strings.Contains(err.Error(), "internal=false") {
		t.Fatalf("expected error rejecting internal=false network, got %v", err)
	}
	if createCalls != 0 {
		t.Fatalf("expected 0 NetworkCreate calls, got %d", createCalls)
	}
}

func TestEnsureInternalNetwork_HandlesConcurrentCreateRace(t *testing.T) {
	inspectCalls := 0
	fake := &fakeNetworkClient{
		inspectFn: func(_ context.Context, id string, _ network.InspectOptions) (network.Inspect, error) {
			inspectCalls++
			if inspectCalls == 1 {
				return network.Inspect{}, cerrdefs.ErrNotFound.WithMessage("missing")
			}
			return network.Inspect{Name: id, Internal: true}, nil
		},
		createFn: func(_ context.Context, _ string, _ network.CreateOptions) (network.CreateResponse, error) {
			return network.CreateResponse{}, errors.New("already exists")
		},
	}

	p := &DockerPool{
		cfg:    Config{InternalNetwork: "codecraft_sandbox_internal"},
		netCli: fake,
	}
	if err := p.ensureInternalNetwork(context.Background()); err != nil {
		t.Fatalf("expected concurrent race to recover via re-inspect, got %v", err)
	}
	if inspectCalls != 2 {
		t.Fatalf("expected 2 inspect calls, got %d", inspectCalls)
	}
}
