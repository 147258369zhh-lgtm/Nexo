// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/yetone/magpie/internal/qoder"
)

// NexoQuotaWindow is a normalized quota or credit bucket returned by /nexo-magpie/quotas.
type NexoQuotaWindow struct {
	Name      string        `json:"name"`
	Span      time.Duration `json:"-"`
	Used      float64       `json:"used"`
	Amount    float64       `json:"amount,omitempty"`
	Limit     float64       `json:"limit,omitempty"`
	Balance   *float64      `json:"balance,omitempty"`
	Unit      string        `json:"unit,omitempty"`
	Display   string        `json:"display,omitempty"`
	ResetsAt  string        `json:"resetsAt,omitempty"`
	RunsOut   float64       `json:"runsOut,omitempty"`
	RunsOutAt string        `json:"runsOutAt,omitempty"`
	Unlimited bool          `json:"unlimited,omitempty"`
	Free      bool          `json:"free,omitempty"`
}

// NexoQuotaCard is a unified per-account / per-provider quota & balance card
// merging Magpie's OAuth/API QuotaReport and Nexo's pure-Go CN credit fetchers.
type NexoQuotaCard struct {
	Provider      string            `json:"provider"`
	Name          string            `json:"name"`
	User          string            `json:"user,omitempty"`
	UID           string            `json:"uid,omitempty"`
	Alias         string            `json:"alias,omitempty"`
	Pin           string            `json:"pin,omitempty"`
	Plan          string            `json:"plan,omitempty"`
	Balance       string            `json:"balance,omitempty"`
	PrimaryLabel  string            `json:"primaryLabel,omitempty"`
	Secondary     string            `json:"secondaryLabel,omitempty"`
	Windows       []NexoQuotaWindow `json:"windows,omitempty"`
	Error         string            `json:"error,omitempty"`
	LowWarning    bool              `json:"lowWarning,omitempty"`
	InFlight      int               `json:"inFlight,omitempty"`
	CooldownUntil int64             `json:"cooldownUntil,omitempty"`
	FetchedAtMs   int64             `json:"fetchedAtMs"`
}

var (
	nexoCNQuotaCacheMu sync.Mutex
	nexoCNQuotaCache   = map[string]struct {
		at   time.Time
		card NexoQuotaCard
	}{}
)

const nexoCNQuotaTTL = 120 * time.Second

var nexoNativeQuotaCache = struct {
	sync.Mutex
	cards map[string]struct {
		at   time.Time
		card NexoQuotaCard
	}
	refreshing  bool
	nextRefresh time.Time
}{cards: make(map[string]struct {
	at   time.Time
	card NexoQuotaCard
})}

// NexoRefreshRoutingQuotas schedules quota reads outside the request dispatch path.
func NexoRefreshRoutingQuotas() {
	cfg := NexoCNGetRoutingConfig()
	if cfg.Strategy != NexoStrategySmart && cfg.Strategy != NexoStrategyPace {
		return
	}
	now := time.Now()
	nexoNativeQuotaCache.Lock()
	if nexoNativeQuotaCache.refreshing || now.Before(nexoNativeQuotaCache.nextRefresh) {
		nexoNativeQuotaCache.Unlock()
		return
	}
	nexoNativeQuotaCache.refreshing = true
	nexoNativeQuotaCache.nextRefresh = now.Add(nexoCNQuotaTTL)
	nexoNativeQuotaCache.Unlock()
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		NexoAllQuotas(ctx, true)
		nexoNativeQuotaCache.Lock()
		nexoNativeQuotaCache.refreshing = false
		nexoNativeQuotaCache.Unlock()
	}()
}

