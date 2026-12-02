package runner

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/textproto"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	maxProxyBodyBytes     = 32 << 20 // 32 MiB
	bridgeExerciseHeader  = "X-Proxy-Exercise-Id"
	bridgeSignatureHeader = "X-Proxy-Bridge-Sig"
)

var hopByHopHeaders = map[string]struct{}{
	"Connection":          {},
	"Proxy-Connection":    {},
	"Keep-Alive":          {},
	"Proxy-Authenticate":  {},
	"Proxy-Authorization": {},
	"Te":                  {},
	"Trailer":             {},
	"Transfer-Encoding":   {},
	"Upgrade":             {},
}

// ProxyBridge exposes a local Unix domain socket mounted into a dev container and forwards
// HTTP requests to Java's /internal/llm-proxy without giving the container network access to host services.
type ProxyBridge struct {
	sockPath     string
	server       *http.Server
	listener     net.Listener
	cancel       context.CancelFunc
	shutdownOnce sync.Once
	done         chan struct{}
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
	return StartProxyBridgeWithContext(context.Background(), sockPath, javaInternalBaseURL, exerciseID, rpcKey)
}

// StartProxyBridgeWithContext starts a ProxyBridge bound to ctx; cancelling ctx gracefully
// shuts down the server, removes the Unix socket, and stops the serve goroutine.
func StartProxyBridgeWithContext(
	ctx context.Context,
	sockPath, javaInternalBaseURL, exerciseID, rpcKey string,
) (*ProxyBridge, error) {
	if ctx == nil {
		ctx = context.Background()
	}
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
		if closeErr := ln.Close(); closeErr != nil && !errors.Is(closeErr, net.ErrClosed) {
			log.Printf("close proxy unix socket after chmod failure: %v", closeErr)
		}
		return nil, fmt.Errorf("chmod proxy unix socket: %w", err)
	}

	// Do not set http.Client.Timeout here so long-lived SSE/LLM streams are bounded by
	// ResponseHeaderTimeout and r.Context() cancellation rather than an arbitrary wall-clock cap.
	client := &http.Client{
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

	bridgeCtx, cancelBridge := context.WithCancel(ctx)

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
		defer func() {
			if closeErr := resp.Body.Close(); closeErr != nil && !errors.Is(closeErr, context.Canceled) {
				log.Printf("close proxy upstream response body: %v", closeErr)
			}
		}()

		copyFilteredHeaders(w.Header(), resp.Header)
		w.WriteHeader(resp.StatusCode)
		flusher, canFlush := w.(http.Flusher)
		buf := make([]byte, 8192)
		for {
			n, readErr := resp.Body.Read(buf)
			if n > 0 {
				if _, writeErr := w.Write(buf[:n]); writeErr != nil {
					log.Printf("write proxy response chunk: %v", writeErr)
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

	srv := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		BaseContext: func(net.Listener) context.Context {
			return bridgeCtx
		},
	}

	b := &ProxyBridge{
		sockPath: sockPath,
		server:   srv,
		listener: ln,
		cancel:   cancelBridge,
		done:     make(chan struct{}),
	}

	serveDone := make(chan struct{})
	go func() {
		defer close(serveDone)
		if serveErr := srv.Serve(ln); serveErr != nil && !errors.Is(serveErr, http.ErrServerClosed) && !errors.Is(serveErr, net.ErrClosed) {
			log.Printf("proxy bridge serve %s: %v", sockPath, serveErr)
		}
	}()

	go func() {
		defer close(b.done)
		<-bridgeCtx.Done()
		b.shutdownOnce.Do(b.shutdown)
		<-serveDone
	}()

	return b, nil
}

// Done returns a channel that closes after the bridge server stops and its socket file is removed.
func (b *ProxyBridge) Done() <-chan struct{} {
	if b == nil {
		ch := make(chan struct{})
		close(ch)
		return ch
	}
	return b.done
}

// Close shuts down the Unix socket HTTP bridge, waits for the serve goroutine to exit, and removes its socket file.
func (b *ProxyBridge) Close() {
	if b == nil {
		return
	}
	b.cancel()
	<-b.done
}

func (b *ProxyBridge) shutdown() {
	shutCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if err := b.server.Shutdown(shutCtx); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Printf("shutdown proxy bridge server %s: %v", b.sockPath, err)
		if closeErr := b.server.Close(); closeErr != nil && !errors.Is(closeErr, http.ErrServerClosed) {
			log.Printf("force close proxy bridge server %s: %v", b.sockPath, closeErr)
		}
	}
	if err := b.listener.Close(); err != nil && !errors.Is(err, net.ErrClosed) {
		log.Printf("close proxy bridge listener %s: %v", b.sockPath, err)
	}
	if err := os.Remove(b.sockPath); err != nil && !errors.Is(err, os.ErrNotExist) {
		log.Printf("remove proxy bridge socket %s: %v", b.sockPath, err)
	}
}

func copyFilteredHeaders(dst, src http.Header) {
	dynamicHop := make(map[string]struct{})
	for _, connVal := range src.Values("Connection") {
		for _, field := range strings.Split(connVal, ",") {
			if name := textproto.CanonicalMIMEHeaderKey(strings.TrimSpace(field)); name != "" {
				dynamicHop[name] = struct{}{}
			}
		}
	}
	for k, vals := range src {
		canon := textproto.CanonicalMIMEHeaderKey(k)
		if _, skip := hopByHopHeaders[canon]; skip {
			continue
		}
		if _, skip := dynamicHop[canon]; skip {
			continue
		}
		for _, v := range vals {
			dst.Add(k, v)
		}
	}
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
