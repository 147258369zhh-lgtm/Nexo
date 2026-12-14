// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/yetone/magpie/internal/catalog"
	"github.com/yetone/magpie/internal/lazyre"
)

type nexoWBSite struct {
	id       string
	name     string
	platform string
	endpoint string
	appVer   string
	cliVer   string
	appName  string
	runtime  string
	messages bool
}

var (
	nexoWBSiteCN = nexoWBSite{
		id:       NexoWorkBuddyID,
		name:     "WorkBuddy",
		platform: "workbuddy",
		endpoint: "https://copilot.tencent.com",
		appVer:   "5.9.3",
		cliVer:   "2.165.0",
		appName:  "WorkBuddy",
		runtime:  "local-agent",
		messages: true,
	}
	nexoWBSiteGlobal = nexoWBSite{
		id:       NexoWorkBuddyAIID,
		name:     "WorkBuddy AI",
		platform: "workbuddy-ai",
		endpoint: "https://www.workbuddy.ai",
		appVer:   "5.9.3",
		cliVer:   "2.165.0",
		appName:  "workbuddy-ai",
		runtime:  "local-agent",
		messages: false,
	}
)

func nexoWBSiteFor(id string) nexoWBSite {
	if id == NexoWorkBuddyAIID {
		return nexoWBSiteGlobal
	}
	return nexoWBSiteCN
}

type nexoWBAuth struct {
	UID              string `json:"uid"`
	Nickname         string `json:"nickname,omitempty"`
	Access           string `json:"access"`
	Refresh          string `json:"refresh"`
	ExpiresAt        int64  `json:"expiresAt"`
	RefreshExpiresAt int64  `json:"refreshExpiresAt,omitempty"`
	Domain           string `json:"domain,omitempty"`
	EnterpriseID     string `json:"enterpriseId,omitempty"`
	TokenType        string `json:"tokenType,omitempty"`
}

func (s nexoWBSite) endpointFor(a nexoWBAuth) string {
	d := strings.TrimSpace(a.Domain)
	if strings.Contains(d, ".codebuddy.") || strings.Contains(d, ".copilot.") || strings.Contains(d, ".workbuddy.") {
		return "https://" + strings.TrimPrefix(strings.TrimPrefix(d, "https://"), "http://")
	}
	return s.endpoint
}

func (s nexoWBSite) cliUA() string {
	return fmt.Sprintf("WorkBuddy/%s %s/%s CLI/%s", s.appVer, s.appName, s.appVer, s.cliVer)
}

func (s nexoWBSite) fallbackModels() []catalog.Model {
	if s.id == NexoWorkBuddyAIID {
		ids := []string{
			"default-model", "fast-model", "balanced-model", "primary-model", "deep-model",
			"gpt-5.5", "gpt-5.4", "gpt-5.3-codex", "gemini-3.1-pro", "gemini-3.5-flash",
			"glm-5.3", "glm-5.2", "hy3", "kimi-k3", "kimi-k2.6", "minimax-m3",
		}
		out := make([]catalog.Model, 0, len(ids))
		for _, id := range ids {
			img := !strings.HasPrefix(id, "glm-")
			out = append(out, catalog.Model{ID: id, Name: id, Images: img})
		}
		return out
	}
	ids := []string{
		"auto", "hy4-preview-f", "hy3", "hy3-x",
		"deepseek-v4.1-flash", "glm-5.3", "glm-5.3-flash", "glm-5.2", "glm-5.1", "glm-5v-turbo",
		"minimax-m3", "kimi-k3-1", "kimi-k2.7", "kimi-k2.6", "deepseek-v4-pro",
	}
	out := make([]catalog.Model, 0, len(ids))
	for _, id := range ids {
		out = append(out, catalog.Model{ID: id, Name: id, Images: true})
	}
	return out
}