// NexoAllQuotas returns quota/balance cards for all Magpie built-in providers (OAuth + API keys)
// and all Nexo pure-Go CN accounts.
func NexoAllQuotas(ctx context.Context, forceRefresh bool) []NexoQuotaCard {
	now := time.Now()
	var out []NexoQuotaCard

	// 1. Magpie built-in OAuth & API-key QuotaReport (Codex, Claude, Gemini, Copilot, Antigravity, API keys).
	var nativeCards []Quota
	if forceRefresh {
		nativeCards = QuotaReport(ctx, now)
	} else {
		nativeCards = KeptQuotaReport(now)
		if len(nativeCards) == 0 {
			nativeCards = QuotaReport(ctx, now)
		}
	}
	for _, q := range nativeCards {
		if IsNexoCNAgent(q.Provider) {
			continue
		}
		card := convertQuotaToNexoCard(q, now)
		out = append(out, card)
		if q.Pin != "" && q.Error == "" && q.ReadError == "" && !q.ReadDeferred {
			at := now
			if q.ReadAt != nil {
				at = *q.ReadAt
			} else if q.AsOf != nil {
				at = *q.AsOf
			}
			card.Windows = nil
			for _, w := range q.Windows {
				if w.Text || w.Aside || w.NotReadSince != nil {
					continue
				}
				window := NexoQuotaWindow{Name: w.Name, Span: w.Span, Used: w.Used, Limit: w.Limit, RunsOut: w.RunsOut, Unlimited: w.Unlimited}
				if w.ResetsAt != nil {
					window.ResetsAt = w.ResetsAt.Format(time.RFC3339Nano)
				}
				if w.RunsOutAt != nil {
					window.RunsOutAt = w.RunsOutAt.Format(time.RFC3339Nano)
				}
				card.Windows = append(card.Windows, window)
			}
			nexoNativeQuotaCache.Lock()
			nexoNativeQuotaCache.cards[q.Pin] = struct {
				at   time.Time
				card NexoQuotaCard
			}{at, card}
			nexoNativeQuotaCache.Unlock()
		}
	}

	// 2. Nexo pure-Go CN accounts fetched concurrently.
	cnRecords := listNexoCNRecords("")
	if len(cnRecords) == 0 {
		return out
	}
	cnCards := make([]NexoQuotaCard, len(cnRecords))
	var wg sync.WaitGroup
	for i, rec := range cnRecords {
		wg.Add(1)
		go func(idx int, r nexoCNRecord) {
			defer wg.Done()
			cnCards[idx] = fetchNexoCNQuotaCard(ctx, r, forceRefresh)
		}(i, rec)
	}
	wg.Wait()
	out = append(out, cnCards...)
	return out
}

func convertQuotaToNexoCard(q Quota, now time.Time) NexoQuotaCard {
	card := NexoQuotaCard{
		Provider:    q.Provider,
		Name:        firstNonEmpty(q.Name, NexoCNDisplayName(q.Provider)),
		User:        q.User,
		Alias:       q.Alias,
		Plan:        q.Plan,
		Balance:     q.Balance,
		Error:       q.Error,
		FetchedAtMs: now.UnixMilli(),
	}
	card.Pin = q.Pin
	if card.Pin == "" && q.User != "" {
		card.Pin = q.Provider + "/" + q.User
	}
	for _, w := range q.Windows {
		nw := NexoQuotaWindow{
			Name:      w.Name,
			Used:      w.Used,
			Amount:    w.Amount,
			Limit:     w.Limit,
			Balance:   w.Balance,
			Unit:      w.Unit,
			Display:   w.Display,
			RunsOut:   w.RunsOut,
			Unlimited: w.Unlimited,
			Free:      w.Free,
		}
		if w.ResetsAt != nil && !w.ResetsAt.IsZero() {
			nw.ResetsAt = w.ResetsAt.UTC().Format(time.RFC3339)
		}
		if w.RunsOutAt != nil && !w.RunsOutAt.IsZero() {
			nw.RunsOutAt = w.RunsOutAt.UTC().Format(time.RFC3339)
		}
		card.Windows = append(card.Windows, nw)
		if !w.Aside && !w.Unlimited && w.Used >= 90 {
			card.LowWarning = true
		}
	}
	if card.Balance != "" {
		card.PrimaryLabel = card.Balance
	} else if len(card.Windows) > 0 {
		w := card.Windows[0]
		if w.Display != "" {
			card.PrimaryLabel = w.Display
		} else if w.Unlimited {
			card.PrimaryLabel = "不限量"
		} else if w.Balance != nil {
			card.PrimaryLabel = fmt.Sprintf("余 %s %s", formatCompactNumber(*w.Balance), w.Unit)
		} else {
			left := math.Max(0, 100-w.Used)
			card.PrimaryLabel = fmt.Sprintf("%s 余 %.0f%%", w.Name, left)
		}
	}
	return card
}

