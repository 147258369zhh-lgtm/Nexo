package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"

	"github.com/yetone/magpie/internal/gateway"
	"github.com/yetone/magpie/internal/provider"
)

func TestPrivateGateway(t *testing.T) {
	const cap = "abcd"
	h := privateGateway("127.0.0.1:12345", cap, []string{"a/model"}, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "" || r.Header.Get("X-Test") != "" {
			t.Error("private headers leaked to Magpie")
		}
		_, _ = io.Copy(w, r.Body)
	}))
	for _, tc := range []struct {
		method, path, token, origin, body string
		status                            int
	}{
		{"GET", "/v1/models", "", "", "", 403},
		{"GET", "/v1/models", cap, "https://example.com", "", 403},
		{"GET", "/v1/models?kind=video", cap, "", "", 404},
		{"GET", "/v1/models", cap, "", "", 200},
		{"GET", "/v1/magpie/admin/settings", cap, "", "", 404},
		{"POST", "/v1/chat/completions", cap, "", `{"model":"other/model"}`, 400},
		{"POST", "/v1/chat/completions", cap, "", `{"model":"other/model","model":"nexo-upstream/a/model"}`, 400},
		{"POST", "/v1/chat/completions", cap, "", `{"Model":"nexo-upstream/a/model"}`, 400},
		{"POST", "/v1/chat/completions", cap, "", `{"model":"nexo-upstream/a/model"}{}`, 400},
		{"POST", "/v1/chat/completions", cap, "", `{"model":"nexo-upstream/a/model"}`, 200},
	} {
		r := httptest.NewRequest(tc.method, "http://127.0.0.1:12345"+tc.path, strings.NewReader(tc.body))
		r.Header.Set("Authorization", "Bearer "+tc.token)
		r.Header.Set("Origin", tc.origin)
		r.Header.Set("X-Test", "never forward")
		rr := httptest.NewRecorder()
		h.ServeHTTP(rr, r)
		if rr.Code != tc.status {
			t.Errorf("%s %s: status %d, expect %d", tc.method, tc.path, rr.Code, tc.status)
		}
		if tc.body != "" && tc.status == 200 && rr.Body.String() != tc.body {
			t.Error("request body was not forwarded intact")
		}
	}
}

func TestStartupRejectsUntrustedURL(t *testing.T) {
	for _, base := range []string{"http://example.org/v1", "https://me:secret@example.org/v1", "https://example.org/v1?key=k", "https://example.org/#token"} {
		cfg := startup{Base: base, Capability: strings.Repeat("a", 64), Key: "example", Models: []string{"m"}}
		if _, err := cfg.upstream(); err == nil {
			t.Errorf("accepted %s", base)
		}
	}
}

// Exercise the pinned Magpie machinery, not just the Nexo perimeter. The
// fixture injects a loopback HTTP upstream; the production bootstrap requires HTTPS.
func TestPinnedMagpieChat(t *testing.T) {
	// Match the upstream gateway test sandbox: route history is written asynchronously.
	t.Setenv("MAGPIE_TEST_SANDBOX", "1")
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	t.Setenv("HOME", t.TempDir())
	t.Setenv("DO_NOT_TRACK", "1")
	const secret = "fixture-upstream-key"
	const capability = "fixture-local-key"
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/chat/completions" || r.Header.Get("Authorization") != "Bearer "+secret {
			t.Errorf("wrong upstream route or authentication")
			http.Error(w, "wrong route", 400)
			return
		}
		var body struct {
			Model  string
			Stream bool
		}
		if json.NewDecoder(r.Body).Decode(&body) != nil || body.Model != "vendor/model" {
			t.Errorf("wrong upstream model: %q", body.Model)
			http.Error(w, "wrong model", 400)
			return
		}
		if body.Stream {
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprint(w, "data: {\"id\":\"fixture\",\"object\":\"chat.completion.chunk\",\"model\":\"vendor/model\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"fixture-reply\"},\"finish_reason\":null}]}\n\ndata: [DONE]\n\n")
			return
		}
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, `{"id":"fixture","object":"chat.completion","model":"vendor/model","choices":[{"index":0,"message":{"role":"assistant","content":"fixture-reply"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}`)
	}))
	defer upstream.Close()
	p := provider.Provider{ID: "nexo-upstream", Name: "Fixture", Key: secret, Chat: upstream.URL + "/v1", Models: []string{"vendor/model"}}
	provider.SetNexoEmbeddedProvider(p)
	const host = "127.0.0.1:12345"
	h := privateGateway(host, capability, p.Models, gateway.New().Handler())
	for _, sc := range []struct{ method, path, body, want string }{
		{"GET", "/api/hello", "", `"name":"magpie"`},
		{"GET", "/v1/models", "", `"id":"nexo-upstream/vendor/model"`},
		{"POST", "/v1/chat/completions", `{"model":"nexo-upstream/vendor/model","messages":[{"role":"user","content":"hello"}]}`, `"total_tokens":5`},
		{"POST", "/v1/chat/completions", `{"model":"nexo-upstream/vendor/model","messages":[{"role":"user","content":"hello"}],"stream":true}`, `fixture-reply`},
	} {
		r := httptest.NewRequest(sc.method, "http://"+host+sc.path, strings.NewReader(sc.body))
		r.Header.Set("Authorization", "Bearer "+capability)
		r.RemoteAddr = "127.0.0.1:12346"
		rr := httptest.NewRecorder()
		h.ServeHTTP(rr, r)
		if rr.Code != http.StatusOK || !strings.Contains(rr.Body.String(), sc.want) || strings.Contains(rr.Body.String(), secret) || strings.Contains(rr.Body.String(), capability) {
			t.Errorf("%s %s: status %d, response %s", sc.method, sc.path, rr.Code, rr.Body.String())
		}
	}
}