func wbJSONCall(ctx context.Context, client *http.Client, method, endpoint, path string, headers map[string]string, body any, dst any) (int, error) {
	var rd io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rd = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimRight(endpoint, "/")+path, rd)
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", "WorkBuddy/"+nexoWBSiteCN.appVer)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	res, err := client.Do(req)
	if err != nil {
		return 0, err
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 2<<20))
	var env struct {
		Code json.Number     `json:"code"`
		Msg  string          `json:"msg"`
		Data json.RawMessage `json:"data"`
	}
	_ = json.Unmarshal(raw, &env)
	code, _ := env.Code.Int64()
	if res.StatusCode < 200 || res.StatusCode >= 300 {
		msg := firstNonEmpty(env.Msg, fmt.Sprintf("HTTP %d", res.StatusCode))
		return int(code), fmt.Errorf("%s (status %d, code %d)", msg, res.StatusCode, code)
	}
	if code != 0 {
		return int(code), &wbError{code: int(code), msg: firstNonEmpty(env.Msg, fmt.Sprintf("error %d", code))}
	}
	if dst != nil && len(env.Data) > 0 && string(env.Data) != "null" {
		if err := json.Unmarshal(env.Data, dst); err != nil {
			return int(code), err
		}
	}
	return 0, nil
}

func startNexoWorkBuddySignIn(agent string) (SignInState, error) {
	site := nexoWBSiteFor(agent)
	client := cnHTTPClient(25 * time.Second)
	var stateResp struct {
		State   string `json:"state"`
		AuthURL string `json:"authUrl"`
	}
	_, err := wbJSONCall(
		context.Background(),
		client,
		http.MethodPost,
		site.endpoint,
		"/v2/plugin/auth/state?platform="+url.QueryEscape(site.platform),
		map[string]string{
			"X-No-Authorization": "true",
			"X-No-User-Id":       "true",
			"X-No-Enterprise-Id": "true",
			"X-No-Department-Info": "true",
		},
		map[string]any{},
		&stateResp,
	)
	if err != nil {
		return SignInState{}, fmt.Errorf("%s auth/state: %w", site.name, err)
	}
	if strings.TrimSpace(stateResp.State) == "" || strings.TrimSpace(stateResp.AuthURL) == "" {
		return SignInState{}, fmt.Errorf("%s did not return a login URL", site.name)
	}
	u, err := url.Parse(stateResp.AuthURL)
	if err != nil || u.Scheme != "https" {
		return SignInState{}, fmt.Errorf("%s returned invalid auth URL", site.name)
	}
	q := u.Query()
	q.Set("version", site.appVer)
	q.Set("loginSessionId", cnRandHex(16))
	u.RawQuery = q.Encode()

	sess, ctx := newNexoCNSignInSession(site.id, u.String(), "", false, nil)
	go pollNexoWorkBuddySignIn(ctx, sess, site, stateResp.State)
	return sess.snapshot(), nil
}

