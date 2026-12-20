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
	Outcome      string  `json:"outcome"` // pending, claimed, done, action_required, own-app, ineligible, inactive, failed, unsupported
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

func nexoReadCheckinStateLocked() (map[string]NexoCheckinRecord, error) {
	out := map[string]NexoCheckinRecord{}
	raw, err := os.ReadFile(nexoCheckinStatePath())
	if errors.Is(err, os.ErrNotExist) {
		return out, nil
	}
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(raw, &out); err != nil || out == nil {
		return nil, errors.New("invalid check-in state")
	}
	return out, nil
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

// NexoCheckinSettings stores exclusions from bulk and scheduled check-ins.
// Missing entries remain enabled for compatibility with existing installations.
type NexoCheckinSettings struct {
	Platforms map[string]bool `json:"platforms"`
	Accounts  map[string]bool `json:"accounts"`
}

func (s NexoCheckinSettings) platformEnabled(agent string) bool {
	enabled, present := s.Platforms[agent]
	return !present || enabled
}

func (s NexoCheckinSettings) accountEnabled(key string) bool {
	enabled, present := s.Accounts[key]
	return !present || enabled
}

func nexoReadCheckinSettingsLocked() (NexoCheckinSettings, error) {
	s := NexoCheckinSettings{Platforms: map[string]bool{}, Accounts: map[string]bool{}}
	raw, err := os.ReadFile(filepath.Join(filepath.Dir(Path()), "nexo-checkin-settings.json"))
	if os.IsNotExist(err) {
		return s, nil
	}
	if err != nil {
		return s, err
	}
	if err := json.Unmarshal(raw, &s); err != nil {
		return s, err
	}
	if s.Platforms == nil {
		s.Platforms = map[string]bool{}
	}
	if s.Accounts == nil {
		s.Accounts = map[string]bool{}
	}
	return s, nil
}

func NexoGetCheckinSettings() (NexoCheckinSettings, error) {
	nexoCheckinMu.Lock()
	defer nexoCheckinMu.Unlock()
	return nexoReadCheckinSettingsLocked()
}

// NexoSetCheckinEnabled changes one platform or one stable account key atomically.
func NexoSetCheckinEnabled(agent, user string, enabled bool) (NexoCheckinSettings, error) {
	agent = strings.ToLower(strings.TrimSpace(agent))
	user = strings.TrimSpace(user)
	if !NexoAgentSupportsCheckin(agent) {
		return NexoCheckinSettings{}, errors.New("unsupported check-in platform")
	}
	key := ""
	if user != "" {
		rec, ok := nexoUniqueAccount(listNexoCNRecords(agent), agent, user)
		if !ok {
			return NexoCheckinSettings{}, errors.New("check-in account not found or ambiguous")
		}
		key = rec.stableKey()
	}
	nexoCheckinMu.Lock()
	defer nexoCheckinMu.Unlock()
	s, err := nexoReadCheckinSettingsLocked()
	if err != nil {
		return s, err
	}
	if key == "" {
		s.Platforms[agent] = enabled
	} else {
		s.Accounts[key] = enabled
	}
	raw, err := json.MarshalIndent(s, "", "  ")
	if err != nil {
		return s, err
	}
	path := filepath.Join(filepath.Dir(Path()), "nexo-checkin-settings.json")
	if err = os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return s, err
	}
	tmp := path + ".tmp"
	if err = os.WriteFile(tmp, raw, 0o600); err != nil {
		return s, err
	}
	if err = os.Rename(tmp, path); err != nil {
		return s, err
	}
	return s, nil
}

