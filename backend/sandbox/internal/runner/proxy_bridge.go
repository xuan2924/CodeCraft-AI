package runner

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// ProxyBridge exposes a local Unix domain socket mounted into a dev container and forwards
// HTTP requests to Java's /internal/llm-proxy without giving the container network access to host services.
type ProxyBridge struct {
	sockPath string
	server   *http.Server
	listener net.Listener
}

func StartProxyBridge(sockPath, javaInternalBaseURL string) (*ProxyBridge, error) {
	if javaInternalBaseURL == "" {
		javaInternalBaseURL = "http://127.0.0.1:8080"
	}
	targetBase, err := url.Parse(strings.TrimRight(javaInternalBaseURL, "/"))
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Dir(sockPath), 0o755); err != nil {
		return nil, err
	}
	_ = os.Remove(sockPath)
	ln, err := net.Listen("unix", sockPath)
	if err != nil {
		return nil, err
	}
	_ = os.Chmod(sockPath, 0o666)

	client := &http.Client{
		Timeout: 150 * time.Second,
		Transport: &http.Transport{
			MaxIdleConns:        16,
			IdleConnTimeout:     90 * time.Second,
			DisableCompression:  true,
			ForceAttemptHTTP2:   true,
			ResponseHeaderTimeout: 120 * time.Second,
		},
	}

	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upURL := targetBase.String() + "/internal/llm-proxy" + r.URL.Path
		if r.URL.RawQuery != "" {
			upURL += "?" + r.URL.RawQuery
		}
		upReq, err := http.NewRequestWithContext(r.Context(), r.Method, upURL, r.Body)
		if err != nil {
			http.Error(w, "bad proxy request", http.StatusBadGateway)
			return
		}
		for _, h := range []string{"Content-Type", "Accept", "Authorization", "x-api-key", "anthropic-version", "X-Request-Id"} {
			if v := r.Header.Get(h); v != "" {
				upReq.Header.Set(h, v)
			}
		}
		resp, err := client.Do(upReq)
		if err != nil {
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
				_, _ = w.Write(buf[:n])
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

var _ io.Closer = (*noopCloser)(nil)

type noopCloser struct{}

func (noopCloser) Close() error { return nil }
