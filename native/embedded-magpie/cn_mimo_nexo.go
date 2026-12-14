// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/yetone/magpie/internal/catalog"
)

const (
	nexoMiMoAccountHost = "https://account.xiaomi.com"
	nexoMiMoPlatform    = "https://platform.xiaomimimo.com"
	nexoMiMoAppVersion  = "26.929.292248"
	nexoMiMoSource      = "mimocode-cli-free"
	nexoMiMoUA          = "miNative PC/Normal Windows_NT/10.0.26100 SDKV/1.0.0 DEVT/PC DEVS/Windows APP/miaccount_desktop APPV/0.1.0"
)

var nexoMiMoHosts = map[string]string{
	"SGP": "https://mimo-server-sgp.xiaomimimo.com/api",
	"RU":  "https://mimo-server-ru.xiaomimimo.com/api",
	"IN":  "https://mimo-server-in.xiaomimimo.com/api",
}

var nexoMiMoTPModelMap = map[string]string{
	"mimo-pro":   "mimo-v2.6-pro",
	"mimo-flash": "mimo-v2.6-flash",
}

type nexoMiMoAuth struct {
	UserID    string            `json:"userId"`
	CUserID   string            `json:"cUserId,omitempty"`
	PassToken string            `json:"passToken"`
	DeviceID  string            `json:"deviceId"`
	Region    string            `json:"region,omitempty"`
	Base      string            `json:"base"`
	Cookies   map[string]string `json:"cookies,omitempty"`
	IssuedMs  int64             `json:"issuedMs"`
	Name      string            `json:"name,omitempty"`
}

type mimoCookieEntry struct {
	name     string
	value    string
	domain   string
	hostOnly bool
	path     string
	secure   bool
}

type mimoJar struct {
	cookies []mimoCookieEntry
}

func (j *mimoJar) seed(rawURL, name, value string) {
	if value == "" {
		return
	}
	u, err := url.Parse(rawURL)
	if err != nil {
		return
	}
	j.put(mimoCookieEntry{
		name:     name,
		value:    value,
		domain:   strings.ToLower(u.Hostname()),
		hostOnly: false,
		path:     "/",
	})
}

func (j *mimoJar) put(c mimoCookieEntry) {
	kept := make([]mimoCookieEntry, 0, len(j.cookies)+1)
	for _, o := range j.cookies {
		if o.name == c.name && o.domain == c.domain && o.path == c.path {
			continue
		}
		kept = append(kept, o)
	}
	j.cookies = append(kept, c)
}

func (j *mimoJar) take(res *http.Response, rawURL string) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return
	}
	host := strings.ToLower(u.Hostname())
	dirPath := "/"
	if idx := strings.LastIndex(u.Path, "/"); idx > 0 {
		dirPath = u.Path[:idx]
	}
	for _, sc := range res.Cookies() {
		if sc.Name == "" {
			continue
		}
		dom := host
		hostOnly := true
		if sc.Domain != "" {
			d := strings.TrimPrefix(strings.ToLower(sc.Domain), ".")
			if dom == d || strings.HasSuffix(dom, "."+d) {
				dom = d
				hostOnly = false
			}
		}
		path := dirPath
		if strings.HasPrefix(sc.Path, "/") {
			path = sc.Path
		}
		if sc.MaxAge < 0 || sc.Value == "" {
			// remove expired
			kept := make([]mimoCookieEntry, 0, len(j.cookies))
			for _, o := range j.cookies {
				if !(o.name == sc.Name && o.domain == dom && o.path == path) {
					kept = append(kept, o)
				}
			}
			j.cookies = kept
			continue
		}
		j.put(mimoCookieEntry{
			name:     sc.Name,
			value:    sc.Value,
			domain:   dom,
			hostOnly: hostOnly,
			path:     path,
			secure:   sc.Secure,
		})
	}
}

func (j *mimoJar) cookiesFor(rawURL string) map[string]string {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil
	}
	host := strings.ToLower(u.Hostname())
	out := map[string]string{}
	for _, c := range j.cookies {
		if c.secure && u.Scheme != "https" {
			continue
		}
		if c.hostOnly {
			if host != c.domain {
				continue
			}
		} else if host != c.domain && !strings.HasSuffix(host, "."+c.domain) {
			continue
		}
		if c.path == "/" || u.Path == c.path || strings.HasPrefix(u.Path, strings.TrimRight(c.path, "/")+"/") {
			out[c.name] = c.value
		}
	}
	return out
}

