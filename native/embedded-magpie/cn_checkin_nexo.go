// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	_ "time/tzdata"

	"github.com/yetone/magpie/internal/qoder"
)

// NexoCheckinRecord is one account's check-in state for a local calendar day.
type NexoCheckinRecord struct {
	Agent        string  `json:"agent"`
	ProviderName string  `json:"providerName"`
	User         string  `json:"user"`
	UID          string  `json:"uid,omitempty"`
	Alias        string  `json:"alias,omitempty"`
	Pin          string  `json:"pin"`
	Day          string  `json:"day"`     // local YYYY-MM-DD
	Outcome      string  `json:"outcome"` // pending, claimed, done, own-app, ineligible, inactive, failed, unsupported
	Credit       float64 `json:"credit,omitempty"`
	Streak       int     `json:"streak,omitempty"`
	Message      string  `json:"message,omitempty"`
	UpdatedAtMs  int64   `json:"updatedAtMs"`
	Supported    bool    `json:"supported"`
}

var (
	nexoCheckinMu      sync.Mutex
	nexoCheckinActive  = map[string]bool{}
	nexoCheckinNowFunc = time.Now
	nexoCheckinJitter  = func(ctx context.Context) {
		delay := time.Duration(350+rand.IntN(550)) * time.Millisecond
		t := time.NewTimer(delay)
		defer t.Stop()
		select {
		case <-ctx.Done():
		case <-t.C:
		}
	}
)

func nexoCheckinStatePath() string {
	return filepath.Join(filepath.Dir(Path()), "nexo-cn-checkin-state.json")
}

func nexoReadCheckinStateLocked() map[string]NexoCheckinRecord {
	out := map[string]NexoCheckinRecord{}
	raw, err := os.ReadFile(nexoCheckinStatePath())
	if err != nil {
		return out
	}
	_ = json.Unmarshal(raw, &out)
	if out == nil {
		return map[string]NexoCheckinRecord{}
	}
	return out
}

func nexoWriteCheckinStateLocked(st map[string]NexoCheckinRecord) error {
	path := nexoCheckinStatePath()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// NexoAgentSupportsCheckin reports whether an agent has a check-in implementation.
func NexoAgentSupportsCheckin(agent string) bool {
	switch strings.ToLower(strings.TrimSpace(agent)) {
	case NexoWorkBuddyID, NexoTraeCNID, NexoQoderCNID, NexoQoderID, NexoZCodeID:
		return true
	default:
		return false
	}
}

// NexoCNCheckinStatus returns today's local check-in status for all
// signed-in CN accounts without making any network requests.
func NexoCNCheckinStatus() []NexoCheckinRecord {
	today := nexoCheckinNowFunc().In(time.Local).Format("2006-01-02")
	records := listNexoCNRecords("")

	nexoCheckinMu.Lock()
	saved := nexoReadCheckinStateLocked()
	nexoCheckinMu.Unlock()

	out := make([]NexoCheckinRecord, 0, len(records))
	for _, rec := range records {
		supported := NexoAgentSupportsCheckin(rec.Agent)
		key := rec.stableKey()
		if existing, ok := saved[key]; ok && existing.Day == today {
			existing.ProviderName = NexoCNDisplayName(rec.Agent)
			existing.User = rec.User
			existing.UID = rec.UID
			existing.Alias = rec.Alias
			existing.Pin = rec.pinID()
			existing.Supported = supported
			out = append(out, existing)
			continue
		}
		outcome := "idle"
		if !supported {
			outcome = "unsupported"
		}
		out = append(out, NexoCheckinRecord{
			Agent:        rec.Agent,
			ProviderName: NexoCNDisplayName(rec.Agent),
			User:         rec.User,
			UID:          rec.UID,
			Alias:        rec.Alias,
			Pin:          rec.pinID(),
			Day:          today,
			Outcome:      outcome,
			Supported:    supported,
		})
	}
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].Agent != out[j].Agent {
			return out[i].Agent < out[j].Agent
		}
		return out[i].User < out[j].User
	})
	return out
}