func fetchNexoCNQuotaCard(ctx context.Context, rec nexoCNRecord, forceRefresh bool) NexoQuotaCard {
	key := rec.stableKey()
	if !forceRefresh {
		nexoCNQuotaCacheMu.Lock()
		cached, ok := nexoCNQuotaCache[key]
		nexoCNQuotaCacheMu.Unlock()
		if ok && time.Since(cached.at) < nexoCNQuotaTTL {
			c := cached.card
			c.Alias = rec.Alias
			c.InFlight, c.CooldownUntil = NexoCNAccountRuntimeStatus(rec.Agent, rec.UID, rec.User)
			return c
		}
	}

	qCtx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()

	var card NexoQuotaCard
	switch rec.Agent {
	case NexoWorkBuddyID, NexoWorkBuddyAIID:
		card = fetchNexoWorkBuddyQuota(qCtx, rec)
	case NexoTraeCNID:
		card = fetchNexoTraeCNQuota(qCtx, rec)
	case NexoQoderCNID, NexoQoderID, NexoQwenWorkID:
		card = fetchNexoQoderQuota(qCtx, rec)
	default:
		card = baseNexoCNQuotaCard(rec)
		card.PrimaryLabel = firstNonEmpty(rec.Plan, "已登录")
	}

	card.InFlight, card.CooldownUntil = NexoCNAccountRuntimeStatus(rec.Agent, rec.UID, rec.User)
	card.FetchedAtMs = time.Now().UnixMilli()
	if card.Error == "" {
		nexoCNQuotaCacheMu.Lock()
		nexoCNQuotaCache[key] = struct {
			at   time.Time
			card NexoQuotaCard
		}{at: time.Now(), card: card}
		nexoCNQuotaCacheMu.Unlock()
	}
	return card
}

func baseNexoCNQuotaCard(rec nexoCNRecord) NexoQuotaCard {
	return NexoQuotaCard{
		Provider: rec.Agent,
		Name:     NexoCNDisplayName(rec.Agent),
		User:     rec.User,
		UID:      rec.UID,
		Alias:    rec.Alias,
		Pin:      rec.pinID(),
		Plan:     rec.Plan,
	}
}

func fetchNexoWorkBuddyQuota(ctx context.Context, rec nexoCNRecord) NexoQuotaCard {
	card := baseNexoCNQuotaCard(rec)
	site := nexoWBSiteFor(rec.Agent)
	var a nexoWBAuth
	if json.Unmarshal(rec.Auth, &a) != nil || a.Access == "" {
		card.Error = "未获取到有效登录凭证"
		return card
	}
	a, err := refreshNexoWBAuth(ctx, site, a, rec.User, false)
	if err != nil {
		card.Error = err.Error()
		return card
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(site.endpointFor(a), "/")+"/billing/meter/get-user-resource-summary", bytes.NewReader([]byte("{}")))
	if err != nil {
		card.Error = err.Error()
		return card
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	wbSignHeaders(site, a, req.Header)
	res, err := cnHTTPClient(8 * time.Second).Do(req)
	if err != nil {
		card.Error = err.Error()
		return card
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 1<<20))
	if res.StatusCode == http.StatusUnauthorized {
		card.Error = "登录已失效，请重新登录"
		return card
	}
	if res.StatusCode < 200 || res.StatusCode >= 300 {
		card.Error = fmt.Sprintf("查询失败 (HTTP %d)", res.StatusCode)
		return card
	}

	var env struct {
		Code json.Number     `json:"code"`
		Msg  string          `json:"msg"`
		Data json.RawMessage `json:"data"`
	}
	if json.Unmarshal(raw, &env) != nil {
		card.Error = "余额响应解析失败"
		return card
	}
	if code, _ := env.Code.Int64(); code != 0 {
		card.Error = firstNonEmpty(env.Msg, fmt.Sprintf("错误码 %d", code))
		return card
	}

	return parseNexoWorkBuddyQuota(card, env.Data)
}