func (j *mimoJar) headerFor(rawURL string) string {
	return mimoFormatCookieHeader(j.cookiesFor(rawURL))
}

func mimoFormatCookieHeader(cookies map[string]string) string {
	if len(cookies) == 0 {
		return ""
	}
	priority := []string{"serviceToken", "userId", "cUserId"}
	seen := map[string]bool{}
	var parts []string
	for _, k := range priority {
		if v, ok := cookies[k]; ok && v != "" {
			parts = append(parts, k+"="+v)
			seen[k] = true
		}
	}
	for k, v := range cookies {
		if !seen[k] && v != "" {
			parts = append(parts, k+"="+v)
		}
	}
	return strings.Join(parts, "; ")
}

func mimoStripAccountJSON(raw string, dst any) error {
	trimmed := strings.TrimSpace(raw)
	trimmed = strings.TrimPrefix(trimmed, "&&&START&&&")
	return json.Unmarshal([]byte(trimmed), dst)
}

func mimoManualClient(timeout time.Duration) *http.Client {
	return &http.Client{
		Timeout: timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
}

func mimoServiceOf(ctx context.Context, base string) (sid, callback string) {
	sid = "mimosgp"
	callback = strings.TrimRight(base, "/") + "/sts"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(base, "/")+"/user/xiaomi/me", nil)
	if err != nil {
		return sid, callback
	}
	req.Header.Set("User-Agent", nexoMiMoUA)
	req.Header.Set("X-Client-Version", nexoMiMoAppVersion)
	res, err := mimoManualClient(15 * time.Second).Do(req)
	if err != nil {
		return sid, callback
	}
	defer res.Body.Close()
	_, _ = io.Copy(io.Discard, res.Body)
	if loc := res.Header.Get("Location"); loc != "" {
		if bu, err := url.Parse(base); err == nil {
			if lu, err := bu.Parse(loc); err == nil {
				if v := lu.Query().Get("sid"); v != "" {
					sid = v
				}
				if v := lu.Query().Get("callback"); v != "" {
					callback = v
				}
			}
		}
	}
	return sid, callback
}

func mimoRunSessionHops(ctx context.Context, a nexoMiMoAuth, startURL, targetHost string, withAppHeaders bool) (map[string]string, []byte, int, error) {
	jar := &mimoJar{}
	jar.seed(nexoMiMoAccountHost, "userId", a.UserID)
	jar.seed(nexoMiMoAccountHost, "passToken", a.PassToken)
	jar.seed(nexoMiMoAccountHost, "cUserId", a.CUserID)
	jar.seed(nexoMiMoAccountHost, "deviceId", a.DeviceID)
	jar.seed(nexoMiMoAccountHost, "pass_ua", "pc")
	jar.seed(nexoMiMoAccountHost, "uLocale", "zh_CN")

	client := mimoManualClient(30 * time.Second)
	curURL := startURL
	for hop := 0; hop < 12; hop++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, curURL, nil)
		if err != nil {
			return nil, nil, 0, err
		}
		if withAppHeaders {
			req.Header.Set("User-Agent", nexoMiMoUA)
			req.Header.Set("X-Client-Version", nexoMiMoAppVersion)
		}
		if ch := jar.headerFor(curURL); ch != "" {
			req.Header.Set("Cookie", ch)
		}
		res, err := client.Do(req)
		if err != nil {
			return nil, nil, 0, err
		}
		jar.take(res, curURL)
		loc := res.Header.Get("Location")
		if res.StatusCode >= 300 && res.StatusCode < 400 && loc != "" {
			_, _ = io.Copy(io.Discard, res.Body)
			res.Body.Close()
			cu, _ := url.Parse(curURL)
			nu, err := cu.Parse(loc)
			if err != nil {
				return nil, nil, 0, err
			}
			if nu.Scheme == "http" && strings.EqualFold(nu.Host, targetHost) {
				nu.Scheme = "https"
			}
			curURL = nu.String()
			continue
		}
		body, _ := io.ReadAll(io.LimitReader(res.Body, 2<<20))
		res.Body.Close()
		cookies := jar.cookiesFor(strings.TrimRight("https://"+targetHost, "/") + "/")
		return cookies, body, res.StatusCode, nil
	}
	return nil, nil, 0, errors.New("Xiaomi MiMo sign-in: too many redirects")
}