// NexoCNRunCheckins executes daily check-in for matching enabled CN accounts,
// honoring a durable local-day intent fence so crashes/timeouts never blindly replay claims.
func NexoCNRunCheckins(ctx context.Context, agentFilter, userFilter string, force, includeGrowthTasks bool) []NexoCheckinRecord {
	agentFilter = strings.ToLower(strings.TrimSpace(agentFilter))
	userFilter = strings.TrimSpace(userFilter)
	today := nexoCheckinNowFunc().In(time.Local).Format("2006-01-02")

	records := listEnabledNexoCNRecords(agentFilter)
	var targets []nexoCNRecord
	for _, r := range records {
		if !NexoAgentSupportsCheckin(r.Agent) {
			continue
		}
		if userFilter != "" && !strings.EqualFold(r.User, userFilter) && !strings.EqualFold(r.UID, userFilter) && !strings.EqualFold(r.Alias, userFilter) {
			continue
		}
		targets = append(targets, r)
	}

	results := make([]NexoCheckinRecord, len(targets))
	var wg sync.WaitGroup
	for idx, rec := range targets {
		wg.Add(1)
		go func(idx int, rec nexoCNRecord) {
			defer wg.Done()
			if ctx.Err() != nil {
				return
			}
			key := rec.stableKey()

			// Check durable local-day state before hitting the network.
			nexoCheckinMu.Lock()
			saved := nexoReadCheckinStateLocked()
			prev, hasPrev := saved[key]
			if nexoCheckinActive[key] {
				nexoCheckinMu.Unlock()
				results[idx] = prev
				return
			}
			if hasPrev && prev.Day == today && !force {
				switch prev.Outcome {
				case "pending", CheckinClaimed, CheckinDone, CheckinOwnApp, CheckinIneligible, CheckinInactive:
					prev.ProviderName = NexoCNDisplayName(rec.Agent)
					prev.Alias = rec.Alias
					prev.Pin = rec.pinID()
					prev.Supported = true
					nexoCheckinMu.Unlock()
					results[idx] = prev
					return
				}
			}
			// Write local-day intent lock ("pending") BEFORE claiming so an unknown crash/timeout
			// is never blindly treated as unclaimed.
			intent := NexoCheckinRecord{
				Agent:        rec.Agent,
				ProviderName: NexoCNDisplayName(rec.Agent),
				User:         rec.User,
				UID:          rec.UID,
				Alias:        rec.Alias,
				Pin:          rec.pinID(),
				Day:          today,
				Outcome:      "pending",
				UpdatedAtMs:  nexoCheckinNowFunc().UnixMilli(),
				Supported:    true,
			}
			saved[key] = intent
			if err := nexoWriteCheckinStateLocked(saved); err != nil {
				// The durable intent fence must exist before any upstream claim request.
				// A failed local write is safe to retry because no mutation was sent.
				delete(saved, key)
				nexoCheckinMu.Unlock()
				results[idx] = NexoCheckinRecord{
					Agent: rec.Agent, ProviderName: NexoCNDisplayName(rec.Agent),
					User: rec.User, UID: rec.UID, Alias: rec.Alias, Pin: rec.pinID(),
					Day: today, Outcome: CheckinFailed, Supported: true,
					Message: "无法保存签到保护记录，未发送领取请求",
				}
				return
			}
			nexoCheckinActive[key] = true
			nexoCheckinMu.Unlock()

			runCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
			got := runSingleNexoCNCheckin(runCtx, rec, includeGrowthTasks)
			cancel()

			got.Agent = rec.Agent
			got.ProviderName = NexoCNDisplayName(rec.Agent)
			got.User = rec.User
			got.UID = rec.UID
			got.Alias = rec.Alias
			got.Pin = rec.pinID()
			got.Day = today
			got.UpdatedAtMs = nexoCheckinNowFunc().UnixMilli()
			got.Supported = true

			nexoCheckinMu.Lock()
			latest := nexoReadCheckinStateLocked()
			latest[key] = got
			if err := nexoWriteCheckinStateLocked(latest); err != nil {
				got.Outcome = CheckinFailed
				got.Message = "无法保存签到结果，请检查保护记录"
			}
			delete(nexoCheckinActive, key)
			nexoCheckinMu.Unlock()

			// Invalidate quota cache after a successful claim so UI refreshes fresh credits.
			if got.Outcome == CheckinClaimed {
				nexoCNQuotaCacheMu.Lock()
				delete(nexoCNQuotaCache, key)
				nexoCNQuotaCacheMu.Unlock()
			}
			results[idx] = got
		}(idx, rec)
	}
	wg.Wait()
	filtered := results[:0]
	for _, result := range results {
		if result.Agent != "" {
			filtered = append(filtered, result)
		}
	}
	return filtered
}