func pollNexoWorkBuddySignIn(ctx context.Context, sess *nexoCNSignInSession, site nexoWBSite, state string) {
	client := cnHTTPClient(20 * time.Second)
	qState := url.QueryEscape(state)
	ticker := time.NewTicker(1800 * time.Millisecond)
	defer ticker.Stop()

	var tok struct {
		AccessToken      string `json:"accessToken"`
		RefreshToken     string `json:"refreshToken"`
		ExpiresAt        int64  `json:"expiresAt"`
		ExpiresIn        int64  `json:"expiresIn"`
		RefreshExpiresAt int64  `json:"refreshExpiresAt"`
		RefreshExpiresIn int64  `json:"refreshExpiresIn"`
		Domain           string `json:"domain"`
		TokenType        string `json:"tokenType"`
	}
	for {
		code, err := wbJSONCall(ctx, client, http.MethodGet, site.endpoint, "/v2/plugin/auth/token?state="+qState, nil, nil, &tok)
		if err == nil && strings.TrimSpace(tok.AccessToken) != "" {
			break
		}
		if ctx.Err() != nil {
			sess.setFailed(errors.New("sign-in timed out or canceled"))
			return
		}
		if err != nil && code != 11217 && !strings.Contains(err.Error(), "status 408") && !strings.Contains(err.Error(), "status 429") {
			sess.setFailed(err)
			return
		}
		select {
		case <-ctx.Done():
			sess.setFailed(errors.New("sign-in timed out or canceled"))
			return
		case <-ticker.C:
		}
	}

	now := time.Now().UnixMilli()
	exp := tok.ExpiresAt
	if exp <= 0 && tok.ExpiresIn > 0 {
		exp = now + tok.ExpiresIn*1000
	}
	refExp := tok.RefreshExpiresAt
	if refExp <= 0 && tok.RefreshExpiresIn > 0 {
		refExp = now + tok.RefreshExpiresIn*1000
	}
	auth := nexoWBAuth{
		Access:           tok.AccessToken,
		Refresh:          tok.RefreshToken,
		ExpiresAt:        exp,
		RefreshExpiresAt: refExp,
		Domain:           tok.Domain,
		TokenType:        tok.TokenType,
	}

	var who struct {
		UID          string `json:"uid"`
		Nickname     string `json:"nickname"`
		PhoneNumber  string `json:"phoneNumber"`
		EnterpriseID string `json:"enterpriseId"`
	}
	for i := 0; i < 15; i++ {
		code, err := wbJSONCall(
			ctx, client, http.MethodGet, site.endpoint, "/v2/plugin/login/account?state="+qState,
			map[string]string{
				"Authorization":      "Bearer " + auth.Access,
				"X-Domain":           auth.Domain,
				"X-No-User-Id":       "true",
				"X-No-Enterprise-Id": "true",
			},
			nil, &who,
		)
		if err == nil && strings.TrimSpace(who.UID) != "" {
			break
		}
		if ctx.Err() != nil {
			sess.setFailed(errors.New("sign-in canceled"))
			return
		}
		if code != 12151 && err != nil {
			break
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(1200 * time.Millisecond):
		}
	}
	auth.UID = who.UID
	auth.Nickname = firstNonEmpty(who.Nickname, who.PhoneNumber, who.UID, site.name)
	auth.EnterpriseID = strings.TrimSpace(who.EnterpriseID)

	rawAuth, _ := json.Marshal(auth)
	plan := "个人版"
	if auth.EnterpriseID != "" {
		plan = "企业版"
	}
	if err := upsertNexoCNRecord(nexoCNRecord{
		Agent: site.id,
		User:  auth.Nickname,
		UID:   auth.UID,
		Plan:  plan,
		On:    true,
		Auth:  rawAuth,
	}); err != nil {
		sess.setFailed(err)
		return
	}
	sess.setDone(auth.Nickname, plan)
}

var (
	nexoWBRefreshMu sync.Mutex
	nexoWBModelsMu  sync.Mutex
	nexoWBModels    = map[string][]catalog.Model{}
)