func mimoStartSession(ctx context.Context, a nexoMiMoAuth) (nexoMiMoAuth, error) {
	bu, err := url.Parse(a.Base)
	if err != nil {
		return a, err
	}
	cookies, body, status, err := mimoRunSessionHops(ctx, a, strings.TrimRight(a.Base, "/")+"/user/xiaomi/me", bu.Host, true)
	if err != nil {
		return a, err
	}
	var env struct {
		Code int `json:"code"`
		Data struct {
			UserID json.RawMessage `json:"userId"`
			Region string          `json:"region"`
		} `json:"data"`
	}
	if json.Unmarshal(body, &env) != nil {
		return a, errors.New("Xiaomi MiMo sign-in lapsed; please sign in again")
	}
	if status == http.StatusForbidden || env.Code == 403 || env.Code == 46109 {
		return a, errors.New("Xiaomi MiMo is not available for this account region")
	}
	uid := strings.Trim(strings.TrimSpace(string(env.Data.UserID)), `"`)
	if env.Code != 0 || uid == "" {
		return a, errors.New("Xiaomi MiMo sign-in lapsed; please sign in again")
	}
	if len(cookies) == 0 {
		return a, errors.New("Xiaomi MiMo server returned empty session cookies")
	}
	a.UserID = uid
	a.Cookies = cookies
	a.IssuedMs = time.Now().UnixMilli()
	if r := strings.ToUpper(strings.TrimSpace(env.Data.Region)); r != "" {
		a.Region = r
	}
	return a, nil
}

func startNexoMiMoSignIn() (SignInState, error) {
	base := nexoMiMoHosts["SGP"]
	device := "pc_" + cnRandHex(16)
	sid, callback := mimoServiceOf(context.Background(), base)
	q := url.Values{
		"_group":       {"DEFAULT"},
		"_qrsize":      {"240"},
		"qs":           {"%3Fsid%3D" + url.QueryEscape(sid) + "%26_json%3Dtrue"},
		"callback":     {callback},
		"_hasLogo":     {"false"},
		"sid":          {sid},
		"serviceParam": {""},
		"_locale":      {"zh_CN"},
	}
	reqURL := nexoMiMoAccountHost + "/longPolling/loginUrl?" + q.Encode()
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, reqURL, nil)
	if err != nil {
		return SignInState{}, err
	}
	req.Header.Set("User-Agent", nexoMiMoUA)
	req.Header.Set("Cookie", fmt.Sprintf("deviceId=%s; pass_ua=pc; uLocale=zh_CN", device))
	res, err := cnHTTPClient(20 * time.Second).Do(req)
	if err != nil {
		return SignInState{}, fmt.Errorf("Xiaomi sign-in init: %w", err)
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 1<<20))
	var lp struct {
		Code     int    `json:"code"`
		Desc     string `json:"desc"`
		LoginURL string `json:"loginUrl"`
		LP       string `json:"lp"`
	}
	if err := mimoStripAccountJSON(string(raw), &lp); err != nil || lp.Code != 0 || lp.LoginURL == "" || lp.LP == "" {
		return SignInState{}, fmt.Errorf("Xiaomi account.xiaomi.com error (%d): %s", res.StatusCode, lp.Desc)
	}

	sess, ctx := newNexoCNSignInSession(NexoMiMoID, lp.LoginURL, "", false, nil)
	go pollNexoMiMoSignIn(ctx, sess, lp.LP, device, base)
	return sess.snapshot(), nil
}