// Pointers distinguish an explicit zero from an absent field. The endpoint
// returns both quoted and unquoted decimal values.
type nexoWBCapacity struct {
	CycleTotalCapacity *json.Number
	CycleUsedCapacity  *json.Number
	TotalCapacity      *json.Number
	UsedCapacity       *json.Number
	RemainCapacity     *json.Number
}

func (c nexoWBCapacity) values() (limit, used, remaining float64, ok bool) {
	total, consumed := c.TotalCapacity, c.UsedCapacity
	if c.CycleTotalCapacity != nil {
		total, consumed = c.CycleTotalCapacity, c.CycleUsedCapacity
	}
	var err error
	if total != nil {
		if limit, err = total.Float64(); err != nil || limit < 0 {
			return
		}
	}
	if c.RemainCapacity != nil {
		if remaining, err = c.RemainCapacity.Float64(); err != nil {
			return
		}
		// Never report a full progress bar and a full wallet at the same time.
		if total != nil {
			used = math.Max(0, limit-remaining)
		}
	} else {
		if total == nil || consumed == nil {
			return
		}
		if used, err = consumed.Float64(); err != nil || used < 0 {
			return
		}
		remaining = math.Max(0, limit-used)
	}
	return limit, used, remaining, true
}

func parseNexoWorkBuddyQuota(card NexoQuotaCard, data json.RawMessage) NexoQuotaCard {
	var summary struct {
		nexoWBCapacity
		Packages []struct {
			nexoWBCapacity
			ExpireTime, ExpiredAt, EndTime any
		}
	}
	if json.Unmarshal(data, &summary) != nil {
		card.Error = "余额响应解析失败"
		return card
	}

	var totalLimit, totalUsed, totalRemain float64
	var soonestExpiry time.Time
	var soonestAmount float64
	complete := len(summary.Packages) != 0
	knownLimits := true
	for _, pkg := range summary.Packages {
		lim, used, rem, ok := pkg.values()
		if !ok {
			complete = false
			continue
		}
		knownLimits = knownLimits && lim > 0
		totalLimit += lim
		totalUsed += used
		totalRemain += rem

		expMs := firstNonZeroInt64(traeParseWhenMs(pkg.ExpireTime), traeParseWhenMs(pkg.ExpiredAt), traeParseWhenMs(pkg.EndTime))
		if expMs > 0 && rem > 0 {
			t := time.UnixMilli(expMs)
			if soonestExpiry.IsZero() || t.Before(soonestExpiry) {
				soonestExpiry = t
				soonestAmount = rem
			}
		}
	}
	if !knownLimits {
		totalLimit, totalUsed = 0, 0
	}
	// A reported wallet balance takes precedence over package arithmetic.
	if summary.RemainCapacity != nil || !complete {
		lim, used, rem, ok := summary.values()
		if !ok {
			card.Error = "站方未返回有效余额"
			return card
		}
		if lim == 0 && complete && summary.TotalCapacity == nil && summary.CycleTotalCapacity == nil {
			lim, used = totalLimit, math.Max(0, totalLimit-rem)
		}
		totalLimit, totalUsed, totalRemain = lim, used, rem
	}
	if math.IsInf(totalLimit, 0) || math.IsInf(totalUsed, 0) || math.IsInf(totalRemain, 0) || math.IsNaN(totalRemain) {
		card.Error = "余额数值无效"
		return card
	}

	bal := totalRemain
	usedPct := 0.0
	if totalLimit > 0 {
		usedPct = math.Min(100, math.Max(0, (totalUsed/totalLimit)*100))
	}
	win := NexoQuotaWindow{
		Name:    "总积分",
		Used:    usedPct,
		Amount:  totalUsed,
		Limit:   totalLimit,
		Balance: &bal,
		Unit:    "积分",
	}
	if !soonestExpiry.IsZero() {
		win.RunsOut = soonestAmount
		win.RunsOutAt = soonestExpiry.UTC().Format(time.RFC3339)
		daysLeft := int(math.Ceil(time.Until(soonestExpiry).Hours() / 24.0))
		if daysLeft >= 0 && daysLeft <= 7 {
			card.Secondary = fmt.Sprintf("%s 积分将于 %d 天内到期", formatCompactNumber(soonestAmount), daysLeft)
			card.LowWarning = true
		}
	}
	card.Windows = []NexoQuotaWindow{win}
	if totalLimit > 0 {
		card.PrimaryLabel = fmt.Sprintf("余 %s / %s 积分", formatCompactNumber(totalRemain), formatCompactNumber(totalLimit))
		card.Balance = card.PrimaryLabel
		if totalRemain <= 50 || usedPct >= 90 {
			card.LowWarning = true
		}
	} else {
		card.PrimaryLabel = fmt.Sprintf("余 %s 积分", formatCompactNumber(totalRemain))
		card.Balance = card.PrimaryLabel
		card.LowWarning = card.LowWarning || totalRemain <= 0
	}
	return card
}

