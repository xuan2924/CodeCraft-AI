package runner

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

const (
	testExerciseA = "11111111-1111-1111-1111-111111111111"
	testExerciseB = "22222222-2222-2222-2222-222222222222"
	testRPCKey    = "test-rpc-key"
	// Independent RFC 2104 HMAC-SHA256 base64url vector verified identically in Java LlmProxyBindingAndLimitsTest.
	expectedExerciseASig = "g8dGMBrt4-L0QRy5gr0_P0ZXoH1z9ZJU-SEQ6iUkKeE"
)

func udsClient(sockPath string) *http.Client {
	return &http.Client{
		Transport: &http.Transport{
			DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
				var d net.Dialer
				return d.DialContext(ctx, "unix", sockPath)
			},
		},
	}
}

func TestSignBridgeExerciseMatchesCrossLanguageVector(t *testing.T) {
	got := SignBridgeExercise(testExerciseA, testRPCKey)
	if got != expectedExerciseASig {
		t.Fatalf("SignBridgeExercise mismatch: got=%q want=%q", got, expectedExerciseASig)
	}
}

func TestStartProxyBridgeRequiresExerciseID(t *testing.T) {
	sockPath := filepath.Join(t.TempDir(), "proxy.sock")
	if _, err := StartProxyBridge(sockPath, "http://127.0.0.1:8080", "  ", testRPCKey); err == nil {
		t.Fatalf("expected error when exerciseID is empty")
	}
}

func TestProxyBridgeInjectsBoundExerciseIdAndPreventsSpoofing(t *testing.T) {
	var gotPath, gotExID, gotSig, gotAuth string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotExID = r.Header.Get(bridgeExerciseHeader)
		gotSig = r.Header.Get(bridgeSignatureHeader)
		gotAuth = r.Header.Get("Authorization")
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	defer upstream.Close()

	sockPath := filepath.Join(t.TempDir(), "proxy.sock")
	bridge, err := StartProxyBridge(sockPath, upstream.URL, testExerciseA, testRPCKey)
	if err != nil {
		t.Fatalf("start bridge: %v", err)
	}
	defer bridge.Close()

	req, err := http.NewRequest(http.MethodPost, "http://localhost/v1/chat/completions", strings.NewReader(`{}`))
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	req.Header.Set("Authorization", "Bearer short-hmac-token")
	// Attempt to spoof Exercise B from inside Exercise A's container
	req.Header.Set(bridgeExerciseHeader, testExerciseB)
	req.Header.Set(bridgeSignatureHeader, "spoofed-signature")

	resp, err := udsClient(sockPath).Do(req)
	if err != nil {
		t.Fatalf("do request: %v", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	if gotPath != "/internal/llm-proxy/v1/chat/completions" {
		t.Fatalf("unexpected upstream path: %q", gotPath)
	}
	if gotExID != testExerciseA {
		t.Fatalf("expected bound exerciseId %q, got %q", testExerciseA, gotExID)
	}
	if gotSig != expectedExerciseASig {
		t.Fatalf("expected bridge sig %q, got %q", expectedExerciseASig, gotSig)
	}
	if gotAuth != "Bearer short-hmac-token" {
		t.Fatalf("unexpected Authorization header: %q", gotAuth)
	}
}

func TestProxyBridgeBodyLimits20KB20MBAndOver32MB(t *testing.T) {
	var receivedBytes int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n, _ := io.Copy(io.Discard, r.Body)
		receivedBytes = n
		w.WriteHeader(http.StatusOK)
	}))
	defer upstream.Close()

	sockPath := filepath.Join(t.TempDir(), "proxy.sock")
	bridge, err := StartProxyBridge(sockPath, upstream.URL, testExerciseA, testRPCKey)
	if err != nil {
		t.Fatalf("start bridge: %v", err)
	}
	defer bridge.Close()

	cli := udsClient(sockPath)

	// 1. 20KB (>16KB) passes
	for _, size := range []int{20 * 1024, 20 * 1024 * 1024} {
		receivedBytes = 0
		req, err := http.NewRequest(http.MethodPost, "http://localhost/v1/chat/completions", bytes.NewReader(make([]byte, size)))
		if err != nil {
			t.Fatalf("new request (%d): %v", size, err)
		}
		resp, err := cli.Do(req)
		if err != nil {
			t.Fatalf("do request (%d): %v", size, err)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("size %d: expected 200, got %d", size, resp.StatusCode)
		}
		if receivedBytes != int64(size) {
			t.Fatalf("size %d: upstream received %d bytes", size, receivedBytes)
		}
	}

	// 2. >32MB with explicit Content-Length -> 413
	over32 := make([]byte, (32<<20)+1)
	reqExplicit, err := http.NewRequest(http.MethodPost, "http://localhost/v1/chat/completions", bytes.NewReader(over32))
	if err != nil {
		t.Fatalf("new explicit >32MB request: %v", err)
	}
	respExplicit, err := cli.Do(reqExplicit)
	if err != nil {
		t.Fatalf("do explicit >32MB request: %v", err)
	}
	_ = respExplicit.Body.Close()
	if respExplicit.StatusCode != http.StatusRequestEntityTooLarge {
		t.Fatalf("explicit >32MB: expected 413, got %d", respExplicit.StatusCode)
	}

	// 3. >32MB chunked (ContentLength == -1, exercising http.MaxBytesReader) -> 413
	reqChunked, err := http.NewRequest(http.MethodPost, "http://localhost/v1/chat/completions", io.NopCloser(bytes.NewReader(over32)))
	if err != nil {
		t.Fatalf("new chunked >32MB request: %v", err)
	}
	reqChunked.ContentLength = -1
	respChunked, err := cli.Do(reqChunked)
	if err != nil {
		t.Fatalf("do chunked >32MB request: %v", err)
	}
	_ = respChunked.Body.Close()
	if respChunked.StatusCode != http.StatusRequestEntityTooLarge {
		t.Fatalf("chunked >32MB: expected 413, got %d", respChunked.StatusCode)
	}
}

