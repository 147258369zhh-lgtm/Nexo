// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"testing/iotest"
	"time"

	"github.com/yetone/magpie/internal/qoder"
)

func TestNexoWorkBuddyQuotaDistinguishesZeroMissingAndInvalid(t *testing.T) {
	for _, tc := range []struct {
		name, body         string
		remaining, percent float64
		fail               bool
	}{
		{"package-zero", `{"Packages":[{"CycleTotalCapacity":"1500","CycleUsedCapacity":0,"RemainCapacity":"0"}]}`, 0, 100, false},
		{"wallet-zero", `{"TotalCapacity":100,"UsedCapacity":0,"RemainCapacity":0}`, 0, 100, false},
		{"zero-beats-packages", `{"RemainCapacity":"0","Packages":[{"TotalCapacity":100,"UsedCapacity":3}]}`, 0, 100, false},
		{"missing-can-derive", `{"Packages":[{"CycleTotalCapacity":"1500","CycleUsedCapacity":"300"}]}`, 1200, 20, false},
		{"cycle-usage-zero", `{"Packages":[{"CycleTotalCapacity":100,"CycleUsedCapacity":0,"UsedCapacity":75}]}`, 100, 0, false},
		{"multiple-packages", `{"Packages":[{"TotalCapacity":100,"RemainCapacity":0},{"TotalCapacity":100,"UsedCapacity":60}]}`, 40, 80, false},
		{"remaining-alone", `{"RemainCapacity":0}`, 0, 0, false},
		{"invalid-data", `"bad"`, 0, 0, true},
		{"invalid-number", `{"RemainCapacity":"oops"}`, 0, 0, true},
		{"overflow", `{"RemainCapacity":1e999}`, 0, 0, true},
		{"empty", `{}`, 0, 0, true},
		{"unknown-usage", `{"TotalCapacity":100}`, 0, 0, true},
		{"partial", `{"Packages":[{"RemainCapacity":25},{"TotalCapacity":100}]}`, 0, 0, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			card := parseNexoWorkBuddyQuota(NexoQuotaCard{}, json.RawMessage(tc.body))
			if tc.fail {
				if card.Error == "" || len(card.Windows) != 0 || card.PrimaryLabel != "" {
					t.Fatalf("invalid quota became a balance: %+v", card)
				}
				return
			}
			if card.Error != "" || len(card.Windows) != 1 || card.Windows[0].Balance == nil ||
				*card.Windows[0].Balance != tc.remaining || card.Windows[0].Used != tc.percent ||
				(tc.remaining == 0 && !card.LowWarning) {
				t.Fatalf("unexpected quota: %+v", card)
			}
		})
	}
}

func TestNexoAttemptBudgetAndAccountIsolation(t *testing.T) {
	ctx := WithNexoAttempt(context.Background())
	if !cnReserveAttempt(ctx) || cnReserveAttempt(WithNexoRequestHint(ctx, "", "next")) {
		t.Fatal("nested routes did not share the same attempt")
	}
	cancelled, cancel := context.WithCancel(WithNexoAttempt(context.Background()))
	cancel()
	if cnReserveAttempt(cancelled) {
		t.Fatal("cancelled request must not reach upstream")
	}
	a := nexoCNRecord{Agent: NexoWorkBuddyID, UID: "cooling-fixture", On: true}
	b := nexoCNRecord{Agent: NexoWorkBuddyID, UID: "healthy-fixture", On: true}
	c := nexoCNRecord{Agent: NexoMiMoID, UID: a.UID, On: true}
	restore := func() {
		nexoCNPool.mu.Lock()
		defer nexoCNPool.mu.Unlock()
		delete(nexoCNPool.cooldown, a.stableKey())
	}
	defer restore()
	t.Setenv("HOME", t.TempDir())
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	cnPoolMarkCooldown(a, http.StatusTooManyRequests, time.Now().Add(20*time.Minute).UTC().Format(http.TimeFormat))
	cnPoolMarkCooldown(a, http.StatusTooManyRequests, "1")
	ready, reply := cnPoolReady(ctx, a.Agent, []nexoCNRecord{a, b})
	if reply != nil || len(ready) != 1 || ready[0].UID != b.UID {
		t.Fatal("cooldown leaked to a second account or the cooling account was reused")
	}
	ready, reply = cnPoolReady(ctx, c.Agent, []nexoCNRecord{c})
	if reply != nil || len(ready) != 1 {
		t.Fatal("cooldown crossed provider boundaries")
	}
	_, reply = cnPoolReady(WithNexoRequestHint(ctx, a.pinID(), ""), a.Agent, []nexoCNRecord{a, b})
	if reply == nil || reply.StatusCode != 429 {
		t.Fatal("pinned request must not escape cooldown through another account")
	}
	defer reply.Body.Close()
	if len(reply.Header.Get("Retry-After")) < 4 {
		t.Fatal("server time shortened by a subsequent failure or a local ten-minute cap")
	}
}