func pollNexoMiMoSignIn(ctx context.Context, sess *nexoCNSignInSession, lpURL, device, base string) {
	client := cnHTTPClient(65 * time.Second)
	for {
		if ctx.Err() != nil {
			sess.setFailed(errors.New("Xiaomi sign-in timed out or canceled"))
			return
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, lpURL, nil)
		if err != nil {
			sess.setFailed(err)
			return
		}
		req.Header.Set("User-Agent", nexoMiMoUA)
		req.Header.Set("Cookie", fmt.Sprintf("deviceId=%s; pass_ua=pc; uLocale=zh_CN", device))
		res, err := client.Do(req)
		if err == nil {
			raw, _ := io.ReadAll(io.LimitReader(res.Body, 1<<20))
			res.Body.Close()
			if res.StatusCode == http.StatusOK {
				var p struct {
					UserID    json.RawMessage `json:"userId"`
					CUserID   string          `json:"cUserId"`
					PassToken string          `json:"passToken"`
				}
				if mimoStripAccountJSON(string(raw), &p) == nil && p.PassToken != "" {
					uid := strings.Trim(strings.TrimSpace(string(p.UserID)), `"`)
					if uid != "" {
						auth := nexoMiMoAuth{
							UserID:    uid,
							CUserID:   p.CUserID,
							PassToken: p.PassToken,
							DeviceID:  device,
							Region:    "SGP",
							Base:      base,
						}
						signed, sErr := mimoStartSession(ctx, auth)
						if sErr != nil {
							sess.setFailed(sErr)
							return
						}
						if nb, ok := nexoMiMoHosts[signed.Region]; ok && nb != "" && nb != signed.Base {
							signed.Base = nb
							if nextSigned, rErr := mimoStartSession(ctx, signed); rErr == nil {
								signed = nextSigned
							}
						}
						rawAuth, _ := json.Marshal(signed)
						if err := upsertNexoCNRecord(nexoCNRecord{
							Agent: NexoMiMoID,
							User:  signed.UserID,
							UID:   signed.UserID,
							Plan:  "小米账号 (" + firstNonEmpty(signed.Region, "SGP") + ")",
							On:    true,
							Auth:  rawAuth,
						}); err != nil {
							sess.setFailed(err)
							return
						}
						sess.setDone(signed.UserID, "小米账号")
						return
					}
				}
			}
		}
		select {
		case <-ctx.Done():
			sess.setFailed(errors.New("Xiaomi sign-in timed out or canceled"))
			return
		case <-time.After(1 * time.Second):
		}
	}
}

type mimoTPKey struct {
	key  string
	base string
	at   time.Time
}

var (
	nexoMiMoRefreshMu sync.Mutex
	nexoMiMoTPMu      sync.Mutex
	nexoMiMoTPCache   = map[string]mimoTPKey{}
)

func refreshNexoMiMoIfNeeded(ctx context.Context, a nexoMiMoAuth, user string, force bool) (nexoMiMoAuth, error) {
	now := time.Now().UnixMilli()
	if !force && len(a.Cookies) > 0 && now < a.IssuedMs+23*3600*1000 {
		return a, nil
	}
	nexoMiMoRefreshMu.Lock()
	defer nexoMiMoRefreshMu.Unlock()
	next, err := mimoStartSession(ctx, a)
	if err != nil {
		if force {
			updateNexoCNAuth(NexoMiMoID, a.UserID, user, a, err.Error())
			return a, err
		}
		if len(a.Cookies) > 0 {
			return a, nil
		}
		return a, err
	}
	updateNexoCNAuth(NexoMiMoID, next.UserID, user, next, "")
	return next, nil
}

