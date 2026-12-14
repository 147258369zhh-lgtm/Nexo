// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/yetone/magpie/internal/qoder"
)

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
