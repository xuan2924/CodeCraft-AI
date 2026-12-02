package runner

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"time"
)

const (
	maxProxyBodyBytes     = 32 << 20 // 32 MiB
	bridgeExerciseHeader  = "X-Proxy-Exercise-Id"
	bridgeSignatureHeader = "X-Proxy-Bridge-Sig"
)

// ProxyBridge exposes a local Unix domain socket mounted into a dev container and forwards
// HTTP requests to Java's /internal/llm-proxy without giving the container network access to host services.
type ProxyBridge struct {
	sockPath string
	server   *http.Server
	listener net.Listener
}

// SignBridgeExercise computes the base64url HMAC-SHA256 binding signature for exerciseID using rpcKey.
func SignBridgeExercise(exerciseID, rpcKey string) string {
	mac := hmac.New(sha256.New, []byte(rpcKey))
	_, _ = mac.Write([]byte(exerciseID))
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

// StartProxyBridge starts an HTTP server over a Unix domain socket bound to exerciseID and
// forwards requests to Java's /internal/llm-proxy with exercise binding headers and a 32MB body cap.
func StartProxyBridge(sockPath, javaInternalBaseURL, exerciseID, rpcKey string) (*ProxyBridge, error) {
	exerciseID = strings.TrimSpace(exerciseID)
	if exerciseID == "" {
		return nil, fmt.Errorf("start proxy bridge: exerciseID is required")
	}
	if javaInternalBaseURL == "" {
		javaInternalBaseURL = "http://127.0.0.1:8080"
	}
	targetBase, err := url.Parse(strings.TrimRight(javaInternalBaseURL, "/"))
	if err != nil {
		return nil, fmt.Errorf("parse java internal URL: %w", err)
	}
	if err := os.MkdirAll(filepath.Dir(sockPath), 0o755); err != nil {
		return nil, fmt.Errorf("mkdir proxy socket dir: %w", err)
	}
	if err := os.Remove(sockPath); err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("remove stale proxy socket: %w", err)
	}
	ln, err := net.Listen("unix", sockPath)
	if err != nil {
		return nil, fmt.Errorf("listen proxy unix socket: %w", err)
	}
	if err := os.Chmod(sockPath, 0o666); err != nil {
		_ = ln.Close()
		return nil, fmt.Errorf("chmod proxy unix socket: %w", err)
	}

	client := &http.Client{
		Timeout: 150 * time.Second,
		Transport: &http.Transport{
			MaxIdleConns:          16,
			IdleConnTimeout:       90 * time.Second,
			DisableCompression:    true,
			ForceAttemptHTTP2:     true,
			ResponseHeaderTimeout: 120 * time.Second,
		},
	}

	bridgeSig := ""
	if rpcKey != "" {
		bridgeSig = SignBridgeExercise(exerciseID, rpcKey)
	}

	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.ContentLength > maxProxyBodyBytes {
			http.Error(w, "request body exceeds 32MB", http.StatusRequestEntityTooLarge)
			return
		}
		tracker := &maxBytesTracker{rc: http.MaxBytesReader(w, r.Body, maxProxyBodyBytes)}
		upURL := targetBase.String() + "/internal/llm-proxy" + r.URL.Path
		if r.URL.RawQuery != "" {
			upURL += "?" + r.URL.RawQuery
		}
		upReq, err := http.NewRequestWithContext(r.Context(), r.Method, upURL, tracker)
		if err != nil {
			http.Error(w, "bad proxy request", http.StatusBadGateway)
			return
		}
		if r.ContentLength >= 0 {
			upReq.ContentLength = r.ContentLength
		}
		for _, h := range []string{"Content-Type", "Accept", "Authorization", "x-api-key", "anthropic-version", "X-Request-Id"} {
			if v := r.Header.Get(h); v != "" {
				upReq.Header.Set(h, v)
			}
		}
		// Always overwrite internal binding headers so container callers cannot spoof another exerciseId.
		upReq.Header.Set(bridgeExerciseHeader, exerciseID)
		if bridgeSig != "" {
			upReq.Header.Set(bridgeSignatureHeader, bridgeSig)
		} else {
			upReq.Header.Del(bridgeSignatureHeader)
		}

		resp, err := client.Do(upReq)
		if err != nil {
			var maxErr *http.MaxBytesError
			if tracker.exceeded.Load() || errors.As(err, &maxErr) {
				http.Error(w, "request body exceeds 32MB", http.StatusRequestEntityTooLarge)
				return
			}
			http.Error(w, "upstream proxy error", http.StatusBadGateway)
			return
		}
		defer resp.Body.Close()
		for k, vals := range resp.Header {
			for _, v := range vals {
				w.Header().Add(k, v)
			}
		}
		w.WriteHeader(resp.StatusCode)
		flusher, canFlush := w.(http.Flusher)
		buf := make([]byte, 8192)
		for {
			n, readErr := resp.Body.Read(buf)
			if n > 0 {
				if _, writeErr := w.Write(buf[:n]); writeErr != nil {
					break
				}
				if canFlush {
					flusher.Flush()
				}
			}
			if readErr != nil {
				break
			}
		}
	})

	srv := &http.Server{Handler: handler}
	go func() {
		_ = srv.Serve(ln)
	}()
	return &ProxyBridge{sockPath: sockPath, server: srv, listener: ln}, nil
}

// Close shuts down the Unix socket HTTP bridge and removes its socket file.
func (b *ProxyBridge) Close() {
	if b == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	_ = b.server.Shutdown(ctx)
	_ = b.listener.Close()
	_ = os.Remove(b.sockPath)
}

type maxBytesTracker struct {
	rc       io.ReadCloser
	exceeded atomic.Bool
}

func (m *maxBytesTracker) Read(p []byte) (int, error) {
	n, err := m.rc.Read(p)
	var maxErr *http.MaxBytesError
	if errors.As(err, &maxErr) {
		m.exceeded.Store(true)
	}
	return n, err
}

func (m *maxBytesTracker) Close() error {
	return m.rc.Close()
}