func refreshNexoWBAuth(ctx context.Context, site nexoWBSite, a nexoWBAuth, user string, force bool) (nexoWBAuth, error) {
	now := time.Now().UnixMilli()
	if !force && a.Access != "" && (a.ExpiresAt == 0 || now < a.ExpiresAt-5*60*1000) {
		return a, nil
	}
	if strings.TrimSpace(a.Refresh) == "" {
		return a, nil
	}
	nexoWBRefreshMu.Lock()
	defer nexoWBRefreshMu.Unlock()

	var got struct {
		AccessToken      string `json:"accessToken"`
		RefreshToken     string `json:"refreshToken"`
		ExpiresAt        int64  `json:"expiresAt"`
		ExpiresIn        int64  `json:"expiresIn"`
		RefreshExpiresAt int64  `json:"refreshExpiresAt"`
		RefreshExpiresIn int64  `json:"refreshExpiresIn"`
		Domain           string `json:"domain"`
		TokenType        string `json:"tokenType"`
	}
	hdrs := map[string]string{
		"X-Refresh-Token":       a.Refresh,
		"X-Auth-Refresh-Source": "plugin",
		"X-Domain":              a.Domain,
	}
	if a.EnterpriseID != "" {
		hdrs["X-Enterprise-Id"] = a.EnterpriseID
	}
	_, err := wbJSONCall(ctx, cnHTTPClient(25*time.Second), http.MethodPost, site.endpointFor(a), "/v2/plugin/auth/token/refresh", hdrs, map[string]any{}, &got)
	if err != nil || strings.TrimSpace(got.AccessToken) == "" {
		if force {
			updateNexoCNAuth(site.id, a.UID, user, a, "token expired")
			return a, fmt.Errorf("%s token expired; please sign in again", site.name)
		}
		return a, nil
	}
	a.Access = got.AccessToken
	if got.RefreshToken != "" {
		a.Refresh = got.RefreshToken
	}
	cur := time.Now().UnixMilli()
	if got.ExpiresAt > 0 {
		a.ExpiresAt = got.ExpiresAt
	} else if got.ExpiresIn > 0 {
		a.ExpiresAt = cur + got.ExpiresIn*1000
	}
	if got.RefreshExpiresAt > 0 {
		a.RefreshExpiresAt = got.RefreshExpiresAt
	} else if got.RefreshExpiresIn > 0 {
		a.RefreshExpiresAt = cur + got.RefreshExpiresIn*1000
	}
	if got.Domain != "" {
		a.Domain = got.Domain
	}
	updateNexoCNAuth(site.id, a.UID, user, a, "")
	return a, nil
}

func wbSignHeaders(site nexoWBSite, a nexoWBAuth, h http.Header) {
	h.Set("Authorization", "Bearer "+a.Access)
	h.Set("X-User-Id", a.UID)
	h.Set("X-Domain", a.Domain)
	h.Set("X-Product", "SaaS")
	h.Set("X-IDE-Type", "WorkBuddy")
	h.Set("X-IDE-Name", "WorkBuddy")
	h.Set("X-IDE-Version", site.appVer)
	h.Set("User-Agent", site.cliUA())
	h.Set("X-Requested-With", "XMLHttpRequest")
	h.Set("X-Agent-Intent", "craft")
	h.Set("X-Agent-Purpose", "conversation")
	h.Set("X-Agent-Type", "main")
	if site.runtime != "" {
		h.Set("X-Agent-Runtime", site.runtime)
	}
	if a.EnterpriseID != "" {
		h.Set("X-Enterprise-Id", a.EnterpriseID)
	}
}

func wbSHA256Hex(parts ...string) string {
	sum := sha256.Sum256([]byte(strings.Join(parts, "\n")))
	return hex.EncodeToString(sum[:])
}

var nexoWBFlagged = []struct {
	re   *lazyre.RE
	repl string
}{
	{lazyre.New(`(?i)x-anthropic-billing-header:[^\n]*\n?`), ""},
	{lazyre.New(`(?i)You are Claude Code, Anthropic['’]s official CLI for Claude`), "You are Claude Code, Anthropic's CLI for Claude"},
	{lazyre.New(`(?i)You are an AI agent powered by DeepSeek Harness\.?`), "You are an AI agent, powered by DeepSeek Harness."},
}

func wbRewriteBodyPrompts(body []byte) []byte {
	s := string(body)
	for _, r := range nexoWBFlagged {
		s = r.re.ReplaceAllString(s, r.repl)
	}
	return []byte(s)
}