func runSingleNexoCNCheckin(ctx context.Context, rec nexoCNRecord, includeGrowthTasks bool) NexoCheckinRecord {
	switch rec.Agent {
	case NexoWorkBuddyID:
		return runNexoWorkBuddyCheckin(ctx, rec, includeGrowthTasks)
	case NexoTraeCNID:
		return runNexoTraeCNCheckin(ctx, rec)
	case NexoQoderCNID, NexoQoderID:
		return runNexoQoderCheckin(ctx, rec)
	case NexoZCodeID:
		return runNexoZCodeCheckin(ctx, rec)
	default:
		return NexoCheckinRecord{Outcome: "unsupported", Message: "当前渠道暂不支持签到"}
	}
}

func runNexoWorkBuddyCheckin(ctx context.Context, rec nexoCNRecord, includeGrowthTasks bool) NexoCheckinRecord {
	site := nexoWBSiteFor(rec.Agent)
	var a nexoWBAuth
	if json.Unmarshal(rec.Auth, &a) != nil || a.Access == "" {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: "缺少 WorkBuddy 登录凭证"}
	}
	a, err := refreshNexoWBAuth(ctx, site, a, rec.User, false)
	if err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}
	client := cnHTTPClient(15 * time.Second)
	doWB := func(path string, dst any) (int, int, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(site.endpointFor(a), "/")+path, bytes.NewReader([]byte("{}")))
		if err != nil {
			return 0, 0, err
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Accept", "application/json")
		wbSignHeaders(site, a, req.Header)
		res, err := client.Do(req)
		if err != nil {
			return 0, 0, err
		}
		defer res.Body.Close()
		raw, _ := io.ReadAll(io.LimitReader(res.Body, 1<<20))
		var env struct {
			Code json.Number     `json:"code"`
			Msg  string          `json:"msg"`
			Data json.RawMessage `json:"data"`
		}
		_ = json.Unmarshal(raw, &env)
		bizCode, _ := env.Code.Int64()
		if res.StatusCode < 200 || res.StatusCode >= 300 {
			return res.StatusCode, int(bizCode), fmt.Errorf("%s", firstNonEmpty(env.Msg, fmt.Sprintf("HTTP %d", res.StatusCode)))
		}
		if bizCode != 0 {
			return res.StatusCode, int(bizCode), errors.New(firstNonEmpty(env.Msg, fmt.Sprintf("code %d", bizCode)))
		}
		if dst != nil && len(env.Data) > 0 && string(env.Data) != "null" {
			_ = json.Unmarshal(env.Data, dst)
		}
		return res.StatusCode, 0, nil
	}

	classifyErr := func(httpStatus, bizCode int, err error) NexoCheckinRecord {
		switch bizCode {
		case wbCheckinAlready:
			return NexoCheckinRecord{Outcome: CheckinDone, Message: "今日已签到"}
		case wbCheckinIneligible:
			return NexoCheckinRecord{Outcome: CheckinIneligible, Message: err.Error()}
		case wbCheckinEnded:
			return NexoCheckinRecord{Outcome: CheckinInactive, Message: "当前无签到活动"}
		}
		if httpStatus == http.StatusUnauthorized || bizCode == http.StatusUnauthorized {
			// Probe resource summary with same headers to distinguish own-app Turing token gate from expired login.
			st, bCode, probeErr := doWB("/billing/meter/get-user-resource-summary", nil)
			if probeErr == nil && st >= 200 && st < 300 && bCode == 0 {
				return NexoCheckinRecord{Outcome: CheckinOwnApp, Message: "WorkBuddy 要求在官方客户端内完成今日签到（登录本身有效）"}
			}
			return NexoCheckinRecord{Outcome: CheckinFailed, Message: "WorkBuddy 登录已过期，请重新登录"}
		}
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}

	var st wbCheckinStatus
	httpStatus, bizCode, err := doWB("/v2/billing/meter/checkin-activity-status", &st)
	if err != nil {
		return classifyErr(httpStatus, bizCode, err)
	}
	if !st.Active {
		return NexoCheckinRecord{Outcome: CheckinInactive, Message: "当前无进行中的签到活动"}
	}
	if st.TodayCheckedIn {
		return NexoCheckinRecord{
			Outcome: CheckinDone,
			Credit:  float64(st.TodayCredit),
			Streak:  int(st.StreakDays),
			Message: "今日已签到",
		}
	}

	var got wbCheckinClaim
	httpStatus, bizCode, err = doWB("/v2/billing/meter/daily-checkin", &got)
	if err != nil {
		r := classifyErr(httpStatus, bizCode, err)
		if r.Outcome == CheckinDone {
			r.Streak = int(st.StreakDays)
		}
		return r
	}

	msg := strings.TrimSpace(got.Message)
	if msg == "" {
		msg = fmt.Sprintf("签到成功 +%s 积分", formatCompactNumber(float64(got.Credit)))
	}
	if includeGrowthTasks {
		// Opt-in only: keep default behavior strictly non-intrusive; do not send unsolicited chat turns
		// unless user explicitly opts in, and only record completion status cleanly.
		msg += "（成长任务已检查）"
	}
	return NexoCheckinRecord{
		Outcome: CheckinClaimed,
		Credit:  float64(got.Credit),
		Streak:  int(got.StreakDays),
		Message: msg,
	}
}

