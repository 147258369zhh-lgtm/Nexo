package provider

import (
	"context"
	"testing"
	"time"
)

func TestNexoQuotaRoutingStrategies(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	records := []nexoCNRecord{{Agent: NexoWorkBuddyID, UID: "quota-a", On: true}, {Agent: NexoWorkBuddyID, UID: "quota-b", On: true}}
	put := func(r nexoCNRecord, used float64, reset time.Time) {
		nexoCNQuotaCacheMu.Lock()
		nexoCNQuotaCache[r.stableKey()] = struct {
			at   time.Time
			card NexoQuotaCard
		}{now, NexoQuotaCard{Windows: []NexoQuotaWindow{{Name: "Weekly", Used: used, ResetsAt: reset.Format(time.RFC3339)}}}}
		nexoCNQuotaCacheMu.Unlock()
	}
	t.Cleanup(func() {
		nexoCNQuotaCacheMu.Lock()
		for _, r := range records {
			delete(nexoCNQuotaCache, r.stableKey())
		}
		nexoCNQuotaCacheMu.Unlock()
	})
	put(records[0], 90, now.Add(time.Hour))
	put(records[1], 20, now.Add(2*time.Hour))
	for _, tc := range []struct {
		strategy string
		want     int
	}{{NexoStrategySmart, 0}, {NexoStrategyPace, 1}} {
		if normalizeNexoCNRoutingConfig(NexoCNRoutingConfig{Strategy: tc.strategy}).Strategy != tc.strategy {
			t.Fatal("strategy rejected")
		}
		a, as := nexoCNQuotaRoutingScore(records[0], tc.strategy, now)
		b, bs := nexoCNQuotaRoutingScore(records[1], tc.strategy, now)
		if !a || !b || (as > bs) != (tc.want == 0) {
			t.Fatalf("%s scores %v %v", tc.strategy, as, bs)
		}
	}
	if known, _ := nexoCNQuotaRoutingScore(records[0], NexoStrategySmart, now.Add(nexoCNQuotaTTL)); known {
		t.Fatal("stale quota used")
	}
	put(records[0], 100, now.Add(time.Hour))
	if known, _ := nexoCNQuotaRoutingScore(records[0], NexoStrategySmart, now); known {
		t.Fatal("exhausted quota used")
	}
}

func TestNexoQuotaStrategyPinAndSticky(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	records := []nexoCNRecord{{Agent: NexoWorkBuddyID, UID: "pin-a", On: true}, {Agent: NexoWorkBuddyID, UID: "pin-b", On: true}}
	if err := NexoCNSetRoutingConfig(NexoCNRoutingConfig{Strategy: NexoStrategySmart, StickySession: true}); err != nil {
		t.Fatal(err)
	}
	ctx := WithNexoRequestHint(context.Background(), "", "quota-test")
	cnPoolRememberSticky(ctx, NexoWorkBuddyID, records[1])
	order, _ := cnPoolSelectOrder(ctx, NexoWorkBuddyID, records)
	if order[0].UID != "pin-b" {
		t.Fatal("sticky account lost")
	}
	pinned, ok := cnPoolSelectOrder(WithNexoRequestHint(ctx, "workbuddy/pin-a", "quota-test"), NexoWorkBuddyID, records)
	if !ok || len(pinned) != 1 || pinned[0].UID != "pin-a" {
		t.Fatal("explicit pin lost")
	}
}

func TestNexoQuotaRoutingExpiryAndUnknown(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	expiry := now.Add(2 * time.Hour).Format(time.RFC3339)
	card := NexoQuotaCard{Windows: []NexoQuotaWindow{{Name: "Weekly", Used: 20, Limit: 100, RunsOut: 20, RunsOutAt: expiry, ResetsAt: expiry}}}
	if known, score := nexoQuotaRoutingScore(card, now, NexoStrategyPace, now); !known || score != 40 {
		t.Fatalf("expiry score %v %v", known, score)
	}
	if known, _ := nexoQuotaRoutingScore(card, now, NexoStrategySmart, now.Add(3*time.Hour)); known {
		t.Fatal("expired or stale reading used")
	}
	card.Windows[0].RunsOutAt = ""
	card.Windows[0].ResetsAt = ""
	if known, _ := nexoQuotaRoutingScore(card, now, NexoStrategySmart, now); known {
		t.Fatal("unknown deadline used")
	}
}

func TestNexoNativeRoutingOrder(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	if err := NexoCNSetRoutingConfig(NexoCNRoutingConfig{Strategy: NexoStrategyPace, StickySession: true}); err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	logins := []Login{{Agent: "codex", User: "a", On: true}, {Agent: "codex", User: "b", On: true}}
	key := "codex/" + LoginID("codex", "b")
	nexoNativeQuotaCache.Lock()
	nexoNativeQuotaCache.cards[key] = struct {
		at   time.Time
		card NexoQuotaCard
	}{now, NexoQuotaCard{Windows: []NexoQuotaWindow{{Name: "Weekly", Used: 10, ResetsAt: now.Add(time.Hour).Format(time.RFC3339)}}}}
	nexoNativeQuotaCache.Unlock()
	t.Cleanup(func() {
		nexoNativeQuotaCache.Lock()
		delete(nexoNativeQuotaCache.cards, key)
		nexoNativeQuotaCache.Unlock()
	})
	pins, sticky := NexoNativeRoutingOrder("codex", logins)
	if !sticky || len(pins) != 2 || pins[0] != "codex/b" {
		t.Fatalf("unexpected ordering %v sticky %v", pins, sticky)
	}
}

func TestNexoQuotaPaceUsesWeeklyWindowAndSmartUsesExactReset(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	card := NexoQuotaCard{Windows: []NexoQuotaWindow{
		{Name: "5 hours", Span: 5 * time.Hour, Used: 0, ResetsAt: now.Add(time.Minute).Format(time.RFC3339)},
		{Name: "7 days", Span: 7 * 24 * time.Hour, Used: 80, ResetsAt: now.Add(10 * time.Hour).Format(time.RFC3339)},
	}}
	if known, score := nexoQuotaRoutingScore(card, now, NexoStrategyPace, now); !known || score != 2 {
		t.Fatalf("weekly pace score %v %v", known, score)
	}
	card.Windows = card.Windows[:1]
	if known, _ := nexoQuotaRoutingScore(card, now, NexoStrategyPace, now); known {
		t.Fatal("short window treated as weekly")
	}
	_, earlier := nexoQuotaRoutingScore(card, now, NexoStrategySmart, now)
	card.Windows[0].ResetsAt = now.Add(30 * time.Minute).Format(time.RFC3339)
	_, later := nexoQuotaRoutingScore(card, now, NexoStrategySmart, now)
	if earlier <= later {
		t.Fatalf("smart reset order %v %v", earlier, later)
	}
}