func resolveNexoMiMoTokenPlan(ctx context.Context, a nexoMiMoAuth) (mimoTPKey, bool) {
	nexoMiMoTPMu.Lock()
	cached, ok := nexoMiMoTPCache[a.UserID]
	nexoMiMoTPMu.Unlock()
	if ok && time.Since(cached.at) < time.Hour {
		return cached, true
	}
	// Step 1: trigger loginUrl from open platform
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, nexoMiMoPlatform+"/api/v1/tokenPlan/apiKey", nil)
	if err != nil {
		return mimoTPKey{}, false
	}
	res, err := mimoManualClient(20 * time.Second).Do(req)
	if err != nil {
		return mimoTPKey{}, false
	}
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 256<<10))
	res.Body.Close()
	var loginResp struct {
		LoginURL string `json:"loginUrl"`
	}
	_ = json.Unmarshal(raw, &loginResp)
	if !strings.HasPrefix(loginResp.LoginURL, nexoMiMoAccountHost+"/") {
		return mimoTPKey{}, false
	}
	pu, _ := url.Parse(nexoMiMoPlatform)
	cookies, keyBody, st, err := mimoRunSessionHops(ctx, a, loginResp.LoginURL, pu.Host, false)
	if err != nil || st != http.StatusOK || len(cookies) == 0 {
		return mimoTPKey{}, false
	}
	var keyMeta struct {
		Code int `json:"code"`
		Data struct {
			OpenAIBaseURL string `json:"openaiBaseUrl"`
		} `json:"data"`
	}
	if json.Unmarshal(keyBody, &keyMeta) != nil || keyMeta.Code != 0 || !strings.HasPrefix(keyMeta.Data.OpenAIBaseURL, "https://") {
		return mimoTPKey{}, false
	}
	reqRaw, _ := http.NewRequestWithContext(ctx, http.MethodGet, nexoMiMoPlatform+"/api/v1/tokenPlan/apiKey/raw", nil)
	reqRaw.Header.Set("Cookie", mimoFormatCookieHeader(cookies))
	resRaw, err := cnHTTPClient(20 * time.Second).Do(reqRaw)
	if err != nil {
		return mimoTPKey{}, false
	}
	rawKeyBody, _ := io.ReadAll(io.LimitReader(resRaw.Body, 256<<10))
	resRaw.Body.Close()
	var rawEnv struct {
		Code int    `json:"code"`
		Data string `json:"data"`
	}
	if json.Unmarshal(rawKeyBody, &rawEnv) != nil || rawEnv.Code != 0 || !strings.HasPrefix(rawEnv.Data, "tp-") {
		return mimoTPKey{}, false
	}
	got := mimoTPKey{
		key:  strings.TrimSpace(rawEnv.Data),
		base: strings.TrimRight(keyMeta.Data.OpenAIBaseURL, "/"),
		at:   time.Now(),
	}
	nexoMiMoTPMu.Lock()
	nexoMiMoTPCache[a.UserID] = got
	nexoMiMoTPMu.Unlock()
	return got, true
}

func nexoMiMoModels() []catalog.Model {
	return []catalog.Model{
		{ID: "mimo-pro", Name: "MiMo Pro", Images: true},
		{ID: "mimo-flash", Name: "MiMo Flash", Images: true},
	}
}

func mimoRewriteModel(body []byte, mapped map[string]string) []byte {
	var j map[string]any
	if json.Unmarshal(body, &j) != nil {
		return body
	}
	model, _ := j["model"].(string)
	if next, ok := mapped[model]; ok {
		j["model"] = next
		out, err := json.Marshal(j)
		if err == nil {
			return out
		}
	}
	return body
}

