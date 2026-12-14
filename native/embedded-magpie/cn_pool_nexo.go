// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// ---- Request Context Hints (Account Pin & Session Affinity) ----------------

type nexoHintContextKey struct{}

// NexoRequestHint carries optional account pinning and stable session identity
// from daemonGateway through Magpie's gateway down to CN account transports.
type NexoRequestHint struct {
	AccountPin string
	SessionID  string
}

func WithNexoRequestHint(ctx context.Context, accountPin, sessionID string) context.Context {
	accountPin = strings.TrimSpace(accountPin)
	sessionID = strings.TrimSpace(sessionID)
	if accountPin == "" && sessionID == "" {
		return ctx
	}
	return context.WithValue(ctx, nexoHintContextKey{}, NexoRequestHint{
		AccountPin: accountPin,
		SessionID:  sessionID,
	})
}

func nexoRequestHintFrom(ctx context.Context) NexoRequestHint {
	if ctx == nil {
		return NexoRequestHint{}
	}
	h, _ := ctx.Value(nexoHintContextKey{}).(NexoRequestHint)
	return h
}

// MatchesNexoCNAccount reports whether pin targets one of Nexo's pure-Go CN agents.
func MatchesNexoCNAccount(pin string) bool {
	pin = strings.TrimSpace(pin)
	if pin == "" {
		return false
	}
	if pid, _, ok := strings.Cut(pin, "/"); ok {
		return IsNexoCNAgent(pid)
	}
	for _, r := range listNexoCNRecords("") {
		if nexoCNRecordMatchesPin(r, pin) {
			return true
		}
	}
	return false
}

func nexoCNRecordMatchesPin(rec nexoCNRecord, pin string) bool {
	pin = strings.TrimSpace(pin)
	if pin == "" {
		return false
	}
	if pid, rest, ok := strings.Cut(pin, "/"); ok {
		if !strings.EqualFold(strings.TrimSpace(pid), rec.Agent) {
			return false
		}
		pin = strings.TrimSpace(rest)
	}
	if pin == "" {
		return false
	}
	if rec.UID != "" && strings.EqualFold(rec.UID, pin) {
		return true
	}
	if rec.User != "" && strings.EqualFold(rec.User, pin) {
		return true
	}
	if rec.Alias != "" && strings.EqualFold(rec.Alias, pin) {
		return true
	}
	return false
}

// ---- Multi-Account Routing Policy Config -----------------------------------

const (
	NexoStrategyLeastInFlight = "least-inflight"
	NexoStrategyRoundRobin    = "round-robin"
	NexoStrategyFillFirst     = "fill-first"
)

type NexoCNRoutingConfig struct {
	Strategy      string `json:"strategy"`
	StickySession bool   `json:"stickySession"`
	CooldownSec   int    `json:"cooldownSec"`
}

func defaultNexoCNRoutingConfig() NexoCNRoutingConfig {
	return NexoCNRoutingConfig{
		Strategy:      NexoStrategyLeastInFlight,
		StickySession: true,
		CooldownSec:   45,
	}
}

func normalizeNexoCNRoutingConfig(cfg NexoCNRoutingConfig) NexoCNRoutingConfig {
	switch strings.ToLower(strings.TrimSpace(cfg.Strategy)) {
	case NexoStrategyRoundRobin:
		cfg.Strategy = NexoStrategyRoundRobin
	case NexoStrategyFillFirst:
		cfg.Strategy = NexoStrategyFillFirst
	default:
		cfg.Strategy = NexoStrategyLeastInFlight
	}
	if cfg.CooldownSec <= 0 {
		cfg.CooldownSec = 45
	}
	if cfg.CooldownSec > 600 {
		cfg.CooldownSec = 600
	}
	return cfg
}

var nexoCNRoutingMu sync.Mutex

func nexoCNRoutingConfigPath() string {
	return filepath.Join(filepath.Dir(Path()), "nexo-cn-routing.json")
}

func NexoCNGetRoutingConfig() NexoCNRoutingConfig {
	nexoCNRoutingMu.Lock()
	defer nexoCNRoutingMu.Unlock()
	raw, err := os.ReadFile(nexoCNRoutingConfigPath())
	if err != nil {
		return defaultNexoCNRoutingConfig()
	}
	var cfg NexoCNRoutingConfig
	if json.Unmarshal(raw, &cfg) != nil {
		return defaultNexoCNRoutingConfig()
	}
	return normalizeNexoCNRoutingConfig(cfg)
}