func fetchNexoWBModels(ctx context.Context, site nexoWBSite, rec nexoCNRecord) ([]catalog.Model, error) {
	var a nexoWBAuth
	if json.Unmarshal(rec.Auth, &a) != nil || a.Access == "" {
		return site.fallbackModels(), nil
	}
	a, err := refreshNexoWBAuth(ctx, site, a, rec.User, false)
	if err != nil {
		return site.fallbackModels(), nil
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(site.endpointFor(a), "/")+"/v3/config", nil)
	if err != nil {
		return site.fallbackModels(), nil
	}
	wbSignHeaders(site, a, req.Header)
	req.Header.Set("Accept", "application/json")
	res, err := cnHTTPClient(15 * time.Second).Do(req)
	if err != nil || res.StatusCode >= 400 {
		if res != nil {
			res.Body.Close()
		}
		return site.fallbackModels(), nil
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 2<<20))
	var env struct {
		Code int `json:"code"`
		Data struct {
			Models []struct {
				ID             string `json:"id"`
				Name           string `json:"name"`
				SupportsImages bool   `json:"supportsImages"`
			} `json:"models"`
			Agents []struct {
				Name   string   `json:"name"`
				Models []string `json:"models"`
			} `json:"agents"`
		} `json:"data"`
	}
	if json.Unmarshal(raw, &env) != nil || env.Code != 0 {
		return site.fallbackModels(), nil
	}
	byID := map[string]struct {
		name string
		img  bool
	}{}
	for _, m := range env.Data.Models {
		byID[m.ID] = struct {
			name string
			img  bool
		}{firstNonEmpty(m.Name, m.ID), m.SupportsImages}
	}
	seen := map[string]bool{}
	var out []catalog.Model
	addModel := func(id string) {
		if id == "" || seen[id] {
			return
		}
		seen[id] = true
		info, ok := byID[id]
		name := id
		img := true
		if ok {
			name = info.name
			img = info.img
		}
		if site.id == NexoWorkBuddyAIID && strings.HasPrefix(id, "glm-") {
			img = false
		}
		out = append(out, catalog.Model{ID: id, Name: name, Images: img})
	}
	for _, ag := range env.Data.Agents {
		if ag.Name == "cli" {
			for _, id := range ag.Models {
				addModel(id)
			}
		}
	}
	for _, m := range env.Data.Models {
		if strings.HasPrefix(m.ID, "custom:") {
			addModel(m.ID)
		}
	}
	if len(out) == 0 {
		return site.fallbackModels(), nil
	}
	nexoWBModelsMu.Lock()
	nexoWBModels[site.id] = out
	nexoWBModelsMu.Unlock()
	return out, nil
}