func TestNexoSinglePostAndRefreshOutcome(t *testing.T) {
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		http.Redirect(w, r, "/other", http.StatusTemporaryRedirect)
	}))
	defer server.Close()
	ctx := WithNexoAttempt(context.Background())
	for i, want := range []int{400, 502} {
		req, err := http.NewRequestWithContext(WithNexoAttempt(ctx), http.MethodPost, server.URL, strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		res, err := cnSendModel(req)
		if err != nil || res.StatusCode != want {
			t.Fatalf("post %d: %+v %v", i, res, err)
		}
		res.Body.Close()
	}
	if hits.Load() != 1 {
		t.Fatalf("unexpected model POST count %d", hits.Load())
	}
	for ok, want := range map[bool]int{true: 503, false: 401} {
		reply, err := cnAuthRefreshResult(ctx, ok)
		if err != nil || reply.StatusCode != want {
			t.Fatalf("refresh %v: %+v %v", ok, reply, err)
		}
		reply.Body.Close()
	}
	cancelled, cancel := context.WithCancel(ctx)
	cancel()
	if reply, err := cnAuthRefreshResult(cancelled, true); err != context.Canceled || reply != nil {
		t.Fatal("cancelled refresh may not schedule a retry")
	}
}

func TestNexoMiMoPlanUsesOnePostAndRespectsCooldown(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	t.Setenv("XDG_CACHE_HOME", tmp)
	var hits atomic.Int32
	var status atomic.Int32
	status.Store(http.StatusPaymentRequired)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		if r.URL.Path != "/chat/completions" || r.Header.Get("Cookie") != "" {
			t.Error("plan request reused the original route or session headers")
		}
		w.Header().Set("Retry-After", "3600")
		w.Header().Set("X-Nexo-Local-Error", "1") // Upstream cannot forge a local response.
		w.WriteHeader(int(status.Load()))
	}))
	defer server.Close()
	uid := "plan-fixture"
	auth, _ := json.Marshal(nexoMiMoAuth{UserID: uid, Base: server.URL, PassToken: "stub", Cookies: map[string]string{"fixture": "stub"}, IssuedMs: time.Now().UnixMilli()})
	rec := nexoCNRecord{Agent: NexoMiMoID, UID: uid, On: true, User: uid, Auth: auth}
	if err := upsertNexoCNRecord(rec); err != nil {
		t.Fatal(err)
	}
	nexoMiMoTPMu.Lock()
	nexoMiMoTPCache[uid] = mimoTPKey{key: "fixture", base: server.URL, at: time.Now()}
	nexoMiMoTPMu.Unlock()
	defer func() {
		nexoMiMoTPMu.Lock()
		delete(nexoMiMoTPCache, uid)
		nexoMiMoTPMu.Unlock()
		nexoCNPool.mu.Lock()
		delete(nexoCNPool.cooldown, rec.stableKey())
		delete(nexoCNPool.failures, rec.stableKey())
		nexoCNPool.mu.Unlock()
	}()
	provider := buildNexoMiMoProvider([]nexoCNRecord{rec})
	send := func(want int) {
		t.Helper()
		ctx := WithNexoRequestHint(WithNexoAttempt(context.Background()), rec.pinID(), "")
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, server.URL, strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		res, err := provider.Account.transport(req)
		if err != nil || res.StatusCode != want {
			t.Fatalf("expected %d, got %+v %v", want, res, err)
		}
		res.Body.Close()
		if local := res.Header.Get("X-Nexo-Local-Error") == "1"; local != (want == 429) {
			t.Fatalf("wrong local marker for status %d", want)
		}
	}
	send(402)
	send(402)
	if hits.Swap(0) != 2 {
		t.Fatal("402 must not suppress the next real request")
	}
	status.Store(http.StatusServiceUnavailable)
	send(503)
	send(429)
	inFlight, until := NexoCNAccountRuntimeStatus(rec.Agent, uid, uid)
	if hits.Load() != 1 || inFlight != 0 || until < time.Now().Add(59*time.Minute).UnixMilli() {
		t.Fatalf("hits=%d active=%d until=%d", hits.Load(), inFlight, until)
	}
}