func NexoCNSetRoutingConfig(cfg NexoCNRoutingConfig) error {
	cfg = normalizeNexoCNRoutingConfig(cfg)
	nexoCNRoutingMu.Lock()
	defer nexoCNRoutingMu.Unlock()
	path := nexoCNRoutingConfigPath()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// ---- Concurrent Multi-Account Runtime Pool ---------------------------------

type nexoCNPoolRuntime struct {
	mu       sync.Mutex
	inFlight map[string]int
	cooldown map[string]time.Time
	rrCursor map[string]uint64
	sticky   map[string]string
}

var nexoCNPool = &nexoCNPoolRuntime{
	inFlight: map[string]int{},
	cooldown: map[string]time.Time{},
	rrCursor: map[string]uint64{},
	sticky:   map[string]string{},
}

func NexoCNAccountRuntimeStatus(agent, uid, user string) (inFlight int, cooldownUntil int64) {
	key := strings.ToLower(strings.TrimSpace(agent)) + "|" + firstNonEmpty(strings.TrimSpace(uid), strings.ToLower(strings.TrimSpace(user)))
	now := time.Now()
	nexoCNPool.mu.Lock()
	defer nexoCNPool.mu.Unlock()
	inFlight = nexoCNPool.inFlight[key]
	if until, ok := nexoCNPool.cooldown[key]; ok && until.After(now) {
		cooldownUntil = until.UnixMilli()
	}
	return inFlight, cooldownUntil
}

// cnPoolSelectOrder orders candidate accounts for a request according to:
// 1. Explicit account pin (X-Magpie-Account / X-Nexo-Account) — strict match only.
// 2. Active health (skipping cooling-down accounts first, keeping them at tail for failover).
// 3. Configured strategy (least-inflight default for true parallel multi-account execution,
//    round-robin, or fill-first), with optional sticky session preference when idle.
func cnPoolSelectOrder(ctx context.Context, agent string, records []nexoCNRecord) (ordered []nexoCNRecord, pinned bool) {
	hint := nexoRequestHintFrom(ctx)
	if hint.AccountPin != "" {
		// Allow pinned requests to target even temporarily disabled accounts? Keep enabled first,
		// fallback to all records for that agent so explicit pinning can test/use any saved slot.
		all := records
		if len(all) == 0 {
			all = listNexoCNRecords(agent)
		}
		var matched []nexoCNRecord
		for _, r := range all {
			if nexoCNRecordMatchesPin(r, hint.AccountPin) {
				matched = append(matched, r)
			}
		}
		if len(matched) == 0 {
			for _, r := range listNexoCNRecords(agent) {
				if nexoCNRecordMatchesPin(r, hint.AccountPin) {
					matched = append(matched, r)
				}
			}
		}
		return matched, true
	}
	if len(records) <= 1 {
		return records, false
	}

	cfg := NexoCNGetRoutingConfig()
	now := time.Now()

	nexoCNPool.mu.Lock()
	cursor := nexoCNPool.rrCursor[agent]
	nexoCNPool.rrCursor[agent] = cursor + 1

	stickyKey := ""
	if cfg.StickySession && hint.SessionID != "" {
		stickyKey = nexoCNPool.sticky[agent+"|"+hint.SessionID]
	}

	type scored struct {
		rec      nexoCNRecord
		origIdx  int
		rotIdx   int
		inFlight int
		cooling  bool
		isSticky bool
	}
	n := len(records)
	offset := int(cursor % uint64(n))
	items := make([]scored, 0, n)
	for i, r := range records {
		k := r.stableKey()
		inf := nexoCNPool.inFlight[k]
		until := nexoCNPool.cooldown[k]
		cooling := until.After(now)
		items = append(items, scored{
			rec:      r,
			origIdx:  i,
			rotIdx:   (i - offset + n) % n,
			inFlight: inf,
			cooling:  cooling,
			isSticky: stickyKey != "" && k == stickyKey,
		})
	}
	nexoCNPool.mu.Unlock()

	sort.SliceStable(items, func(i, j int) bool {
		a, b := items[i], items[j]
		if a.cooling != b.cooling {
			return !a.cooling
		}
		switch cfg.Strategy {
		case NexoStrategyFillFirst:
			if a.isSticky != b.isSticky && a.inFlight == 0 && b.inFlight == 0 {
				return a.isSticky
			}
			return a.origIdx < b.origIdx
		case NexoStrategyRoundRobin:
			return a.rotIdx < b.rotIdx
		default: // least-inflight: maximizes concurrency across multiple accounts
			if a.inFlight != b.inFlight {
				return a.inFlight < b.inFlight
			}
			if a.isSticky != b.isSticky {
				return a.isSticky
			}
			return a.rotIdx < b.rotIdx
		}
	})

	out := make([]nexoCNRecord, 0, len(items))
	for _, it := range items {
		out = append(out, it.rec)
	}
	return out, false
}

func cnPoolAcquire(rec nexoCNRecord) (release func(), inFlightNow int) {
	k := rec.stableKey()
	nexoCNPool.mu.Lock()
	nexoCNPool.inFlight[k]++
	inFlightNow = nexoCNPool.inFlight[k]
	nexoCNPool.mu.Unlock()

	var once sync.Once
	release = func() {
		once.Do(func() {
			nexoCNPool.mu.Lock()
			if cur := nexoCNPool.inFlight[k]; cur <= 1 {
				delete(nexoCNPool.inFlight, k)
			} else {
				nexoCNPool.inFlight[k] = cur - 1
			}
			nexoCNPool.mu.Unlock()
		})
	}
	return release, inFlightNow
}

func cnPoolMarkCooldown(rec nexoCNRecord, status int, retryAfterHeader string) {
	cfg := NexoCNGetRoutingConfig()
	dur := time.Duration(cfg.CooldownSec) * time.Second
	if s := strings.TrimSpace(retryAfterHeader); s != "" {
		if secs, err := strconv.Atoi(s); err == nil && secs > 0 {
			dur = time.Duration(secs) * time.Second
		}
	}
	if status == http.StatusForbidden {
		if dur < 120*time.Second {
			dur = 120 * time.Second
		}
	}
	if dur > 10*time.Minute {
		dur = 10 * time.Minute
	}
	k := rec.stableKey()
	nexoCNPool.mu.Lock()
	nexoCNPool.cooldown[k] = time.Now().Add(dur)
	nexoCNPool.mu.Unlock()
}

func cnPoolRememberSticky(ctx context.Context, agent string, rec nexoCNRecord) {
	hint := nexoRequestHintFrom(ctx)
	if hint.SessionID == "" {
		return
	}
	nexoCNPool.mu.Lock()
	if len(nexoCNPool.sticky) > 512 {
		nexoCNPool.sticky = map[string]string{}
	}
	nexoCNPool.sticky[agent+"|"+hint.SessionID] = rec.stableKey()
	nexoCNPool.mu.Unlock()
}

type cnReleaseReadCloser struct {
	io.ReadCloser
	release func()
}

func (c *cnReleaseReadCloser) Close() error {
	var err error
	if c.ReadCloser != nil {
		err = c.ReadCloser.Close()
	}
	if c.release != nil {
		c.release()
	}
	return err
}

func cnWrapResponseWithPool(res *http.Response, release func(), agent string, rec nexoCNRecord, model, fallbackReason string, inFlightNow int) *http.Response {
	if res == nil {
		if release != nil {
			release()
		}
		return nil
	}
	if res.Header == nil {
		res.Header = http.Header{}
	}
	res.Header.Set("X-Nexo-Upstream-Provider", agent)
	res.Header.Set("X-Nexo-Upstream-Account", rec.displayLabel())
	if rec.UID != "" {
		res.Header.Set("X-Nexo-Upstream-Uid", rec.UID)
	}
	if model != "" {
		res.Header.Set("X-Nexo-Upstream-Model", model)
	}
	res.Header.Set("X-Nexo-Pool-Inflight", strconv.Itoa(inFlightNow))
	if fallbackReason != "" {
		res.Header.Set("X-Nexo-Route-Fallback", fallbackReason)
	}
	if release != nil {
		res.Body = &cnReleaseReadCloser{ReadCloser: res.Body, release: release}
	}
	return res
}

func cnExtractRequestModel(body []byte) string {
	var parsed struct {
		Model string `json:"model"`
	}
	if json.Unmarshal(body, &parsed) == nil {
		return strings.TrimSpace(parsed.Model)
	}
	return ""
}