func TestEmbeddedChildEntryPoint(t *testing.T) {
	if os.Getenv("NEXO_MAGPIE_TEST_CHILD") != "1" {
		return
	}
	main()
	os.Exit(0)
}

func TestChildHandshakeAndParentExit(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestEmbeddedChildEntryPoint$")
	cmd.Env = append(os.Environ(), "NEXO_MAGPIE_TEST_CHILD=1", "NEXO_EMBEDDED_MAGPIE=1",
		"XDG_CONFIG_HOME="+t.TempDir(), "XDG_CACHE_HOME="+t.TempDir(), "HOME="+t.TempDir())
	input, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	output, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = input.Close(); _ = cmd.Process.Kill(); _ = cmd.Wait() }()
	cfg := startup{Capability: strings.Repeat("a", 64), Base: "https://unused.example.invalid/v1", Key: "fixture", Models: []string{"fixture-model"}, IPs: []string{"192.0.2.2"}}
	if err := json.NewEncoder(input).Encode(cfg); err != nil {
		t.Fatal(err)
	}
	hello, err := bufio.NewReader(output).ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	parts := strings.Fields(hello)
	if len(parts) != 3 || parts[0] != "NEXO_MAGPIE" || parts[1] != revision || !strings.HasPrefix(parts[2], "127.0.0.1:") {
		t.Fatalf("bad startup handshake: %q", hello)
	}
	client := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 3 * time.Second}
	defer client.CloseIdleConnections()
	request, err := http.NewRequestWithContext(ctx, "GET", "http://"+parts[2]+"/api/hello", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+cfg.Capability)
	response, err := client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	body, err := io.ReadAll(response.Body)
	_ = response.Body.Close()
	if err != nil || response.StatusCode != 200 || !strings.Contains(string(body), revision) {
		t.Fatalf("bad core handshake: %d %s (%v)", response.StatusCode, body, err)
	}
	if err := input.Close(); err != nil {
		t.Fatal(err)
	}
	if err := cmd.Wait(); err != nil {
		t.Fatalf("core did not stop on parent pipe EOF: %v", err)
	}
}

func TestPinnedMagpiePropagatesCancellation(t *testing.T) {
	// Match the upstream gateway test sandbox: route history is written asynchronously.
	t.Setenv("MAGPIE_TEST_SANDBOX", "1")
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	t.Setenv("HOME", t.TempDir())
	t.Setenv("DO_NOT_TRACK", "1")
	started := make(chan struct{}, 1)
	stopped := make(chan struct{}, 1)
	unblock := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, r.Body)
		select {
		case started <- struct{}{}:
		default:
		}
		select {
		case <-r.Context().Done():
			select {
			case stopped <- struct{}{}:
			default:
			}
		case <-unblock:
		}
	}))
	defer upstream.Close()
	defer close(unblock)
	p := provider.Provider{ID: "nexo-upstream", Name: "Fixture", Key: "fixture-key", Chat: upstream.URL + "/v1", Models: []string{"fixture-model"}}
	provider.SetNexoEmbeddedProvider(p)
	const host = "127.0.0.1:12345"
	const capability = "local-fixture"
	h := privateGateway(host, capability, p.Models, gateway.New().Handler())
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	r := httptest.NewRequest(http.MethodPost, "http://"+host+"/v1/chat/completions",
		strings.NewReader(`{"model":"nexo-upstream/fixture-model","messages":[{"role":"user","content":"hello"}],"stream":true}`)).WithContext(ctx)
	r.RemoteAddr = "127.0.0.1:12346"
	r.Header.Set("Authorization", "Bearer "+capability)
	done := make(chan struct{})
	go func() { defer close(done); h.ServeHTTP(httptest.NewRecorder(), r) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("gateway did not reach fixture")
	}
	cancel()
	select {
	case <-stopped:
	case <-time.After(3 * time.Second):
		t.Fatal("upstream request did not cancel")
	}
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("gateway did not return")
	}
}