func TestNexoCNAccountStoreRoundTrip(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	t.Setenv("XDG_CACHE_HOME", tmp)

	authRaw, _ := json.Marshal(nexoWBAuth{
		UID:      "u100",
		Nickname: "Tester",
		Access:   "acc-1",
		Refresh:  "ref-1",
	})
	if err := upsertNexoCNRecord(nexoCNRecord{
		Agent: NexoWorkBuddyID,
		User:  "Tester",
		UID:   "u100",
		Plan:  "个人版",
		On:    true,
		Auth:  authRaw,
	}); err != nil {
		t.Fatalf("upsert: %v", err)
	}

	logins := NexoCNLogins()
	if len(logins) != 1 || logins[0].Agent != NexoWorkBuddyID || !logins[0].Active || !logins[0].On {
		t.Fatalf("unexpected logins: %+v", logins)
	}
	ps := nexoCNAccountProviders()
	if len(ps) != 1 || ps[0].ID != NexoWorkBuddyID || ps[0].Account == nil || ps[0].Account.transport == nil {
		t.Fatalf("unexpected providers: %+v", ps)
	}
	if ms := ps[0].Account.models(); len(ms) == 0 {
		t.Fatalf("expected WorkBuddy fallback models")
	}

	if err := NexoCNSetOn(NexoWorkBuddyID, "Tester", false); err != nil {
		t.Fatalf("toggle off: %v", err)
	}
	if len(nexoCNAccountProviders()) != 0 {
		t.Fatalf("expected 0 active providers after toggle off")
	}
	if err := NexoCNForget(NexoWorkBuddyID, "Tester"); err != nil {
		t.Fatalf("forget: %v", err)
	}
	if len(NexoCNLogins()) != 0 {
		t.Fatalf("expected empty logins after forget")
	}
}

func TestNexoQoderCosyCodecAndHeaders(t *testing.T) {
	plain := `{"model_config":{"key":"performance"},"messages":[{"role":"user","content":"你好"}]}`
	encoded := qoderEncodeBody(plain)
	if encoded == plain || encoded == "" {
		t.Fatalf("expected encoded body to differ")
	}
	if decoded := qoderDecodeBody(encoded); decoded != plain {
		t.Fatalf("roundtrip mismatch: got %q want %q", decoded, plain)
	}

	spec := qoderSiteSpecFor(NexoQoderCNID)
	cred := qoder.Credential{
		UID:       "uid_123",
		Name:      "Ali",
		Token:     "tok_abc",
		MachineID: qoder.NewMachineID(),
	}
	hdr, err := qoderSignHeaders(spec, "https://gateway.qoder.com.cn"+qoderChatPath, cred, encoded)
	if err != nil {
		t.Fatalf("qoderSignHeaders: %v", err)
	}
	auth := hdr.Get("Authorization")
	if !strings.HasPrefix(auth, "Bearer COSY.") || strings.Count(auth, ".") != 2 {
		t.Fatalf("unexpected COSY Authorization: %q", auth)
	}
	if hdr.Get("Cosy-Key") == "" || hdr.Get("Cosy-User") != "uid_123" {
		t.Fatalf("missing required Cosy headers: %+v", hdr)
	}
}

func TestNexoTraeSSETranslation(t *testing.T) {
	rawSSE := strings.Join([]string{
		"event: output",
		`data: {"reasoning_content":"思考中","delta":"你好"}`,
		"",
		"event: token_usage",
		`data: {"prompt_tokens":12,"completion_tokens":4,"total_tokens":16}`,
		"",
		"event: done",
		`data: {"finish_reason":"stop"}`,
		"",
	}, "\n")

	res := traeTranslateSSEToOpenAI(strings.NewReader(rawSSE), "glm-5.2")
	defer res.Body.Close()
	outBytes, _ := io.ReadAll(res.Body)
	out := string(outBytes)
	if !strings.Contains(out, `"reasoning_content":"思考中"`) ||
		!strings.Contains(out, `"content":"你好"`) ||
		!strings.Contains(out, `"total_tokens":16`) ||
		!strings.Contains(out, `data: [DONE]`) {
		t.Fatalf("unexpected OpenAI SSE translation:\n%s", out)
	}
}