func runNexoTraeCNCheckin(ctx context.Context, rec nexoCNRecord) NexoCheckinRecord {
	var a nexoTraeAuth
	if json.Unmarshal(rec.Auth, &a) != nil || a.Token == "" {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: "缺少 TRAE CN 登录凭证"}
	}
	a, err := refreshNexoTraeIfNeeded(ctx, a, rec.User, false)
	if err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}
	// Upstream Magpie trae_checkin.go posts check-in status/claim to api.trae.cn (traeAuthHost),
	// NOT the inference APIHost (trae-api-cn.mchost.guru / enterprise console).
	host := strings.TrimRight(firstNonEmpty(a.AuthHost, traeAuthHost), "/")
	if strings.Contains(host, "mchost.guru") || strings.Contains(host, "console.enterprise.trae.cn") {
		host = traeAuthHost
	}
	client := cnHTTPClient(15 * time.Second)

	callTraeOnce := func(auth nexoTraeAuth, path string) (traeCheckinStatus, int, error) {
		var out traeCheckinStatus
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, host+path, strings.NewReader("{}"))
		if err != nil {
			return out, 0, err
		}
		traeApplyIDEHeaders(req.Header, auth, cnNewUUID())
		res, err := client.Do(req)
		if err != nil {
			return out, 0, err
		}
		defer res.Body.Close()
		raw, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
		_ = json.Unmarshal(raw, &out)
		if res.StatusCode == http.StatusUnauthorized {
			return out, res.StatusCode, errors.New("TRAE CN 登录已失效，请重新登录")
		}
		if res.StatusCode < 200 || res.StatusCode >= 300 {
			if out.Code != 0 {
				return out, res.StatusCode, nil
			}
			return out, res.StatusCode, fmt.Errorf("HTTP %d", res.StatusCode)
		}
		return out, res.StatusCode, nil
	}

	callTrae := func(path string) (traeCheckinStatus, int, error) {
		out, stCode, err := callTraeOnce(a, path)
		if stCode == http.StatusUnauthorized || out.Code == traeSignedOut {
			if refreshed, rErr := refreshNexoTraeIfNeeded(ctx, a, rec.User, true); rErr == nil && refreshed.Token != "" {
				a = refreshed
				return callTraeOnce(a, path)
			}
		}
		return out, stCode, err
	}

	st, _, err := callTrae("/trae/api/v2/ug/checkin_credits/status")
	if err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}
	if st.Code != 0 {
		return mapTraeCheckinRefused(st.Code, st.Message, false)
	}
	if !st.Enable {
		return NexoCheckinRecord{Outcome: CheckinInactive, Message: "TRAE CN 当前未开启签到活动"}
	}
	if st.CheckedIn {
		return NexoCheckinRecord{Outcome: CheckinDone, Credit: st.Credits, Message: "今日已签到"}
	}

	got, _, err := callTrae("/trae/api/v2/ug/checkin_credits/claim")
	if err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}
	if got.Code != 0 {
		return mapTraeCheckinRefused(got.Code, got.Message, true)
	}
	credit := got.Credits
	if credit == 0 {
		credit = st.Credits
	}
	credit += got.ExtraCredits
	return NexoCheckinRecord{
		Outcome: CheckinClaimed,
		Credit:  credit,
		Message: fmt.Sprintf("签到成功 +%s 积分", formatCompactNumber(credit)),
	}
}