func TestEmbeddedChatMediaAndToolsPerimeter(t *testing.T) {
	for _, denied := range []string{
		`{"messages":[{"content":[{"type":"image_url","image_url":{"url":"https://other.example/image.png"}}]}]}`,
		`{"tools":[{"type":"web_search"}]}`,
		`{"messages":[{"content":[{"type":"file","file":{"file_url":"https://other.example/file.pdf"}}]}]}`,
	} {
		if safeChatContent([]byte(denied)) {
			t.Fatal("non-local media or hosted tool permitted")
		}
	}
	if !safeChatContent([]byte(`{"messages":[{"content":[{"type":"text","text":"hello"},{"type":"image_url","image_url":{"url":"data:image/png;base64,aGVsbG8="}}]}],"tools":[{"type":"function"}]}`)) {
		t.Fatal("permitted chat attachments or functions refused")
	}
}

func TestDaemonHandshakeAndControlAPI(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestEmbeddedChildEntryPoint$")
	cmd.Env = append(os.Environ(), "NEXO_MAGPIE_TEST_CHILD=1", "NEXO_MAGPIE_DAEMON=1",
		"XDG_CONFIG_HOME="+t.TempDir(), "XDG_CACHE_HOME="+t.TempDir(), "HOME="+t.TempDir())
	input, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	output, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = input.Close(); _ = cmd.Process.Kill(); _ = cmd.Wait() }()
	cfg := daemonStartup{Capability: strings.Repeat("b", 64), CredentialKey: base64.StdEncoding.EncodeToString(make([]byte, 32))}
	if err := json.NewEncoder(input).Encode(cfg); err != nil {
		t.Fatal(err)
	}
	hello, err := bufio.NewReader(output).ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	parts := strings.Fields(hello)
	if len(parts) != 3 || parts[0] != "NEXO_MAGPIE_DAEMON" || parts[1] != revision || !strings.HasPrefix(parts[2], "127.0.0.1:") {
		t.Fatalf("bad daemon startup handshake: %q", hello)
	}
	client := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 3 * time.Second}
	defer client.CloseIdleConnections()
	for _, path := range []string{"/nexo-magpie/health", "/nexo-magpie/accounts", "/nexo-magpie/routing", "/nexo-magpie/quotas", "/nexo-magpie/checkin/status", "/v1/models"} {
		req, _ := http.NewRequestWithContext(ctx, http.MethodGet, "http://"+parts[2]+path, nil)
		req.Header.Set("Authorization", "Bearer "+cfg.Capability)
		resp, err := client.Do(req)
		if err != nil {
			t.Fatalf("%s request failed: %v", path, err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("%s returned status %d", path, resp.StatusCode)
		}
	}
	_ = input.Close()
	if err := cmd.Wait(); err != nil {
		t.Fatalf("daemon did not exit cleanly on stdin EOF: %v", err)
	}
}