func TestDevContainerEnvExposesProxyUrlsWithoutRawKey(t *testing.T) {
	token := "eyJ0b2tlbiI6InNob3J0In0.hmacsig"
	env := devContainerEnv(token)
	m := make(map[string]string, len(env))
	for _, kv := range env {
		if k, v, ok := strings.Cut(kv, "="); ok {
			m[k] = v
		}
	}
	if m["CODECRAFT_LLM_PROXY_SOCK"] != "/run/codecraft/proxy.sock" {
		t.Fatalf("unexpected CODECRAFT_LLM_PROXY_SOCK: %q", m["CODECRAFT_LLM_PROXY_SOCK"])
	}
	if m["CODECRAFT_LLM_PROXY_BASE_URL"] != "http://127.0.0.1:18080" {
		t.Fatalf("unexpected CODECRAFT_LLM_PROXY_BASE_URL: %q", m["CODECRAFT_LLM_PROXY_BASE_URL"])
	}
	if m["OPENAI_BASE_URL"] != "http://127.0.0.1:18080/v1" {
		t.Fatalf("unexpected OPENAI_BASE_URL: %q", m["OPENAI_BASE_URL"])
	}
	if m["ANTHROPIC_BASE_URL"] != "http://127.0.0.1:18080" {
		t.Fatalf("unexpected ANTHROPIC_BASE_URL: %q", m["ANTHROPIC_BASE_URL"])
	}
	if m["OPENAI_API_KEY"] != token || m["ANTHROPIC_API_KEY"] != token || m["CODECRAFT_LLM_PROXY_TOKEN"] != token {
		t.Fatalf("expected short-lived proxy token in key vars")
	}

	emptyEnv := devContainerEnv("")
	for _, kv := range emptyEnv {
		if strings.HasPrefix(kv, "OPENAI_") || strings.HasPrefix(kv, "ANTHROPIC_") || strings.HasPrefix(kv, "CODECRAFT_LLM_PROXY_TOKEN=") {
			t.Fatalf("unexpected proxy credential/base var when proxyToken is empty: %q", kv)
		}
	}
}
