package runner

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const (
	testExerciseA = "11111111-1111-1111-1111-111111111111"
	testExerciseB = "22222222-2222-2222-2222-222222222222"
	testRPCKey    = "test-rpc-key"
	// Independent RFC 2104 HMAC-SHA256 base64url vector verified identically in Java LlmProxyBindingAndLimitsTest.
	expectedExerciseASig = "g8dGMBrt4-L0QRy5gr0_P0ZXoH1z9ZJU-SEQ6iUkKeE"
)

func shortSocketDir(t *testing.T) string {
	t.Helper()
	// Keep Unix domain socket path well below the 108-byte sockaddr_un limit on Windows and Linux.
	dir, err := os.MkdirTemp("", "ccpb-")
	if err != nil {
		t.Fatalf("mkdirtemp: %v", err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	return dir
}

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
	sockPath := filepath.Join(shortSocketDir(t), "proxy.sock")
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

	sockPath := filepath.Join(shortSocketDir(t), "proxy.sock")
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

	sockPath := filepath.Join(shortSocketDir(t), "proxy.sock")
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

func TestDevContainerProxyRelayForwardsHTTPToUDS(t *testing.T) {
	if _, err := exec.LookPath("java"); err != nil {
		t.Skip("java not available on PATH")
	}

	var gotPath, gotExID, gotSig string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotExID = r.Header.Get(bridgeExerciseHeader)
		gotSig = r.Header.Get(bridgeSignatureHeader)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"relayed":true}`))
	}))
	defer upstream.Close()

	sockPath := filepath.Join(shortSocketDir(t), "proxy.sock")
	bridge, err := StartProxyBridge(sockPath, upstream.URL, testExerciseA, testRPCKey)
	if err != nil {
		t.Fatalf("start bridge: %v", err)
	}
	defer bridge.Close()

	// Pick an ephemeral loopback port for the relay process.
	probeLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("pick port: %v", err)
	}
	port := probeLn.Addr().(*net.TCPAddr).Port
	_ = probeLn.Close()

	relayFile := filepath.Join(t.TempDir(), "ProxyRelay.java")
	if err := os.WriteFile(relayFile, []byte(devProxyRelayJavaSource), 0o600); err != nil {
		t.Fatalf("write relay source: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	cmd := exec.CommandContext(ctx, "java", "-Xmx64m", relayFile, fmt.Sprintf("%d", port), sockPath)
	if err := cmd.Start(); err != nil {
		t.Fatalf("start java relay: %v", err)
	}
	defer func() {
		cancel()
		_ = cmd.Wait()
	}()

	// Verify entrypoint command embeds relay setup and sleep fallback without exposing raw keys.
	entry := devContainerEntrypointCmd()
	if len(entry) != 3 || entry[0] != "sh" || !strings.Contains(entry[2], "18080") || !strings.Contains(entry[2], containerProxySockPath) {
		t.Fatalf("unexpected devContainerEntrypointCmd: %v", entry)
	}

	baseURL := fmt.Sprintf("http://127.0.0.1:%d", port)
	var resp *http.Response
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		req, _ := http.NewRequest(http.MethodPost, baseURL+"/v1/chat/completions", strings.NewReader(`{"model":"gpt-4.1-mini"}`))
		req.Header.Set("Authorization", "Bearer short-token")
		resp, err = (&http.Client{Timeout: 2 * time.Second}).Do(req)
		if err == nil {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if err != nil {
		t.Fatalf("HTTP->UDS relay request failed: %v", err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != http.StatusOK || string(body) != `{"relayed":true}` {
		t.Fatalf("unexpected relayed response: status=%d body=%q", resp.StatusCode, string(body))
	}
	if gotPath != "/internal/llm-proxy/v1/chat/completions" || gotExID != testExerciseA || gotSig != expectedExerciseASig {
		t.Fatalf("unexpected upstream headers/path: path=%q ex=%q sig=%q", gotPath, gotExID, gotSig)
	}
}