func buildNexoMiMoProvider(records []nexoCNRecord) Provider {
	active := records[0]
	return Provider{
		ID:           NexoMiMoID,
		Name:         "小米 MiMo",
		Chat:         "https://nexo-cn.local/" + NexoMiMoID + "/v1",
		ReplyHeaders: nexoCNReplyHeaders,
		Account: &Account{
			Agent:  NexoMiMoID,
			User:   active.User,
			Plan:   active.Plan,
			models: nexoMiMoModels,
			fetch: func(ctx context.Context) ([]catalog.Model, error) {
				return nexoMiMoModels(), nil
			},
			transport: func(req *http.Request) (*http.Response, error) {
				var rawBody []byte
				if req.Body != nil {
					rawBody, _ = io.ReadAll(io.LimitReader(req.Body, 16<<20))
					_ = req.Body.Close()
				}
				reqModel := cnExtractRequestModel(rawBody)
				body := mimoRewriteModel(rawBody, map[string]string{"mimo-auto": "mimo-pro"})
				client := cnHTTPClient(180 * time.Second)
				hint := nexoRequestHintFrom(req.Context())
				candidates, pinned := cnPoolSelectOrder(req.Context(), NexoMiMoID, listEnabledNexoCNRecords(NexoMiMoID))
				if pinned && len(candidates) == 0 {
					return cnErrorResponse(http.StatusBadRequest, "Xiaomi MiMo pinned account not found: "+hint.AccountPin), nil
				}
				var lastRes *http.Response
				var lastErr error
				fallbackReason := ""
				for idx, rec := range candidates {
					var a nexoMiMoAuth
					if json.Unmarshal(rec.Auth, &a) != nil || a.PassToken == "" {
						continue
					}
					if a.Base == "" {
						a.Base = nexoMiMoHosts["SGP"]
					}
					release, inFlightNow := cnPoolAcquire(rec)
					a, err := refreshNexoMiMoIfNeeded(req.Context(), a, rec.User, false)
					if err != nil {
						release()
						lastErr = err
						if idx == 0 && fallbackReason == "" {
							fallbackReason = "failover:auth_refresh"
						}
						continue
					}
					handled := false
					for attempt := 0; attempt < 2; attempt++ {
						targetURL := strings.TrimRight(a.Base, "/") + "/route/chat/completions"
						upReq, err := http.NewRequestWithContext(req.Context(), http.MethodPost, targetURL, bytes.NewReader(body))
						if err != nil {
							release()
							return nil, err
						}
						upReq.Header = req.Header.Clone()
						upReq.Header.Del("Authorization")
						upReq.Header.Del("Content-Length")
						upReq.Header.Set("Cookie", mimoFormatCookieHeader(a.Cookies))
						upReq.Header.Set("X-Mimo-Source", nexoMiMoSource)
						upReq.Header.Set("User-Agent", nexoMiMoUA)
						upReq.Header.Set("X-Client-Version", nexoMiMoAppVersion)
						if upReq.Header.Get("Content-Type") == "" {
							upReq.Header.Set("Content-Type", "application/json")
						}

						res, err := client.Do(upReq)
						if err != nil {
							lastErr = err
							break
						}
						if res.StatusCode == http.StatusUnauthorized && attempt == 0 {
							res.Body.Close()
							a, err = refreshNexoMiMoIfNeeded(req.Context(), a, rec.User, true)
							if err != nil {
								lastErr = err
								break
							}
							continue
						}
						if res.StatusCode == http.StatusForbidden {
							errBytes, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
							res.Body.Close()
							var errEnv struct {
								Error struct {
									Code string `json:"code"`
								} `json:"error"`
							}
							if json.Unmarshal(errBytes, &errEnv) == nil && errEnv.Error.Code == "membership_required" {
								if tp, ok := resolveNexoMiMoTokenPlan(req.Context(), a); ok {
									tpBody := mimoRewriteModel(body, nexoMiMoTPModelMap)
									tpReq, err := http.NewRequestWithContext(req.Context(), http.MethodPost, tp.base+"/chat/completions", bytes.NewReader(tpBody))
									if err == nil {
										tpReq.Header.Set("Content-Type", "application/json")
										tpReq.Header.Set("Accept", "text/event-stream, application/json")
										tpReq.Header.Set("Authorization", "Bearer "+tp.key)
										if tpRes, err := client.Do(tpReq); err == nil {
											if tpRes.StatusCode == http.StatusUnauthorized {
												nexoMiMoTPMu.Lock()
												delete(nexoMiMoTPCache, a.UserID)
												nexoMiMoTPMu.Unlock()
											}
											if idx == 0 {
												fallbackReason = ""
											}
											cnPoolRememberSticky(req.Context(), NexoMiMoID, rec)
											handled = true
											return cnWrapResponseWithPool(tpRes, release, NexoMiMoID, rec, reqModel, fallbackReason, inFlightNow), nil
										}
									}
								}
							}
							cnPoolMarkCooldown(rec, res.StatusCode, res.Header.Get("Retry-After"))
							if idx == 0 && fallbackReason == "" {
								fallbackReason = "failover:http_403"
							}
							lastRes = &http.Response{
								StatusCode: res.StatusCode,
								Status:     res.Status,
								Header:     res.Header.Clone(),
								Body:       io.NopCloser(bytes.NewReader(errBytes)),
							}
							break
						}
						if res.StatusCode == http.StatusTooManyRequests || res.StatusCode == http.StatusServiceUnavailable {
							errBytes, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
							res.Body.Close()
							cnPoolMarkCooldown(rec, res.StatusCode, res.Header.Get("Retry-After"))
							if idx == 0 && fallbackReason == "" {
								fallbackReason = fmt.Sprintf("failover:http_%d", res.StatusCode)
							}
							lastRes = &http.Response{
								StatusCode: res.StatusCode,
								Status:     res.Status,
								Header:     res.Header.Clone(),
								Body:       io.NopCloser(bytes.NewReader(errBytes)),
							}
							break
						}
						if idx == 0 {
							fallbackReason = ""
						}
						cnPoolRememberSticky(req.Context(), NexoMiMoID, rec)
						handled = true
						return cnWrapResponseWithPool(res, release, NexoMiMoID, rec, reqModel, fallbackReason, inFlightNow), nil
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
				return cnErrorResponse(http.StatusUnauthorized, "Xiaomi MiMo has no active signed-in account"), nil
			},
		},
	}
}