func TestDaemonPresetsAndChineseProviders(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestEmbeddedChildEntryPoint$")
	cmd.Env = append(os.Environ(), "NEXO_MAGPIE_TEST_CHILD=1", "NEXO_MAGPIE_DAEMON=1",
		"XDG_CONFIG_HOME="+t.TempDir(), "XDG_CACHE_HOME="+t.TempDir(), "HOME="+t.TempDir())
	input, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	output, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = input.Close(); _ = cmd.Process.Kill(); _ = cmd.Wait() }()
	cfg := daemonStartup{Capability: strings.Repeat("c", 64), CredentialKey: base64.StdEncoding.EncodeToString(make([]byte, 32))}
	if err := json.NewEncoder(input).Encode(cfg); err != nil {
		t.Fatal(err)
	}
	hello, err := bufio.NewReader(output).ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	parts := strings.Fields(hello)
	if len(parts) != 3 || parts[0] != "NEXO_MAGPIE_DAEMON" {
		t.Fatalf("bad handshake: %q", hello)
	}
	base := "http://" + parts[2]
	client := &http.Client{Transport: &http.Transport{Proxy: nil}, Timeout: 3 * time.Second}
	defer client.CloseIdleConnections()

	doReq := func(method, path, body string) (int, []byte) {
		var rBody io.Reader
		if body != "" {
			rBody = strings.NewReader(body)
		}
		req, _ := http.NewRequestWithContext(ctx, method, base+path, rBody)
		req.Header.Set("Authorization", "Bearer "+cfg.Capability)
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		resp, err := client.Do(req)
		if err != nil {
			t.Fatalf("%s %s failed: %v", method, path, err)
		}
		defer resp.Body.Close()
		raw, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, raw
	}

	code, raw := doReq(http.MethodGet, "/nexo-magpie/presets", "")
	if code != http.StatusOK {
		t.Fatalf("presets status %d: %s", code, raw)
	}
	var presetsResp struct {
		Presets []struct {
			ID          string `json:"id"`
			RegionGroup string `json:"regionGroup"`
		} `json:"presets"`
	}
	if err := json.Unmarshal(raw, &presetsResp); err != nil {
		t.Fatal(err)
	}
	cnIDs := map[string]bool{}
	for _, p := range presetsResp.Presets {
		if p.RegionGroup == "cn" {
			cnIDs[p.ID] = true
		}
	}
	for _, want := range []string{"deepseek", "zhipu", "kimi-code-cn", "xiaomi", "teleai", "baidu-qianfan", "tencent-cloud", "volcengine", "bailian-token-plan"} {
		if !cnIDs[want] {
			t.Fatalf("missing Chinese preset %q in /nexo-magpie/presets", want)
		}
	}

	code, raw = doReq(http.MethodPost, "/nexo-magpie/providers/add", `{"preset":"zhipu","region":"coding","name":"GLM Coding","apiKey":"sk-test-1\nsk-test-2"}`)
	if code != http.StatusOK {
		t.Fatalf("add preset failed %d: %s", code, raw)
	}
	var addResp struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(raw, &addResp); err != nil || addResp.ID == "" {
		t.Fatalf("bad add response: %s", raw)
	}

	code, raw = doReq(http.MethodGet, "/nexo-magpie/providers", "")
	if code != http.StatusOK || !strings.Contains(string(raw), `"keyCount":2`) || !strings.Contains(string(raw), `"region":"coding"`) {
		t.Fatalf("unexpected providers list %d: %s", code, raw)
	}

	code, raw = doReq(http.MethodPost, "/nexo-magpie/providers/toggle", fmt.Sprintf(`{"id":%q,"on":false}`, addResp.ID))
	if code != http.StatusOK {
		t.Fatalf("toggle failed %d: %s", code, raw)
	}
	code, raw = doReq(http.MethodGet, "/nexo-magpie/providers", "")
	if code != http.StatusOK || !strings.Contains(string(raw), `"enabled":false`) {
		t.Fatalf("expected enabled:false in %s", raw)
	}

	code, raw = doReq(http.MethodPost, "/nexo-magpie/providers/remove", fmt.Sprintf(`{"id":%q}`, addResp.ID))
	if code != http.StatusOK {
		t.Fatalf("remove failed %d: %s", code, raw)
	}
	code, raw = doReq(http.MethodGet, "/nexo-magpie/providers", "")
	if code != http.StatusOK || strings.Contains(string(raw), addResp.ID) {
		t.Fatalf("provider still present after remove: %s", raw)
	}
}