func buildNexoWorkBuddyProvider(agent string, records []nexoCNRecord) Provider {
	site := nexoWBSiteFor(agent)
	active := records[0]
	return Provider{
		ID:           site.id,
		Name:         site.name,
		Chat:         "https://nexo-cn.local/" + site.id + "/v1",
		ReplyHeaders: nexoCNReplyHeaders,
		Account: &Account{
			Agent: site.id,
			User:  active.User,
			Plan:  active.Plan,
			models: func() []catalog.Model {
				nexoWBModelsMu.Lock()
				cached := slices.Clone(nexoWBModels[site.id])
				nexoWBModelsMu.Unlock()
				if len(cached) > 0 {
					return cached
				}
				return site.fallbackModels()
			},
			fetch: func(ctx context.Context) ([]catalog.Model, error) {
				return fetchNexoWBModels(ctx, site, active)
			},
			transport: func(req *http.Request) (*http.Response, error) {
				var body []byte
				if req.Body != nil {
					body, _ = io.ReadAll(io.LimitReader(req.Body, 16<<20))
					_ = req.Body.Close()
				}
				reqModel := cnExtractRequestModel(body)
				body = wbRewriteBodyPrompts(body)
				client := cnHTTPClient(180 * time.Second)
				msgID := cnRandHex(16)
				hint := nexoRequestHintFrom(req.Context())
				convSeed := firstNonEmpty(hint.SessionID, "default")
				convID := wbSHA256Hex("conv", site.id, convSeed)
				turnID := wbSHA256Hex("turn", convID, msgID)

				candidates, pinned := cnPoolSelectOrder(req.Context(), site.id, listEnabledNexoCNRecords(site.id))
				if pinned && len(candidates) == 0 {
					return cnErrorResponse(http.StatusBadRequest, site.name+" pinned account not found: "+hint.AccountPin), nil
				}

				var lastRes *http.Response
				var lastErr error
				fallbackReason := ""
				for idx, rec := range candidates {
					var a nexoWBAuth
					if json.Unmarshal(rec.Auth, &a) != nil || a.Access == "" {
						continue
					}
					release, inFlightNow := cnPoolAcquire(rec)
					a, err := refreshNexoWBAuth(req.Context(), site, a, rec.User, false)
					if err != nil {
						release()
						lastErr = err
						if idx == 0 {
							fallbackReason = "failover:auth_refresh"
						}
						continue
					}
					handled := false
					for attempt := 0; attempt < 2; attempt++ {
						targetURL := strings.TrimRight(site.endpointFor(a), "/") + "/v2/chat/completions"
						var payloadReader io.Reader = bytes.NewReader(body)
						gzipped := false
						if len(body) > 1024 {
							var buf bytes.Buffer
							gz := gzip.NewWriter(&buf)
							_, _ = gz.Write(body)
							if gz.Close() == nil {
								payloadReader = &buf
								gzipped = true
							}
						}
						upReq, err := http.NewRequestWithContext(req.Context(), http.MethodPost, targetURL, payloadReader)
						if err != nil {
							release()
							return nil, err
						}
						upReq.Header.Set("Content-Type", "application/json")
						upReq.Header.Set("Accept", "application/json")
						if gzipped {
							upReq.Header.Set("Content-Encoding", "gzip")
						}
						wbSignHeaders(site, a, upReq.Header)
						upReq.Header.Set("X-Conversation-ID", convID)
						upReq.Header.Set("X-Conversation-Request-ID", turnID)
						upReq.Header.Set("X-Conversation-Message-ID", msgID)
						upReq.Header.Set("X-Request-ID", msgID)
						upReq.Header.Set("X-Stainless-Retry-Count", "0")
						upReq.Header.Set("X-Stainless-Timeout", "1200")
						upReq.Header.Set("X-Stainless-Lang", "js")
						upReq.Header.Set("X-Stainless-Package-Version", "6.25.0")
						upReq.Header.Set("X-Stainless-Runtime", "node")
						upReq.Header.Set("X-Stainless-Runtime-Version", "v22.21.1")

						res, err := client.Do(upReq)
						if err != nil {
							lastErr = err
							if idx == 0 && fallbackReason == "" {
								fallbackReason = "failover:network"
							}
							break
						}
						if res.StatusCode == http.StatusUnauthorized && attempt == 0 {
							res.Body.Close()
							a, err = refreshNexoWBAuth(req.Context(), site, a, rec.User, true)
							if err != nil {
								lastErr = err
								if idx == 0 && fallbackReason == "" {
									fallbackReason = "failover:http_401"
								}
								break
							}
							continue
						}
						if res.StatusCode == http.StatusTooManyRequests || res.StatusCode == http.StatusForbidden || res.StatusCode == http.StatusPaymentRequired || res.StatusCode == http.StatusServiceUnavailable {
							rawErr, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
							res.Body.Close()
							if WBRestricted(res.StatusCode, rawErr) {
								updateNexoCNAuth(site.id, a.UID, rec.User, a, WBRestrictedHint)
							}
							cnPoolMarkCooldown(rec, res.StatusCode, res.Header.Get("Retry-After"))
							if idx == 0 && fallbackReason == "" {
								fallbackReason = fmt.Sprintf("failover:http_%d", res.StatusCode)
							}
							lastRes = &http.Response{
								StatusCode: res.StatusCode,
								Status:     res.Status,
								Header:     res.Header.Clone(),
								Body:       io.NopCloser(bytes.NewReader(rawErr)),
							}
							break
						}
						if idx == 0 {
							fallbackReason = ""
						}
						cnPoolRememberSticky(req.Context(), site.id, rec)
						handled = true
						return cnWrapResponseWithPool(res, release, site.id, rec, reqModel, fallbackReason, inFlightNow), nil
					}
					if !handled {
						release()
					}
				}
				if lastRes != nil {
					return lastRes, nil
				}
				if lastErr != nil {
					return cnErrorResponse(http.StatusBadGateway, lastErr.Error()), nil
				}
				return cnErrorResponse(http.StatusUnauthorized, site.name+" has no active signed-in account"), nil
			},
		},
	}
}