// NexoAgentSupportsCheckin reports whether an agent has a check-in implementation.
func NexoAgentSupportsCheckin(agent string) bool {
	switch strings.ToLower(strings.TrimSpace(agent)) {
	case NexoWorkBuddyID, NexoWorkBuddyAIID, NexoTraeCNID, NexoQoderCNID, NexoQoderID, NexoZCodeID:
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
	saved, stateErr := nexoReadCheckinStateLocked()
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
		if stateErr != nil {
			outcome = "pending"
		}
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

	records := listNexoCNRecords(agentFilter)
	settings := NexoCheckinSettings{}
	if userFilter != "" {
		rec, ok := nexoUniqueAccount(records, agentFilter, userFilter)
		if !ok || !rec.On || !NexoAgentSupportsCheckin(rec.Agent) {
			return []NexoCheckinRecord{{Agent: agentFilter, Day: today, Outcome: CheckinFailed, Message: "签到账号不可用或不唯一，未发送领取请求"}}
		}
		records = []nexoCNRecord{rec}
	} else {
		nexoCheckinMu.Lock()
		var err error
		settings, err = nexoReadCheckinSettingsLocked()
		nexoCheckinMu.Unlock()
		if err != nil {
			return []NexoCheckinRecord{{Outcome: CheckinFailed, Message: "无法读取签到设置：" + err.Error()}}
		}
	}
	var targets []nexoCNRecord
	for _, r := range records {
		if userFilter == "" && (!settings.platformEnabled(r.Agent) || !settings.accountEnabled(r.stableKey())) {
			continue
		}
		if !r.On || !NexoAgentSupportsCheckin(r.Agent) {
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
			saved, stateErr := nexoReadCheckinStateLocked()
			if stateErr != nil {
				nexoCheckinMu.Unlock()
				results[idx] = NexoCheckinRecord{Agent: rec.Agent, User: rec.User, Day: today, Outcome: "pending", Message: "无法读取签到保护记录，未发送领取请求", Supported: true}
				return
			}
			prev, hasPrev := saved[key]
			if nexoCheckinActive[key] {
				nexoCheckinMu.Unlock()
				results[idx] = prev
				return
			}
			if hasPrev && prev.Day == today {
				switch prev.Outcome {
				case "pending", CheckinClaimed, CheckinDone, CheckinOwnApp, CheckinIneligible, CheckinInactive:
					// A manual force must never bypass a potentially submitted claim.
					prev.ProviderName = NexoCNDisplayName(rec.Agent)
					prev.Alias = rec.Alias
					prev.Pin = rec.pinID()
					prev.Supported = true
					nexoCheckinMu.Unlock()
					results[idx] = prev
					return
				}
				if prev.Outcome == CheckinActionRequired && !force {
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
			latest, stateErr := nexoReadCheckinStateLocked()
			if stateErr == nil {
				latest[key] = got
				stateErr = nexoWriteCheckinStateLocked(latest)
			}
			if stateErr != nil {
				got.Outcome = "pending"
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
	case NexoWorkBuddyID, NexoWorkBuddyAIID:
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
		return NexoCheckinRecord{Outcome: CheckinActionRequired, Message: "缺少 WorkBuddy 登录凭证"}
	}
	a, err := refreshNexoWBAuth(ctx, site, a, rec.User, false)
	if err != nil {
		return NexoCheckinRecord{Outcome: CheckinFailed, Message: err.Error()}
	}
	return runNexoWorkBuddyCheckinWithClient(ctx, site, a, cnHTTPClient(15*time.Second))
}

func runNexoWorkBuddyCheckinWithClient(ctx context.Context, site nexoWBSite, a nexoWBAuth, client *http.Client) NexoCheckinRecord {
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
		raw, readErr := io.ReadAll(io.LimitReader(res.Body, 1<<20))
		if readErr != nil {
			return res.StatusCode, 0, readErr
		}
		var env struct {
			Code json.Number     `json:"code"`
			Msg  string          `json:"msg"`
			Data json.RawMessage `json:"data"`
		}
		if err := json.Unmarshal(raw, &env); err != nil || env.Code == "" {
			return res.StatusCode, 0, errors.New("无效的 WorkBuddy 响应")
		}
		bizCode, err := env.Code.Int64()
		if err != nil {
			return res.StatusCode, 0, errors.New("无效的 WorkBuddy 状态码")
		}
		if res.StatusCode < 200 || res.StatusCode >= 300 {
			return res.StatusCode, int(bizCode), fmt.Errorf("%s", firstNonEmpty(env.Msg, fmt.Sprintf("HTTP %d", res.StatusCode)))
		}
		if bizCode != 0 {
			return res.StatusCode, int(bizCode), errors.New(firstNonEmpty(env.Msg, fmt.Sprintf("code %d", bizCode)))
		}
		if dst != nil && (len(env.Data) == 0 || string(env.Data) == "null") {
			return res.StatusCode, 0, errors.New("WorkBuddy 响应缺少数据")
		}
		if path == "/v2/billing/meter/checkin-activity-status" || path == "/v2/billing/meter/daily-checkin" {
			var fields map[string]json.RawMessage
			if err := json.Unmarshal(env.Data, &fields); err != nil || fields == nil {
				return res.StatusCode, 0, errors.New("WorkBuddy 响应数据无效")
			}
			if path == "/v2/billing/meter/checkin-activity-status" {
				var active *bool
				if err := json.Unmarshal(fields["active"], &active); err != nil || active == nil {
					return res.StatusCode, 0, errors.New("WorkBuddy 签到状态不完整")
				}
				var checked *bool
				for _, key := range []string{"today_checked_in", "todayCheckedIn"} {
					if raw, ok := fields[key]; ok {
						var value *bool
						if err := json.Unmarshal(raw, &value); err != nil || value == nil {
							return res.StatusCode, 0, errors.New("WorkBuddy 签到状态不完整")
						}
						if checked == nil || *value {
							checked = value
						}
					}
				}
				if checked == nil {
					return res.StatusCode, 0, errors.New("WorkBuddy 签到状态不完整")
				}
				fields["today_checked_in"], _ = json.Marshal(*checked)
			}
			for snake, camel := range map[string]string{"daily_credit": "dailyCredit", "today_credit": "todayCredit", "streak_days": "streakDays"} {
				if _, ok := fields[snake]; !ok {
					if value, exists := fields[camel]; exists {
						fields[snake] = value
					}
				}
			}
			env.Data, _ = json.Marshal(fields)
		}
		if dst != nil {
			if err := json.Unmarshal(env.Data, dst); err != nil {
				return res.StatusCode, 0, err
			}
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
			if st == http.StatusUnauthorized || bCode == http.StatusUnauthorized {
				return NexoCheckinRecord{Outcome: CheckinActionRequired, Message: "WorkBuddy 登录已过期，请重新登录"}
			}
			return NexoCheckinRecord{Outcome: CheckinFailed, Message: "无法验证 WorkBuddy 登录状态，请稍后重试"}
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
		} else if r.Outcome == CheckinFailed && httpStatus != http.StatusUnauthorized && bizCode != http.StatusUnauthorized {
			r.Outcome = "pending"
			r.Message = "领取结果未知，今日不会重复提交"
		}
		return r
	}

	msg := strings.TrimSpace(got.Message)
	if msg == "" {
		msg = fmt.Sprintf("签到成功 +%s 积分", formatCompactNumber(float64(got.Credit)))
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
		raw, err := io.ReadAll(io.LimitReader(res.Body, 512<<10))
		if err != nil {
			return out, res.StatusCode, err
		}
		if err := json.Unmarshal(raw, &out); err != nil {
			return out, res.StatusCode, err
		}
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

	got, _, err := callTraeOnce(a, "/trae/api/v2/ug/checkin_credits/claim")
	if err != nil {
		return NexoCheckinRecord{Outcome: "pending", Message: "领取结果未知，今日不会重复提交"}
	}
	if got.Code != 0 {
		result := mapTraeCheckinRefused(got.Code, got.Message, true)
		if result.Outcome == CheckinFailed {
			result.Outcome = "pending"
		}
		return result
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
		return NexoCheckinRecord{Outcome: CheckinActionRequired, Message: "TRAE CN 登录已过期，请重新登录"}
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
		return NexoCheckinRecord{Outcome: CheckinActionRequired, Message: spec.name + " 登录已失效，请重新登录"}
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
	for _, c := range daily {
		if c.ClaimStatus != "CLAIMABLE" || c.ID == "" {
			continue
		}
		var got qoderClaim
		cSt, cRaw, cErr := qoderOpenAPICall(ctx, client, spec, http.MethodPost, "/sash/api/v1/me/campaigns/"+url.PathEscape(c.ID)+"/claim", bearerFor(cred), map[string]any{}, &got)
		if cErr != nil {
			return NexoCheckinRecord{Outcome: "pending", Message: "领取结果未知，今日不会重复提交"}
		}
		if cSt < 200 || cSt >= 300 {
			snippet := strings.TrimSpace(string(cRaw))
			if len(snippet) > 80 {
				snippet = snippet[:80]
			}
			return NexoCheckinRecord{Outcome: "pending", Message: fmt.Sprintf("领取结果未知 (HTTP %d %s)", cSt, snippet)}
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
			return NexoCheckinRecord{Outcome: "pending", Message: fmt.Sprintf("领取返回状态: %s", got.Status)}
		}
	}
	if claimedCount > 0 {
		return NexoCheckinRecord{
			Outcome: CheckinClaimed,
			Credit:  totalCredit,
			Message: fmt.Sprintf("领取成功 +%s Credits", formatCompactNumber(totalCredit)),
		}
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
			return NexoCheckinRecord{Outcome: "pending", Message: "领取结果未知，今日不会重复提交"}
		}
		raw, readErr := io.ReadAll(io.LimitReader(res.Body, 512<<10))
		res.Body.Close()
		if readErr != nil {
			return NexoCheckinRecord{Outcome: "pending", Message: "领取结果未知，今日不会重复提交"}
		}
		var env struct {
			Code json.Number `json:"code"`
			Msg  string      `json:"msg"`
		}
		if err := json.Unmarshal(raw, &env); err != nil || env.Code == "" {
			return NexoCheckinRecord{Outcome: "pending", Message: "领取结果未知，今日不会重复提交"}
		}
		bizCode, err := env.Code.Int64()
		if err != nil {
			return NexoCheckinRecord{Outcome: "pending", Message: "领取结果未知，今日不会重复提交"}
		}
		switch {
		case res.StatusCode >= 200 && res.StatusCode < 300 && (bizCode == 0 || bizCode == 200):
			claimedCount++
		case res.StatusCode >= 200 && res.StatusCode < 300 && bizCode == 1003:
			alreadyCount++
		case bizCode == 3007:
			return NexoCheckinRecord{Outcome: CheckinOwnApp, Message: "ZCode 领取需要官方客户端验证码，请在 ZCode 客户端完成"}
		case res.StatusCode == http.StatusTooManyRequests || bizCode == 3002:
			return NexoCheckinRecord{Outcome: "pending", Message: "ZCode 领取结果未知，今日不会重复提交"}
		default:
			return NexoCheckinRecord{Outcome: "pending", Message: firstNonEmpty(env.Msg, fmt.Sprintf("HTTP %d (code %d)", res.StatusCode, bizCode))}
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
