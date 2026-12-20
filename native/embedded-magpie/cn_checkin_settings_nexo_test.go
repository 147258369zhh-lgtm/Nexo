package provider

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestNexoCheckinSettingsAndManualOverride(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	t.Setenv("XDG_CACHE_HOME", tmp)
	account := nexoCNRecord{Agent: NexoWorkBuddyAIID, User: "bulk-test", UID: "bulk-uid", On: true}
	if err := upsertNexoCNRecord(account); err != nil {
		t.Fatal(err)
	}
	if !NexoAgentSupportsCheckin(NexoWorkBuddyAIID) {
		t.Fatal("international WorkBuddy missing check-in")
	}
	if _, err := NexoSetCheckinEnabled(account.Agent, "", false); err != nil {
		t.Fatal(err)
	}
	if _, err := NexoSetCheckinEnabled(account.Agent, account.UID, false); err != nil {
		t.Fatal(err)
	}
	settings, err := NexoGetCheckinSettings()
	if err != nil {
		t.Fatal(err)
	}
	if settings.platformEnabled(account.Agent) || settings.accountEnabled(account.stableKey()) {
		t.Fatal("exclusions not persisted")
	}
	if got := NexoCNRunCheckins(context.Background(), account.Agent, "", false, false); len(got) != 0 {
		t.Fatalf("bulk included excluded account: %+v", got)
	}
	// A saved action-required result makes the individual request deterministic
	// while proving that exclusions do not suppress an explicit account request.
	today := nexoCheckinNowFunc().In(time.Local).Format("2006-01-02")
	nexoCheckinMu.Lock()
	err = nexoWriteCheckinStateLocked(map[string]NexoCheckinRecord{account.stableKey(): {Agent: account.Agent, User: account.User, Day: today, Outcome: CheckinActionRequired}})
	nexoCheckinMu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	got := NexoCNRunCheckins(context.Background(), account.Agent, account.User, false, false)
	if len(got) != 1 || got[0].Outcome != CheckinActionRequired {
		t.Fatalf("manual result: %+v", got)
	}
	if _, err := NexoSetCheckinEnabled(account.Agent, "", true); err != nil {
		t.Fatal(err)
	}
	settings, err = NexoGetCheckinSettings()
	if err != nil || !settings.platformEnabled(account.Agent) || settings.accountEnabled(account.stableKey()) {
		t.Fatalf("independent switches: %+v, %v", settings, err)
	}
}

func TestNexoTraeActionRequiredOnlyForExplicitSignout(t *testing.T) {
	if got := mapTraeCheckinRefused(traeSignedOut, "", false); got.Outcome != CheckinActionRequired || got.Message == "" {
		t.Fatalf("expired login must wait for user: %+v", got)
	}
	if got := mapTraeCheckinRefused(traeOwnAppOnly, "", false); got.Outcome != CheckinFailed {
		t.Fatalf("rate limit must remain retryable: %+v", got)
	}
}

func TestNexoCheckinPendingFenceSurvivesForce(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	t.Setenv("XDG_CACHE_HOME", tmp)
	account := nexoCNRecord{Agent: NexoWorkBuddyAIID, User: "pending-test", UID: "pending-uid", On: true}
	if err := upsertNexoCNRecord(account); err != nil {
		t.Fatal(err)
	}
	today := nexoCheckinNowFunc().In(time.Local).Format("2006-01-02")
	nexoCheckinMu.Lock()
	err := nexoWriteCheckinStateLocked(map[string]NexoCheckinRecord{account.stableKey(): {Agent: account.Agent, User: account.User, Day: today, Outcome: "pending"}})
	nexoCheckinMu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	for _, force := range []bool{false, true} {
		got := NexoCNRunCheckins(context.Background(), account.Agent, account.User, force, false)
		if len(got) != 1 || got[0].Outcome != "pending" {
			t.Fatalf("force=%v: %+v", force, got)
		}
	}
}

type nexoCheckinRoundTrip func(*http.Request) (*http.Response, error)

func (f nexoCheckinRoundTrip) RoundTrip(req *http.Request) (*http.Response, error) {
	return f(req)
}