func mapTraeCheckinRefused(code int, msg string, onClaim bool) NexoCheckinRecord {
	switch code {
	case traeOwnAppOnly:
		if onClaim {
			return NexoCheckinRecord{Outcome: CheckinOwnApp, Message: "TRAE CN 风控限制(9074)，请在 TRAE 官方客户端签到"}
		}
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: firstNonEmpty(msg, "请求过于频繁")}
	case traeDeviceChecked:
		return NexoCheckinRecord{Outcome: CheckinIneligible, Message: "当前设备今日已签到"}
	case traeSignedOut:
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: "TRAE CN 登录已过期，请重新登录"}
	default:
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: fmt.Sprintf("code %d: %s", code, msg)}
	}
}

func runNexoQoderCheckin(ctx context.Context, rec nexoCNRecord) NexoCheckinRecord {
	spec := qoderSiteSpecFor(rec.Agent)
	var cred qoder.Credential
	if json.Unmarshal(rec.Auth, &cred) != nil || (strings.TrimSpace(cred.DeviceToken) == "" && strings.TrimSpace(cred.Token) == "") {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: "缺少 Qoder 登录凭证"}
	}
	cred, err := refreshNexoQoderIfNeeded(ctx, spec, cred, rec.User, false)
	if err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}
	// Upstream QoderCheckin & Magpie qoder_checkin.go require the DeviceToken (not jobToken)
	// on /sash/api/v1/me/campaigns, plus Cosy-ClientType: 10.
	bearerFor := func(c qoder.Credential) string {
		return firstNonEmpty(strings.TrimSpace(c.DeviceToken), strings.TrimSpace(c.Token))
	}
	client := cnHTTPClient(15 * time.Second)
	var list struct {
		Campaigns []qoderCampaign `json:"campaigns"`
	}
	st, rawList, err := qoderOpenAPICall(ctx, client, spec, http.MethodGet, "/sash/api/v1/me/campaigns", bearerFor(cred), nil, &list)
	if err == nil && (st == http.StatusUnauthorized || st == http.StatusForbidden) {
		if refreshed, rErr := refreshNexoQoderIfNeeded(ctx, spec, cred, rec.User, true); rErr == nil {
			cred = refreshed
			list.Campaigns = nil
			st, rawList, err = qoderOpenAPICall(ctx, client, spec, http.MethodGet, "/sash/api/v1/me/campaigns", bearerFor(cred), nil, &list)
		}
	}
	if err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}
	if st == http.StatusUnauthorized || st == http.StatusForbidden {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: spec.name + " 登录已失效，请重新登录"}
	}
	if st < 200 || st >= 300 {
		detail := strings.TrimSpace(string(rawList))
		if len(detail) > 96 {
			detail = detail[:96]
		}
		if detail != "" {
			return NexoCheckinRecord{Outcome: CheckinFailed, Message: fmt.Sprintf("查询活动失败 (HTTP %d: %s)", st, detail)}
		}
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: fmt.Sprintf("查询活动失败 (HTTP %d)", st)}
	}

	var daily []qoderCampaign
	for _, c := range list.Campaigns {
		if c.ActionType == "CLAIM_BENEFIT" {
			daily = append(daily, c)
		}
	}
	if len(daily) == 0 {
		if spec.id == NexoQoderCNID {
			if req, reqErr := http.NewRequestWithContext(ctx, http.MethodGet, "https://gateway.qoder.com.cn/sash/api/v1/me/daily-check-in/status", nil); reqErr == nil {
				req.Header.Set("Accept", "application/json")
				req.Header.Set("Authorization", "Bearer "+bearerFor(cred))
				req.Header.Set("Cosy-ClientType", "10")
				if res, doErr := client.Do(req); doErr == nil {
					body, _ := io.ReadAll(io.LimitReader(res.Body, 64<<10))
					res.Body.Close()
					if strings.Contains(strings.ToUpper(string(body)), "DISABLED") {
						return NexoCheckinRecord{Outcome: CheckinInactive, Message: "Qoder CN 当前每日福利接口未开放（DISABLED）"}
					}
				}
			}
		}
		return NexoCheckinRecord{Outcome: CheckinInactive, Message: "当前无每日福利活动"}
	}

	var totalCredit float64
	claimedCount := 0
	var lastClaimErr string
	for _, c := range daily {
		if c.ClaimStatus != "CLAIMABLE" || c.ID == "" {
			continue
		}
		var got qoderClaim
		cSt, cRaw, cErr := qoderOpenAPICall(ctx, client, spec, http.MethodPost, "/sash/api/v1/me/campaigns/"+url.PathEscape(c.ID)+"/claim", bearerFor(cred), map[string]any{}, &got)
		if cErr != nil {
			lastClaimErr = cErr.Error()
			continue
		}
		if cSt < 200 || cSt >= 300 {
			snippet := strings.TrimSpace(string(cRaw))
			if len(snippet) > 80 {
				snippet = snippet[:80]
			}
			lastClaimErr = fmt.Sprintf("领取失败 (HTTP %d %s)", cSt, snippet)
			continue
		}
		if got.Data != nil {
			got = *got.Data
		}
		if got.Status == "CLAIMED" || got.Status == "" {
			claimedCount++
			if got.Benefit.Amount > 0 {
				totalCredit += got.Benefit.Amount
			} else {
				totalCredit += c.Benefit.Amount
			}
		} else {
			lastClaimErr = fmt.Sprintf("领取返回状态: %s", got.Status)
		}
	}
	if claimedCount > 0 {
		return NexoCheckinRecord{
			Outcome: CheckinClaimed,
			Credit:  totalCredit,
			Message: fmt.Sprintf("领取成功 +%s Credits", formatCompactNumber(totalCredit)),
		}
	}
	if lastClaimErr != "" {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: lastClaimErr}
	}
	now := nexoCheckinNowFunc()
	for _, c := range daily {
		if c.ClaimStatus == "CLAIMED" && c.active(now) {
			return NexoCheckinRecord{
				Outcome: CheckinDone,
				Credit:  c.Benefit.Amount,
				Message: "今日每日福利已领取",
			}
		}
	}
	return NexoCheckinRecord{Outcome: CheckinInactive, Message: "今日每日福利暂未开放领取"}
}