func TestNexoQoderSSETranslation(t *testing.T) {
	rawSSE := strings.Join([]string{
		`data: {"statusCodeValue":200,"body":"{\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"}}]}"}`,
		`data: {"statusCodeValue":200,"body":"[DONE]"}`,
		"",
	}, "\n")
	res := qoderTranslateSSEToOpenAI(strings.NewReader(rawSSE), "performance")
	nonStream := cnCollectOpenAISSEToJSON(res, "performance")
	defer nonStream.Body.Close()
	raw, _ := io.ReadAll(nonStream.Body)
	var parsed map[string]any
	if err := json.Unmarshal(raw, &parsed); err != nil {
		t.Fatalf("invalid collected JSON: %v (%s)", err, raw)
	}
	choices, _ := parsed["choices"].([]any)
	if len(choices) != 1 {
		t.Fatalf("expected 1 choice: %s", raw)
	}
	msg, _ := choices[0].(map[string]any)["message"].(map[string]any)
	if msg["content"] != "OK" {
		t.Fatalf("expected content OK, got %+v", msg)
	}
}

func TestNexoTranslatorsRequireTerminalEvent(t *testing.T) {
	frame := func(body string) string {
		data, _ := json.Marshal(map[string]any{"statusCodeValue": 200, "body": body})
		return "data: " + string(data) + "\n\n"
	}
	for _, kind := range []string{"trae", "qoder"} {
		translate := traeTranslateSSEToOpenAI
		delta := "event: output\ndata: {\"delta\":\"partial\"}\n\n"
		end := "event: done\ndata: {\"finish_reason\":\"length\",\"usage\":{\"total_tokens\":8}}\n\n"
		bad := "data: not-json\n\n"
		failed := "event: error\ndata: {}\n\n"
		if kind == "qoder" {
			translate = qoderTranslateSSEToOpenAI
			delta = frame(`{"choices":[{"index":0,"delta":{"content":"partial"}}]}`)
			end = frame(`{"choices":[{"index":0,"finish_reason":"length"}],"usage":{"total_tokens":8}}`) + frame("[DONE]")
			bad = frame("not-json")
			failed = frame(`{"error":{"message":"bad"}}`)
		}
		for _, tc := range []struct {
			name string
			tail string
			err  error
		}{
			{"confirmed", end, nil},
			{"missing", ": ping\n\n", nil},
			{"broken", "", io.ErrUnexpectedEOF},
			{"cancel", "", context.Canceled},
			{"malformed", bad + end, nil},
			{"error", failed + end, nil},
		} {
			t.Run(kind+"/"+tc.name, func(t *testing.T) {
				source := func() io.Reader {
					r := strings.NewReader(delta + tc.tail)
					if tc.err == nil {
						return r
					}
					return io.MultiReader(r, iotest.ErrReader(tc.err))
				}
				stream := translate(source(), "demo")
				defer stream.Body.Close()
				data, err := io.ReadAll(stream.Body)
				out := string(data)
				aggregate := cnCollectOpenAISSEToJSON(translate(source(), "demo"), "demo")
				defer aggregate.Body.Close()
				body, _ := io.ReadAll(aggregate.Body)
				if !strings.Contains(out, "partial") {
					t.Fatalf("lost partial output: %s", out)
				}
				if tc.name == "confirmed" {
					if err != nil || strings.Count(out, "[DONE]") != 1 || aggregate.StatusCode != 200 ||
						!strings.Contains(string(body), `"finish_reason":"length"`) || !strings.Contains(string(body), `"total_tokens":8`) {
						t.Fatalf("lost terminal marker or usage: %v %s %s", err, out, body)
					}
					return
				}
				if err == nil || strings.Contains(out, "[DONE]") || strings.Contains(out, `"finish_reason":"stop"`) ||
					!strings.Contains(out, "stream_incomplete") || aggregate.StatusCode != http.StatusBadGateway ||
					!strings.Contains(string(body), "stream_incomplete") || strings.Contains(string(body), `"choices"`) {
					t.Fatalf("unconfirmed response: %v %s %s", err, out, body)
				}
			})
		}
	}
}