func fetchNexoTraeCNQuota(ctx context.Context, rec nexoCNRecord) NexoQuotaCard {
	card := baseNexoCNQuotaCard(rec)
	var a nexoTraeAuth
	if json.Unmarshal(rec.Auth, &a) != nil || a.Token == "" {
		card.Error = "未获取到有效登录凭证"
		return card
	}
	a, err := refreshNexoTraeIfNeeded(ctx, a, rec.User, false)
	if err != nil {
		card.Error = err.Error()
		return card
	}
	host := firstNonEmpty(a.APIHost, traeAPIHost)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(host, "/")+"/trae/api/v2/ug/checkin_credits/status", strings.NewReader("{}"))
	if err != nil {
		card.Error = err.Error()
		return card
	}
	traeApplyIDEHeaders(req.Header, a, cnNewUUID())
	res, err := cnHTTPClient(8 * time.Second).Do(req)
	if err != nil {
		card.Error = err.Error()
		return card
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
	var st traeCheckinStatus
	if json.Unmarshal(raw, &st) != nil || st.Code != 0 {
		card.PrimaryLabel = firstNonEmpty(rec.Plan, "TRAE CN")
		if st.Code == traeSignedOut || res.StatusCode == http.StatusUnauthorized {
			card.Error = "登录已失效，请重新登录"
		}
		return card
	}
	bal := st.Credits
	card.Windows = []NexoQuotaWindow{{
		Name:    "每日签到积分",
		Balance: &bal,
		Unit:    "积分",
		Free:    true,
		Display: fmt.Sprintf("每日 +%s 积分", formatCompactNumber(st.Credits)),
	}}
	if st.CheckedIn {
		card.PrimaryLabel = fmt.Sprintf("今日已领 %s 积分", formatCompactNumber(st.Credits))
	} else if st.Enable {
		card.PrimaryLabel = fmt.Sprintf("可签领 %s 积分", formatCompactNumber(st.Credits))
	} else {
		card.PrimaryLabel = firstNonEmpty(rec.Plan, "TRAE CN")
	}
	return card
}

