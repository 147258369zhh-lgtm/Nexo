// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"context"
	"encoding/json"
	"io"
	"math"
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

type nexoAttemptKey struct{}

// Android owns retry/backoff. All candidate accounts and protocol variants share
// this single upstream reservation, including re-entry by the Magpie gateway.
func WithNexoAttempt(ctx context.Context) context.Context {
	if _, exists := ctx.Value(nexoAttemptKey{}).(*sync.Once); exists {
		return ctx
	}
	return context.WithValue(ctx, nexoAttemptKey{}, &sync.Once{})
}

func cnReserveAttempt(ctx context.Context) bool {
	if ctx.Err() != nil {
		return false
	}
	once, _ := ctx.Value(nexoAttemptKey{}).(*sync.Once)
	if once == nil {
		return true
	}
	granted := false
	once.Do(func() { granted = true })
	return granted
}

// Only the Android owner may retry a model POST, including after a redirect.
func cnSendModel(req *http.Request) (*http.Response, error) {
	if !cnReserveAttempt(req.Context()) {
		if err := req.Context().Err(); err != nil {
			return nil, err
		}
		return cnErrorResponse(http.StatusBadGateway, "upstream attempt already issued", "upstream_already_attempted"), nil
	}
	client := cnHTTPClient(180 * time.Second)
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	res, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	res.Header.Del("X-Nexo-Local-Error")
	if res.StatusCode >= 300 && res.StatusCode < 400 {
		res.Body.Close()
		return cnErrorResponse(http.StatusBadRequest, "unexpected model endpoint redirect", "invalid_endpoint"), nil
	}
	return res, nil
}

func cnAuthRefreshResult(ctx context.Context, renewed bool) (*http.Response, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if !renewed {
		return cnErrorResponse(http.StatusUnauthorized, "account session expired", "authentication_failed"), nil
	}
	return cnErrorResponse(http.StatusServiceUnavailable, "account refreshed, retry within run budget", "account_refreshed"), nil
}

func cnShouldCoolDown(status int) bool {
	return status == http.StatusTooManyRequests || status >= 500 && status <= 599
}

func cnPoolReady(ctx context.Context, agent string, records []nexoCNRecord) ([]nexoCNRecord, *http.Response) {
	var earliest time.Time
	var ready []nexoCNRecord
	hint := nexoRequestHintFrom(ctx)
	if hint.AccountPin != "" {
		// Resolve before filtering cooldown. A second account with the same
		// display name must never receive a request intended for the first.
		records, _ = cnPoolSelectOrder(ctx, agent, records)
	}
	now := time.Now()
	nexoCNPool.mu.Lock()
	for _, rec := range records {
		if !rec.On || rec.Agent != agent {
			continue
		}
		until := nexoCNPool.cooldown[rec.stableKey()]
		if until.After(now) {
			if earliest.IsZero() || until.Before(earliest) {
				earliest = until
			}
			continue
		}
		ready = append(ready, rec)
	}
	nexoCNPool.mu.Unlock()
	if len(ready) == 0 && !earliest.IsZero() {
		reply := cnErrorResponse(http.StatusTooManyRequests, "account cooling down", "rate_limit_exceeded")
		remaining := earliest.Sub(now)
		seconds := int64(remaining / time.Second)
		if remaining%time.Second != 0 {
			seconds++
		}
		reply.Header.Set("Retry-After", strconv.FormatInt(seconds, 10))
		return nil, reply
	}
	if hint.AccountPin != "" {
		if len(ready) == 0 {
			return nil, cnErrorResponse(http.StatusBadRequest, "pinned account unavailable or ambiguous")
		}
		return ready, nil
	}
	ordered, _ := cnPoolSelectOrder(ctx, agent, ready)
	return ordered, nil
}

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

// Resolve the canonical provider/UID first, then accept only an unambiguous
// legacy name or alias. Account lists may contain duplicate display names.
func nexoUniqueAccount(records []nexoCNRecord, agent, pin string) (nexoCNRecord, bool) {
	var match nexoCNRecord
	matches := 0
	for _, r := range records {
		if agent != "" && r.Agent != agent {
			continue
		}
		if r.pinID() == pin {
			return r, true
		}
		if nexoCNRecordMatchesPin(r, pin) {
			match = r
			matches++
		}
	}
	return match, matches == 1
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
	NexoStrategySmart         = "smart"
	NexoStrategyPace          = "pace"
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
	case NexoStrategySmart, NexoStrategyPace:
		cfg.Strategy = strings.ToLower(strings.TrimSpace(cfg.Strategy))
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
	failures map[string]int
	halfOpen map[string]bool
	rrCursor map[string]uint64
	sticky   map[string]string
}