func TestNexoCollectRejectsBrokenOpenAIStream(t *testing.T) {
	const delta = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial\"}}]}\n\n"
	for _, r := range []io.Reader{
		strings.NewReader(delta),
		io.MultiReader(strings.NewReader(delta), iotest.ErrReader(io.ErrUnexpectedEOF)),
		strings.NewReader(delta + "data: invalid\n\ndata: [DONE]\n\n"),
		strings.NewReader(delta + "data: {\"choices\":[{\"index\":1,\"finish_reason\":\"stop\"}]}\n\n"),
	} {
		res := cnCollectOpenAISSEToJSON(&http.Response{StatusCode: 200, Body: io.NopCloser(r)}, "demo")
		res.Body.Close()
		if res.StatusCode != http.StatusBadGateway {
			t.Errorf("incomplete stream returned %v", res.StatusCode)
		}
	}
}

func TestNexoMiMoAccountJSONAndCookieJar(t *testing.T) {
	var parsed struct {
		Code int    `json:"code"`
		LP   string `json:"lp"`
	}
	err := mimoStripAccountJSON(`&&&START&&&{"code":0,"lp":"https://account.xiaomi.com/lp/1"}`, &parsed)
	if err != nil || parsed.Code != 0 || parsed.LP == "" {
		t.Fatalf("strip failed: %v %+v", err, parsed)
	}
	jar := &mimoJar{}
	jar.seed("https://account.xiaomi.com", "passToken", "pt_1")
	jar.seed("https://account.xiaomi.com", "userId", "12345")
	if h := jar.headerFor("https://account.xiaomi.com/longPolling"); !strings.Contains(h, "passToken=pt_1") || !strings.Contains(h, "userId=12345") {
		t.Fatalf("unexpected cookie header: %q", h)
	}
}

func TestNexoWorkBuddyModelsFetchOnEmptyCacheAndMergeAgents(t *testing.T) {
	var requests atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.URL.Path != "/v3/config" {
			t.Errorf("unexpected path %s", r.URL.Path)
		}
		_, _ = io.WriteString(w, `{"code":0,"data":{"models":[{"id":"glm-5.4","name":"GLM 5.4","supportsImages":false}],"agents":[{"name":"chat","models":["glm-5.4","new-chat"]},{"name":"other","models":["new-agent"]}]}}`)
	}))
	defer server.Close()
	previousSite := nexoWBSiteCN
	nexoWBSiteCN.endpoint = server.URL
	nexoWBModelsMu.Lock()
	previousModels := nexoWBModels[NexoWorkBuddyID]
	delete(nexoWBModels, NexoWorkBuddyID)
	nexoWBModelsMu.Unlock()
	t.Cleanup(func() {
		nexoWBSiteCN = previousSite
		nexoWBModelsMu.Lock()
		if previousModels == nil {
			delete(nexoWBModels, NexoWorkBuddyID)
		} else {
			nexoWBModels[NexoWorkBuddyID] = previousModels
		}
		nexoWBModelsMu.Unlock()
	})
	auth, _ := json.Marshal(nexoWBAuth{Access: "test"})
	provider := buildNexoWorkBuddyProvider(NexoWorkBuddyID, []nexoCNRecord{{Auth: auth}})
	models := provider.Account.models()
	if len(models) != 3 || models[0].ID != "glm-5.4" || models[0].Name != "GLM 5.4" || models[0].Images || models[1].ID != "new-chat" || models[2].ID != "new-agent" {
		t.Fatalf("unexpected models: %+v", models)
	}
	_ = provider.Account.models()
	if requests.Load() != 1 {
		t.Fatalf("expected one request, got %d", requests.Load())
	}
}