func TestNexoWorkBuddyInternationalCheckin(t *testing.T) {
	tests := []struct {
		name      string
		responses []string
		outcome   string
		credit    float64
		streak    int
	}{
		{"claim camel", []string{`{"code":0,"data":{"active":true,"todayCheckedIn":false,"dailyCredit":25}}`, `{"code":0,"data":{"credit":25,"streakDays":3}}`}, CheckinClaimed, 25, 3},
		{"already camel", []string{`{"code":0,"data":{"active":true,"todayCheckedIn":true,"todayCredit":25,"streakDays":2}}`}, CheckinDone, 25, 2},
		{"conflicting checked", []string{`{"code":0,"data":{"active":true,"today_checked_in":false,"todayCheckedIn":true}}`}, CheckinDone, 0, 0},
		{"missing active", []string{`{"code":0,"data":{"todayCheckedIn":false}}`}, CheckinFailed, 0, 0},
		{"null active", []string{`{"code":0,"data":{"active":null,"todayCheckedIn":false}}`}, CheckinFailed, 0, 0},
		{"missing checked", []string{`{"code":0,"data":{"active":true}}`}, CheckinFailed, 0, 0},
		{"null checked", []string{`{"code":0,"data":{"active":true,"todayCheckedIn":null}}`}, CheckinFailed, 0, 0},
		{"unauthorized and probe offline", []string{`{"code":0,"data":{"active":true,"todayCheckedIn":false}}`, "401", "offline"}, CheckinFailed, 0, 0},
		{"submit offline", []string{`{"code":0,"data":{"active":true,"todayCheckedIn":false}}`, "offline"}, "pending", 0, 0},
		{"expired login", []string{`{"code":0,"data":{"active":true,"todayCheckedIn":false}}`, "401", "401"}, CheckinActionRequired, 0, 0},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			var paths []string
			client := &http.Client{Transport: nexoCheckinRoundTrip(func(req *http.Request) (*http.Response, error) {
				paths = append(paths, req.URL.Path)
				if req.URL.Scheme != "https" || req.URL.Host != "www.workbuddy.ai" || req.Method != http.MethodPost {
					t.Errorf("unexpected request: %s %s", req.Method, req.URL)
				}
				if len(paths) > len(tt.responses) {
					t.Fatalf("unexpected request %s", req.URL.Path)
				}
				body := tt.responses[len(paths)-1]
				if body == "offline" {
					return nil, errors.New("offline")
				}
				status := http.StatusOK
				if body == "401" {
					status = http.StatusUnauthorized
					body = ""
				}
				return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(body)), Header: make(http.Header)}, nil
			})}
			got := runNexoWorkBuddyCheckinWithClient(context.Background(), nexoWBSiteGlobal, nexoWBAuth{Access: "test", UID: "u"}, client)
			if got.Outcome != tt.outcome || got.Credit != tt.credit || got.Streak != tt.streak {
				t.Fatalf("got %+v", got)
			}
			if len(paths) != len(tt.responses) || paths[0] != "/v2/billing/meter/checkin-activity-status" {
				t.Fatalf("paths: %v", paths)
			}
			if len(paths) > 1 && paths[1] != "/v2/billing/meter/daily-checkin" {
				t.Fatalf("paths: %v", paths)
			}
			if len(paths) > 2 && paths[2] != "/billing/meter/get-user-resource-summary" {
				t.Fatalf("paths: %v", paths)
			}
		})
	}
}

func TestNexoSingleCheckinAndRoutingRejectAmbiguousAccounts(t *testing.T) {
	tmp := t.TempDir()
	t.Setenv("HOME", tmp)
	t.Setenv("XDG_CONFIG_HOME", tmp)
	a := nexoCNRecord{Agent: NexoWorkBuddyAIID, User: "shared", UID: "id-1", On: true}
	b := nexoCNRecord{Agent: a.Agent, User: a.User, UID: "id-2", Alias: a.UID, On: true}
	records := []nexoCNRecord{b, a}
	for _, r := range records {
		if err := upsertNexoCNRecord(r); err != nil {
			t.Fatal(err)
		}
	}
	ctx := context.Background()
	got := NexoCNRunCheckins(ctx, a.Agent, a.User, true, false)
	if len(got) != 1 || got[0].Outcome != CheckinFailed {
		t.Fatalf("ambiguous selection was accepted: %+v", got)
	}
	if _, err := NexoSetCheckinEnabled(a.Agent, a.User, false); err == nil {
		t.Fatal("ambiguous setting was applied")
	}
	if _, reply := cnPoolReady(WithNexoRequestHint(ctx, a.User, ""), a.Agent, records); reply == nil || reply.StatusCode != 400 {
		t.Fatal("ambiguous pin was allowed")
	}
	selected, reply := cnPoolReady(WithNexoRequestHint(ctx, a.pinID(), ""), a.Agent, records)
	if reply != nil || len(selected) != 1 || selected[0].UID != a.UID {
		t.Fatal("alias shadowed a canonical pin")
	}
	settings, err := NexoSetCheckinEnabled(a.Agent, a.pinID(), false)
	if err != nil || settings.accountEnabled(a.stableKey()) || !settings.accountEnabled(b.stableKey()) {
		t.Fatal("pin did not select exactly one account")
	}
	got = NexoCNRunCheckins(ctx, a.Agent, a.pinID(), true, false)
	if len(got) != 1 || got[0].UID != a.UID || got[0].Outcome != CheckinActionRequired {
		t.Fatalf("wrong account result: %+v", got)
	}
	for _, r := range NexoCNCheckinStatus() {
		if r.UID == b.UID && r.Outcome != "idle" {
			t.Fatalf("touched second account: %+v", r)
		}
	}
}