func fetchNexoQoderQuota(ctx context.Context, rec nexoCNRecord) NexoQuotaCard {
	card := baseNexoCNQuotaCard(rec)
	spec := qoderSiteSpecFor(rec.Agent)
	var cred qoder.Credential
	if json.Unmarshal(rec.Auth, &cred) != nil || cred.Token == "" {
		card.Error = "未获取到有效登录凭证"
		return card
	}
	cred, err := refreshNexoQoderIfNeeded(ctx, spec, cred, rec.User, false)
	if err != nil {
		card.Error = err.Error()
		return card
	}
	client := cnHTTPClient(8 * time.Second)
	if rec.Agent == NexoQwenWorkID {
		st, raw, err := qoderOpenAPICall(ctx, client, spec, http.MethodGet, spec.userInfoPath, cred.Token, nil, nil)
		if err == nil && st >= 200 && st < 300 {
			var parsed map[string]any
			if json.Unmarshal(raw, &parsed) == nil {
				if rem, lim, ok := extractFlexibleQuotaNumbers(parsed); ok {
					b := rem
					used := math.Max(0, lim-rem)
					pct := 0.0
					if lim > 0 {
						pct = math.Min(100, math.Max(0, used/lim*100))
					}
					card.Windows = []NexoQuotaWindow{{Name: "QwenWork 额度", Used: pct, Amount: used, Limit: lim, Balance: &b, Unit: "积分"}}
					card.PrimaryLabel = fmt.Sprintf("余 %s / %s", formatCompactNumber(rem), formatCompactNumber(lim))
					card.Balance = card.PrimaryLabel
					return card
				}
			}
		}
		card.PrimaryLabel = firstNonEmpty(rec.Plan, "QwenWork")
		return card
	}

	// Qoder / Qoder CN: check active daily benefit campaigns
	var list struct {
		Campaigns []qoderCampaign `json:"campaigns"`
	}
	st, _, err := qoderOpenAPICall(ctx, client, spec, http.MethodGet, "/sash/api/v1/me/campaigns", cred.Token, nil, &list)
	if err != nil {
		card.Error = err.Error()
		return card
	}
	if st == http.StatusUnauthorized || st == http.StatusForbidden {
		card.Error = "登录已失效，请重新登录"
		return card
	}
	var claimable, claimed float64
	for _, c := range list.Campaigns {
		if c.ActionType != "CLAIM_BENEFIT" {
			continue
		}
		switch c.ClaimStatus {
		case "CLAIMABLE":
			claimable += c.Benefit.Amount
		case "CLAIMED":
			claimed += c.Benefit.Amount
		}
	}
	if claimable > 0 {
		b := claimable
		card.Windows = []NexoQuotaWindow{{Name: "每日福利", Balance: &b, Unit: "Credits", Free: true}}
		card.PrimaryLabel = fmt.Sprintf("待领 %s Credits", formatCompactNumber(claimable))
	} else if claimed > 0 {
		b := claimed
		card.Windows = []NexoQuotaWindow{{Name: "每日福利", Balance: &b, Unit: "Credits", Free: true}}
		card.PrimaryLabel = fmt.Sprintf("今日已领 %s Credits", formatCompactNumber(claimed))
	} else {
		card.PrimaryLabel = firstNonEmpty(rec.Plan, spec.name)
	}
	return card
}

func extractFlexibleQuotaNumbers(m map[string]any) (remain, total float64, ok bool) {
	var scan func(any)
	scan = func(v any) {
		switch x := v.(type) {
		case map[string]any:
			for k, val := range x {
				kl := strings.ToLower(k)
				if f, fOk := toFloat(val); fOk {
					switch {
					case strings.Contains(kl, "remain") || strings.Contains(kl, "left") || strings.Contains(kl, "available"):
						if remain == 0 && f >= 0 {
							remain = f
							ok = true
						}
					case strings.Contains(kl, "total") || strings.Contains(kl, "limit") || strings.Contains(kl, "quota"):
						if total == 0 && f > 0 {
							total = f
						}
					}
				} else {
					scan(val)
				}
			}
		case []any:
			for _, item := range x {
				scan(item)
			}
		}
	}
	scan(m)
	return remain, total, ok
}

func toFloat(v any) (float64, bool) {
	switch x := v.(type) {
	case float64:
		return x, true
	case int:
		return float64(x), true
	case int64:
		return float64(x), true
	case string:
		f, err := strconv.ParseFloat(strings.TrimSpace(x), 64)
		return f, err == nil
	default:
		return 0, false
	}
}

func formatCompactNumber(v float64) string {
	if math.Abs(v-math.Round(v)) < 0.005 {
		return strconv.FormatInt(int64(math.Round(v)), 10)
	}
	return strings.TrimRight(strings.TrimRight(fmt.Sprintf("%.2f", v), "0"), ".")
}