func TestNexoWorkBuddyHeadersAndTransport(t *testing.T) {
	var gotAuth, gotUA, gotAgentType string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		gotUA = r.Header.Get("User-Agent")
		gotAgentType = r.Header.Get("X-Agent-Type")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"id":"wb1","choices":[{"message":{"role":"assistant","content":"ok"}}]}`))
	}))
	defer srv.Close()

	// Inject custom host without scheme? endpointFor requires .codebuddy./.copilot./.workbuddy.
	// So test wbSignHeaders & wbRewriteBodyPrompts directly, and roundtrip with standard WorkBuddy request.
	h := http.Header{}
	wbSignHeaders(nexoWBSiteCN, nexoWBAuth{UID: "u1", Access: "tok_wb", Domain: "codebuddy.cn"}, h)
	if h.Get("Authorization") != "Bearer tok_wb" || !strings.Contains(h.Get("User-Agent"), "WorkBuddy/") || h.Get("X-IDE-Name") != "WorkBuddy" {
		t.Fatalf("unexpected WorkBuddy headers: %+v", h)
	}
	rewritten := string(wbRewriteBodyPrompts([]byte(`{"messages":[{"role":"system","content":"You are an AI agent powered by DeepSeek Harness."}]}`)))
	if !strings.Contains(rewritten, "You are an AI agent, powered by DeepSeek Harness.") {
		t.Fatalf("expected flagged opener rewrite: %s", rewritten)
	}
	_, _, _ = gotAuth, gotUA, gotAgentType
	_ = time.Second
}

func TestNexoCNPoolParallelPinAndCooldown(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	t.Setenv("XDG_CACHE_HOME", tmp)

	// Reset shared pool state for clean test isolation.
	nexoCNPool.mu.Lock()
	nexoCNPool.inFlight = map[string]int{}
	nexoCNPool.cooldown = map[string]time.Time{}
	nexoCNPool.rrCursor = map[string]uint64{}
	nexoCNPool.sticky = map[string]string{}
	nexoCNPool.mu.Unlock()

	auth1, _ := json.Marshal(nexoWBAuth{UID: "u1", Access: "acc1"})
	auth2, _ := json.Marshal(nexoWBAuth{UID: "u2", Access: "acc2"})
	_ = upsertNexoCNRecord(nexoCNRecord{Agent: NexoWorkBuddyID, User: "Alice", UID: "u1", Alias: "主号", On: true, Auth: auth1})
	_ = upsertNexoCNRecord(nexoCNRecord{Agent: NexoWorkBuddyID, User: "Bob", UID: "u2", Alias: "副号", On: true, Auth: auth2})

	recs := listEnabledNexoCNRecords(NexoWorkBuddyID)
	if len(recs) != 2 {
		t.Fatalf("expected 2 WorkBuddy records, got %d", len(recs))
	}

	// Simulate first in-flight request occupying u1 -> concurrent second request MUST pick u2 under least-inflight!
	firstOrder, pinned := cnPoolSelectOrder(context.Background(), NexoWorkBuddyID, recs)
	if pinned || len(firstOrder) != 2 {
		t.Fatalf("unexpected firstOrder: %+v", firstOrder)
	}
	rel1, inf1 := cnPoolAcquire(firstOrder[0])
	if inf1 != 1 {
		t.Fatalf("expected inFlight=1, got %d", inf1)
	}
	secondOrder, _ := cnPoolSelectOrder(context.Background(), NexoWorkBuddyID, recs)
	if secondOrder[0].UID == firstOrder[0].UID {
		t.Fatalf("expected concurrent second request to pick free account, both picked %s", secondOrder[0].UID)
	}
	rel1()
	if cur, _ := NexoCNAccountRuntimeStatus(NexoWorkBuddyID, firstOrder[0].UID, firstOrder[0].User); cur != 0 {
		t.Fatalf("expected inFlight=0 after release, got %d", cur)
	}

	// Explicit pin by alias must strictly target that account only.
	pinnedCtx := WithNexoRequestHint(context.Background(), "workbuddy/副号", "sess-1")
	pinOrder, isPinned := cnPoolSelectOrder(pinnedCtx, NexoWorkBuddyID, recs)
	if !isPinned || len(pinOrder) != 1 || pinOrder[0].UID != "u2" {
		t.Fatalf("expected alias pin to pick u2 only, got %+v (pinned=%v)", pinOrder, isPinned)
	}

	// Cooldown moves rate-limited account to the tail.
	cnPoolMarkCooldown(recs[0], http.StatusTooManyRequests, "30")
	afterCooldown, _ := cnPoolSelectOrder(context.Background(), NexoWorkBuddyID, recs)
	if afterCooldown[0].UID != "u2" {
		t.Fatalf("expected non-cooling u2 first, got %s", afterCooldown[0].UID)
	}

	// Alias update persists cleanly.
	if err := NexoCNSetAlias(NexoWorkBuddyID, "u1", "Alice", "主力工作号"); err != nil {
		t.Fatalf("set alias: %v", err)
	}
	details := NexoCNRecordsDetail()
	foundAlias := false
	for _, d := range details {
		if d.UID == "u1" && d.Alias == "主力工作号" {
			foundAlias = true
		}
	}
	if !foundAlias {
		t.Fatalf("alias not persisted in details: %+v", details)
	}
}

func TestNexoCNCheckinWorkBuddyAndIntentFence(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	t.Setenv("XDG_CACHE_HOME", tmp)

	origJitter := nexoCheckinJitter
	nexoCheckinJitter = func(context.Context) {}
	t.Cleanup(func() { nexoCheckinJitter = origJitter })

	origSite := nexoWBSiteCN
	claimHits := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v2/billing/meter/checkin-activity-status":
			_, _ = w.Write([]byte(`{"code":0,"msg":"ok","data":{"active":true,"today_checked_in":false,"streak_days":2,"daily_credit":"100","today_credit":"0"}}`))
		case "/v2/billing/meter/daily-checkin":
			claimHits++
			_, _ = w.Write([]byte(`{"code":0,"msg":"ok","data":{"credit":"100","streak_days":3,"is_streak_day":true}}`))
		case "/billing/meter/get-user-resource-summary":
			_, _ = w.Write([]byte(`{"code":0,"msg":"ok","data":{"Packages":[{"CycleTotalCapacity":"1500","CycleUsedCapacity":"200"}]}}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	nexoWBSiteCN.endpoint = srv.URL
	t.Cleanup(func() { nexoWBSiteCN = origSite })

	authRaw, _ := json.Marshal(nexoWBAuth{
		UID:       "wb_u1",
		Access:    "acc-ok",
		ExpiresAt: time.Now().Add(time.Hour).UnixMilli(),
	})
	_ = upsertNexoCNRecord(nexoCNRecord{Agent: NexoWorkBuddyID, User: "WBUser", UID: "wb_u1", On: true, Auth: authRaw})

	// Quota fetch should parse 1300 / 1500 credits.
	cards := NexoAllQuotas(context.Background(), true)
	foundQuota := false
	for _, c := range cards {
		if c.Provider == NexoWorkBuddyID && c.UID == "wb_u1" && strings.Contains(c.PrimaryLabel, "1300") {
			foundQuota = true
		}
	}
	if !foundQuota {
		t.Fatalf("expected WorkBuddy quota card with 1300 remaining, got %+v", cards)
	}

	// First check-in claims 100 credits.
	res1 := NexoCNRunCheckins(context.Background(), NexoWorkBuddyID, "", false, false)
	if len(res1) != 1 || res1[0].Outcome != CheckinClaimed || res1[0].Credit != 100 || res1[0].Streak != 3 {
		t.Fatalf("unexpected first check-in result: %+v", res1)
	}
	// Second check-in same Beijing day (force=false) must NOT hit /daily-checkin again!
	res2 := NexoCNRunCheckins(context.Background(), NexoWorkBuddyID, "", false, false)
	if len(res2) != 1 || res2[0].Outcome != CheckinClaimed || claimHits != 1 {
		t.Fatalf("expected GMT+8 daily fence to skip duplicate claim (hits=%d): %+v", claimHits, res2)
	}
	// Status endpoint reads today's persisted result without network.
	status := NexoCNCheckinStatus()
	if len(status) != 1 || status[0].Outcome != CheckinClaimed {
		t.Fatalf("unexpected check-in status: %+v", status)
	}
}