func TestExpandEnrichedModelsAndAccountScopedRewrite(t *testing.T) {
	items := []any{
		map[string]any{
			"id":       "workbuddy/glm-5.3",
			"owned_by": "workbuddy",
		},
		map[string]any{
			"id":       "trae-cn/deepseek-v4",
			"owned_by": "trae-cn",
		},
	}
	acctIndex := map[string][]daemonAccountSummary{
		"workbuddy": {
			{User: "13800001111", UID: "u1", Alias: "主号", Pin: "workbuddy/u1"},
			{User: "13900002222", UID: "u2", Alias: "小号2", Pin: "workbuddy/u2"},
		},
		"trae-cn": {
			{User: "solo", UID: "t1", Pin: "trae-cn/t1"},
		},
	}
	expanded := expandEnrichedModelItems(items, acctIndex)
	if len(expanded) != 4 {
		t.Fatalf("expected 4 expanded items (1 auto + 2 per-account + 1 single-account), got %d", len(expanded))
	}
	m0 := expanded[0].(map[string]any)
	m1 := expanded[1].(map[string]any)
	m2 := expanded[2].(map[string]any)
	m3 := expanded[3].(map[string]any)

	if m0["id"] != "workbuddy/glm-5.3" || m0["x_nexo_upstream_display_name"] != "WorkBuddy 国内 · 自动并行" || m0["x_nexo_upstream_account_count"] != 2 {
		t.Fatalf("unexpected base multi-account item: %#v", m0)
	}
	if m1["id"] != "workbuddy@u1/glm-5.3" || m1["x_nexo_upstream_display_name"] != "WorkBuddy 国内 · 主号" || m1["x_nexo_upstream_account_pin"] != "workbuddy/u1" {
		t.Fatalf("unexpected first pinned item: %#v", m1)
	}
	if m2["id"] != "workbuddy@u2/glm-5.3" || m2["x_nexo_upstream_display_name"] != "WorkBuddy 国内 · 小号2" || m2["x_nexo_upstream_account_pin"] != "workbuddy/u2" {
		t.Fatalf("unexpected second pinned item: %#v", m2)
	}
	if m3["id"] != "trae-cn/deepseek-v4" || m3["x_nexo_upstream_display_name"] != "TRAE CN" {
		t.Fatalf("unexpected single-account item: %#v", m3)
	}

	req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:9999/v1/chat/completions",
		strings.NewReader(`{"model":"workbuddy@u2/glm-5.3","messages":[{"role":"user","content":"hi"}],"temperature":0.7}`))
	pin := rewriteAccountScopedModelBody(req)
	if pin != "workbuddy/u2" {
		t.Fatalf("expected derived pin workbuddy/u2, got %q", pin)
	}
	bodyBytes, err := io.ReadAll(req.Body)
	if err != nil {
		t.Fatal(err)
	}
	var parsed map[string]any
	if err := json.Unmarshal(bodyBytes, &parsed); err != nil {
		t.Fatal(err)
	}
	if parsed["model"] != "workbuddy/glm-5.3" {
		t.Fatalf("expected rewritten model workbuddy/glm-5.3, got %v", parsed["model"])
	}

	// OAuth email account pin with '@' inside the account identifier.
	emailReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:9999/v1/responses",
		strings.NewReader(`{"model":"codex@alice@example.com/gpt-5","input":"hello"}`))
	emailPin := rewriteAccountScopedModelBody(emailReq)
	if emailPin != "codex/alice@example.com" {
		t.Fatalf("expected derived email pin codex/alice@example.com, got %q", emailPin)
	}
	emailBody, _ := io.ReadAll(emailReq.Body)
	var emailParsed map[string]any
	_ = json.Unmarshal(emailBody, &emailParsed)
	if emailParsed["model"] != "codex/gpt-5" {
		t.Fatalf("expected rewritten model codex/gpt-5, got %v", emailParsed["model"])
	}
}
func TestResolveDaemonUpstreamAccountLabelRequiresMatchingKnownPin(t *testing.T) {
	if got := resolveDaemonUpstreamAccountLabel("workbuddy", ""); got != "" {
		t.Fatalf("unpinned route must not infer an account, got %q", got)
	}
	if got := resolveDaemonUpstreamAccountLabel("workbuddy", "qoder/unknown"); got != "" {
		t.Fatalf("mismatched platform must not yield an account, got %q", got)
	}
}

func TestNexoMalformedSingleCheckinCannotBecomeBulk(t *testing.T) {
	for _, body := range []string{"", "null", "{}", `{"user":null}`, `{"user":" "}`, `{"user":`, `{"user":""}{}`, `{"usr":"one","user":""}`} {
		w := httptest.NewRecorder()
		r := httptest.NewRequest(http.MethodPost, "/nexo-magpie/checkin/run", strings.NewReader(body))
		handleDaemonControl(w, r)
		if w.Code != http.StatusBadRequest {
			t.Fatalf("invalid body %q returned %d", body, w.Code)
		}
	}
}