var nexoCNPool = &nexoCNPoolRuntime{
	inFlight: map[string]int{},
	cooldown: map[string]time.Time{},
	failures: map[string]int{},
	halfOpen: map[string]bool{},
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
//  1. Explicit account pin (X-Magpie-Account / X-Nexo-Account) — strict match only.
//  2. Active health (skipping cooling-down accounts first, keeping them at tail for failover).
//  3. Configured strategy (least-inflight default for true parallel multi-account execution,
//     round-robin, or fill-first), with optional sticky session preference when idle.
func cnPoolSelectOrder(ctx context.Context, agent string, records []nexoCNRecord) (ordered []nexoCNRecord, pinned bool) {
	hint := nexoRequestHintFrom(ctx)
	if hint.AccountPin != "" {
		r, ok := nexoUniqueAccount(records, agent, hint.AccountPin)
		if !ok || !r.On {
			return nil, true
		}
		return []nexoCNRecord{r}, true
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
		rec        nexoCNRecord
		origIdx    int
		rotIdx     int
		inFlight   int
		cooling    bool
		isSticky   bool
		quotaKnown bool
		quotaScore float64
	}
	n := len(records)
	offset := int(cursor % uint64(n))
	items := make([]scored, 0, n)
	for i, r := range records {
		k := r.stableKey()
		inf := nexoCNPool.inFlight[k]
		until := nexoCNPool.cooldown[k]
		cooling := until.After(now)
		known, score := nexoCNQuotaRoutingScore(r, cfg.Strategy, now)
		items = append(items, scored{
			rec:        r,
			origIdx:    i,
			rotIdx:     (i - offset + n) % n,
			inFlight:   inf,
			cooling:    cooling,
			isSticky:   stickyKey != "" && k == stickyKey,
			quotaKnown: known,
			quotaScore: score,
		})
	}
	nexoCNPool.mu.Unlock()

	sort.SliceStable(items, func(i, j int) bool {
		a, b := items[i], items[j]
		if a.cooling != b.cooling {
			return !a.cooling
		}
		if a.isSticky != b.isSticky {
			return a.isSticky
		}
		switch cfg.Strategy {
		case NexoStrategySmart, NexoStrategyPace:
			if a.quotaKnown != b.quotaKnown {
				return a.quotaKnown
			}
			if a.quotaKnown && a.quotaScore != b.quotaScore {
				return a.quotaScore > b.quotaScore
			}
			if a.inFlight != b.inFlight {
				return a.inFlight < b.inFlight
			}
			return a.rotIdx < b.rotIdx
		case NexoStrategyFillFirst:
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

// NexoCNRoutingOrder exposes the same account ordering to Android, which owns retries.
func NexoCNRoutingOrder(agent string) ([]string, bool) {
	cfg := NexoCNGetRoutingConfig()
	if cfg.Strategy != NexoStrategySmart && cfg.Strategy != NexoStrategyPace {
		return nil, cfg.StickySession
	}
	records, _ := cnPoolSelectOrder(context.Background(), agent, listEnabledNexoCNRecords(agent))
	pins := make([]string, 0, len(records))
	for _, record := range records {
		pins = append(pins, record.pinID())
	}
	return pins, cfg.StickySession
}

// Routing uses only recent, successfully fetched quota readings and never performs
// a network request on the model dispatch path.
func nexoCNQuotaRoutingScore(rec nexoCNRecord, strategy string, now time.Time) (bool, float64) {
	nexoCNQuotaCacheMu.Lock()
	cached, ok := nexoCNQuotaCache[rec.stableKey()]
	nexoCNQuotaCacheMu.Unlock()
	if !ok {
		return false, 0
	}
	return nexoQuotaRoutingScore(cached.card, cached.at, strategy, now)
}

func nexoQuotaRoutingScore(card NexoQuotaCard, at time.Time, strategy string, now time.Time) (bool, float64) {
	if strategy != NexoStrategySmart && strategy != NexoStrategyPace {
		return false, 0
	}
	if now.Sub(at) >= nexoCNQuotaTTL || at.After(now) || card.Error != "" {
		return false, 0
	}
	known := false
	score := 0.0
	for _, window := range card.Windows {
		if window.Unlimited || math.IsNaN(window.Used) || math.IsInf(window.Used, 0) || window.Used < 0 || window.Used >= 100 {
			continue
		}
		deadline, _ := time.Parse(time.RFC3339, window.ResetsAt)
		expiry, _ := time.Parse(time.RFC3339, window.RunsOutAt)
		expiring := expiry.After(now) && (deadline.IsZero() || expiry.Before(deadline))
		if strategy == NexoStrategySmart && expiring && (window.Limit <= 0 || window.RunsOut <= 0) {
			continue
		}
		if expiring && strategy == NexoStrategySmart {
			deadline = expiry
		}
		if !deadline.After(now) {
			continue
		}
		hours := deadline.Sub(now).Hours()
		value := -hours
		if strategy == NexoStrategyPace {
			name := strings.ToLower(strings.TrimSpace(window.Name))
			weekly := window.Span == 7*24*time.Hour || (window.Span == 0 && (strings.Contains(name, "week") || strings.Contains(name, "7 day") || strings.Contains(name, "周")))
			if !weekly {
				continue
			}
			remaining := 100 - window.Used
			value = remaining / hours
		}
		if !known || value > score {
			known, score = true, value
		}
	}
	return known, score
}

// NexoNativeRoutingOrder ranks the same saved logins exposed by /accounts.
func NexoNativeRoutingOrder(agent string, logins []Login) ([]string, bool) {
	cfg := NexoCNGetRoutingConfig()
	if cfg.Strategy != NexoStrategySmart && cfg.Strategy != NexoStrategyPace {
		return nil, cfg.StickySession
	}
	type item struct {
		pin   string
		known bool
		score float64
	}
	now := time.Now()
	items := make([]item, 0, len(logins))
	nexoNativeQuotaCache.Lock()
	for _, login := range logins {
		if !login.On || login.Lapsed != "" {
			continue
		}
		pin := agent + "/" + login.User
		cached, ok := nexoNativeQuotaCache.cards[agent+"/"+LoginID(agent, login.User)]
		known, score := false, 0.0
		if ok {
			known, score = nexoQuotaRoutingScore(cached.card, cached.at, cfg.Strategy, now)
		}
		items = append(items, item{pin, known, score})
	}
	nexoNativeQuotaCache.Unlock()
	sort.SliceStable(items, func(i, j int) bool {
		if items[i].known != items[j].known {
			return items[i].known
		}
		return items[i].known && items[i].score > items[j].score
	})
	pins := make([]string, 0, len(items))
	for _, item := range items {
		pins = append(pins, item.pin)
	}
	return pins, cfg.StickySession
}

func cnPoolAcquire(rec nexoCNRecord) (release func(), inFlightNow int) {
	k := rec.stableKey()
	nexoCNPool.mu.Lock()
	if nexoCNPool.cooldown[k].After(time.Now()) || nexoCNPool.halfOpen[k] {
		nexoCNPool.mu.Unlock()
		return nil, 0
	}
	halfOpen := nexoCNPool.failures[k] >= 3
	if halfOpen {
		nexoCNPool.halfOpen[k] = true
	}
	nexoCNPool.inFlight[k]++
	inFlightNow = nexoCNPool.inFlight[k]
	nexoCNPool.mu.Unlock()

	var once sync.Once
	release = func() {
		once.Do(func() {
			nexoCNPool.mu.Lock()
			if halfOpen {
				delete(nexoCNPool.halfOpen, k)
			}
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
	if !cnShouldCoolDown(status) {
		return
	}
	cfg := NexoCNGetRoutingConfig()
	dur := time.Duration(cfg.CooldownSec) * time.Second
	hasRetryAfter := false
	if s := strings.TrimSpace(retryAfterHeader); s != "" {
		if secs, err := strconv.ParseInt(s, 10, 64); err == nil && secs >= 0 {
			dur = time.Duration(min(secs, int64((1<<63-1)/time.Second))) * time.Second
			hasRetryAfter = true
		} else if when, err := http.ParseTime(s); err == nil {
			dur = max(time.Until(when), 0)
			hasRetryAfter = true
		}
	}
	k := rec.stableKey()
	nexoCNPool.mu.Lock()
	nexoCNPool.failures[k]++
	if nexoCNPool.failures[k] >= 3 && !hasRetryAfter {
		dur = 30 * time.Second
	}
	if until := time.Now().Add(dur); until.After(nexoCNPool.cooldown[k]) {
		nexoCNPool.cooldown[k] = until
	}
	nexoCNPool.mu.Unlock()
}

func cnPoolMarkSuccess(rec nexoCNRecord) {
	k := rec.stableKey()
	nexoCNPool.mu.Lock()
	// An older in-flight request can finish after another request was throttled.
	if !nexoCNPool.cooldown[k].After(time.Now()) {
		delete(nexoCNPool.failures, k)
		delete(nexoCNPool.cooldown, k)
	}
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