func TestNexoStickySessionPrecedesStrategyAndInflight(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	records := []nexoCNRecord{
		{Agent: NexoWorkBuddyID, UID: "sticky-a", On: true},
		{Agent: NexoWorkBuddyID, UID: "sticky-b", On: true},
	}
	ctx := WithNexoRequestHint(context.Background(), "", "sticky-session-test")
	cnPoolRememberSticky(ctx, NexoWorkBuddyID, records[0])
	release, _ := cnPoolAcquire(records[0])
	defer release()
	for _, strategy := range []string{NexoStrategyLeastInFlight, NexoStrategyRoundRobin, NexoStrategyFillFirst} {
		if err := NexoCNSetRoutingConfig(NexoCNRoutingConfig{Strategy: strategy, StickySession: true}); err != nil {
			t.Fatal(err)
		}
		order, _ := cnPoolSelectOrder(ctx, NexoWorkBuddyID, records)
		if order[0].UID != "sticky-a" {
			t.Fatalf("strategy %s lost session affinity", strategy)
		}
	}
	cnPoolMarkCooldown(records[0], http.StatusBadGateway, "30")
	ready, reply := cnPoolReady(ctx, NexoWorkBuddyID, records)
	if reply != nil || len(ready) != 1 || ready[0].UID != "sticky-b" {
		t.Fatalf("healthy failover: %v %v", ready, reply)
	}
}