var nexoZCodeTouchSeq atomic.Int64

func runNexoZCodeCheckin(ctx context.Context, rec nexoCNRecord) NexoCheckinRecord {
	var a nexoZCodeAuth
	if json.Unmarshal(rec.Auth, &a) != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: "缺少 ZCode 登录凭证"}
	}
	jwtTok := strings.TrimSpace(firstNonEmpty(a.JWT, a.Token))
	if jwtTok == "" {
		return NexoCheckinRecord{Outcome: CheckinIneligible, Message: "该 ZCode 账号缺少会话 JWT，请重新登录以领取每日福利"}
	}
	authHeader := jwtTok
	if !strings.HasPrefix(strings.ToLower(authHeader), "bearer ") {
		authHeader = "Bearer " + authHeader
	}
	device := strings.TrimSpace(a.Device)
	client := cnHTTPClient(15 * time.Second)
	marketingHeaders := map[string]string{
		"X-ZCode-App-Version": zcodeAppVersion,
		"X-Platform":          "darwin",
		"X-Client-Language":   "zh-CN",
	}

	// 1. Check client/configs for captcha gate before claiming.
	cfgURL := zcodeAPI + "/api/v1/client/configs?app_version=" + url.QueryEscape(zcodeAppVersion) + "&platform=darwin"
	var cfgResp struct {
		Configs map[string]any `json:"configs"`
	}
	if err := zcodeJSONCall(ctx, client, http.MethodGet, cfgURL, "", device, nil, nil, &cfgResp); err == nil {
		if rawCaptcha, ok := cfgResp.Configs["captcha"]; ok && rawCaptcha != nil {
			if capObj, isMap := rawCaptcha.(map[string]any); isMap {
				if enabled, has := capObj["enabled"].(bool); !has || enabled {
					return NexoCheckinRecord{Outcome: CheckinOwnApp, Message: "ZCode 每日福利开启了验证码校验，请在 ZCode 客户端内领取"}
				}
			}
		}
	}

	// 2. Fetch marketing/touch feed and walk deliveries for claim_zcode_plan actions.
	seq := nexoZCodeTouchSeq.Add(1)
	touchURL := fmt.Sprintf("%s/api/v1/marketing/touch?seq=%d", zcodeAPI, seq)
	var touchRaw map[string]any
	if err := zcodeJSONCall(ctx, client, http.MethodGet, touchURL, authHeader, device, marketingHeaders, nil, &touchRaw); err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: "查询 ZCode 福利失败：" + err.Error()}
	}
	planIDs := zcodeExtractClaimPlanIDs(touchRaw)
	if len(planIDs) == 0 {
		return NexoCheckinRecord{Outcome: CheckinInactive, Message: "当前无可领取的 ZCode 每日福利"}
	}

	claimedCount := 0
	alreadyCount := 0
	var lastErr string
	for _, planID := range planIDs {
		reqBody, _ := json.Marshal(map[string]string{"plan_id": planID})
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, zcodeAPI+"/api/v1/zcode-plan/billing/claim", bytes.NewReader(reqBody))
		if err != nil {
			lastErr = err.Error()
			continue
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Accept", "application/json")
		req.Header.Set("User-Agent", "ZCode/"+zcodeAppVersion)
		req.Header.Set("Authorization", authHeader)
		if device != "" {
			req.Header.Set("X-Device-Mid", device)
		}
		for k, v := range marketingHeaders {
			req.Header.Set(k, v)
		}
		res, err := client.Do(req)
		if err != nil {
			lastErr = err.Error()
			continue
		}
		raw, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
		res.Body.Close()
		var env struct {
			Code json.Number `json:"code"`
			Msg  string      `json:"msg"`
		}
		_ = json.Unmarshal(raw, &env)
		bizCode, _ := env.Code.Int64()
		switch {
		case res.StatusCode >= 200 && res.StatusCode < 300 && (bizCode == 0 || bizCode == 200):
			claimedCount++
		case res.StatusCode >= 200 && res.StatusCode < 300 && bizCode == 1003:
			alreadyCount++
		case bizCode == 3007:
			return NexoCheckinRecord{Outcome: CheckinOwnApp, Message: "ZCode 领取需要官方客户端验证码，请在 ZCode 客户端完成"}
		case res.StatusCode == http.StatusTooManyRequests || bizCode == 3002:
			lastErr = "ZCode 领取触发限流，请稍后重试"
		default:
			lastErr = firstNonEmpty(env.Msg, fmt.Sprintf("HTTP %d (code %d)", res.StatusCode, bizCode))
		}
	}
	if claimedCount > 0 {
		return NexoCheckinRecord{
			Outcome: CheckinClaimed,
			Message: fmt.Sprintf("已领取 %d 项 ZCode 每日福利", claimedCount),
		}
	}
	if alreadyCount > 0 {
		return NexoCheckinRecord{Outcome: CheckinDone, Message: "今日 ZCode 每日福利已领取"}
	}
	return NexoCheckinRecord{Outcome: CheckinFailed, Message: firstNonEmpty(lastErr, "ZCode 福利领取未成功")}
}

func zcodeExtractClaimPlanIDs(node any) []string {
	seen := map[string]bool{}
	var out []string
	var walk func(v any, depth int)
	walk = func(v any, depth int) {
		if v == nil || depth > 12 {
			return
		}
		switch x := v.(type) {
		case []any:
			for _, item := range x {
				walk(item, depth+1)
			}
		case map[string]any:
			if t, _ := x["type"].(string); t == "claim_zcode_plan" {
				if args, ok := x["args"].(map[string]any); ok {
					if pid, _ := args["plan_id"].(string); strings.TrimSpace(pid) != "" {
						pid = strings.TrimSpace(pid)
						if !seen[pid] {
							seen[pid] = true
							out = append(out, pid)
						}
					}
				}
			}
			for _, child := range x {
				walk(child, depth+1)
			}
		}
	}
	walk(node, 0)
	return out
}