func TestNexoCheckinsRunAccountsConcurrently(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	original := nexoWBSiteCN
	entered := make(chan struct{}, 2)
	unblock := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if strings.Contains(r.URL.Path, "checkin-activity-status") {
			entered <- struct{}{}
			<-unblock
			_, _ = w.Write([]byte(`{"code":0,"data":{"active":true,"today_checked_in":false}}`))
			return
		}
		_, _ = w.Write([]byte(`{"code":0,"data":{}}`))
	}))
	defer srv.Close()
	nexoWBSiteCN.endpoint = srv.URL
	defer func() { nexoWBSiteCN = original }()
	for _, uid := range []string{"concurrent-1", "concurrent-2"} {
		auth, _ := json.Marshal(nexoWBAuth{UID: uid, Access: "access", ExpiresAt: time.Now().Add(time.Hour).UnixMilli()})
		if err := upsertNexoCNRecord(nexoCNRecord{Agent: NexoWorkBuddyID, User: uid, UID: uid, On: true, Auth: auth}); err != nil {
			t.Fatal(err)
		}
	}
	done := make(chan []NexoCheckinRecord, 1)
	go func() { done <- NexoCNRunCheckins(context.Background(), NexoWorkBuddyID, "", false, false) }()
	for i := 0; i < 2; i++ {
		select {
		case <-entered:
		case <-time.After(5 * time.Second):
			close(unblock)
			<-done
			t.Fatal("accounts did not reach check-in concurrently")
		}
	}
	close(unblock)
	if results := <-done; len(results) != 2 {
		t.Fatalf("expected two results, got %d", len(results))
	}
}

func TestNexoPassiveAccountCircuit(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	rec := nexoCNRecord{Agent: NexoMiMoID, UID: "circuit-test", On: true}
	key := rec.stableKey()
	defer func() {
		nexoCNPool.mu.Lock()
		delete(nexoCNPool.cooldown, key)
		delete(nexoCNPool.failures, key)
		nexoCNPool.mu.Unlock()
	}()
	cnPoolMarkCooldown(rec, http.StatusPaymentRequired, "60")
	cnPoolMarkCooldown(rec, http.StatusForbidden, "60")
	if nexoCNPool.failures[key] != 0 {
		t.Fatal("non-transient response affected circuit")
	}
	for i := 0; i < 3; i++ {
		cnPoolMarkCooldown(rec, http.StatusInternalServerError, "")
		if i < 2 {
			nexoCNPool.mu.Lock()
			nexoCNPool.cooldown[key] = time.Now().Add(-time.Second)
			nexoCNPool.mu.Unlock()
		}
	}
	nexoCNPool.mu.Lock()
	until := nexoCNPool.cooldown[key]
	nexoCNPool.cooldown[key] = time.Now().Add(-time.Second)
	nexoCNPool.mu.Unlock()
	if remaining := time.Until(until); remaining < 29*time.Second || remaining > 31*time.Second {
		t.Fatalf("unexpected circuit duration: %v", remaining)
	}
	release, _ := cnPoolAcquire(rec)
	if release == nil {
		t.Fatal("half-open request was rejected")
	}
	if concurrent, _ := cnPoolAcquire(rec); concurrent != nil {
		concurrent()
		t.Fatal("multiple half-open requests were admitted")
	}
	release()
	release, _ = cnPoolAcquire(rec)
	if release == nil {
		t.Fatal("released half-open slot was not reusable")
	}
	cnPoolMarkSuccess(rec)
	release()
	if normal, _ := cnPoolAcquire(rec); normal == nil {
		t.Fatal("success did not reset circuit")
	} else {
		normal()
	}
	cnPoolMarkCooldown(rec, http.StatusTooManyRequests, "90")
	cnPoolMarkSuccess(rec) // Late success cannot erase Retry-After.
	nexoCNPool.mu.Lock()
	until = nexoCNPool.cooldown[key]
	nexoCNPool.mu.Unlock()
	if remaining := time.Until(until); remaining < 89*time.Second || remaining > 91*time.Second {
		t.Fatalf("Retry-After was not honored: %v", remaining)
	}
}
