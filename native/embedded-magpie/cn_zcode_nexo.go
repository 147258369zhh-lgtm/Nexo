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
	"time"

	"github.com/yetone/magpie/internal/catalog"
)

type nexoZCodeSiteSpec struct {
	id   string
	name string
	api  string
	base string
}

var (
	nexoZCodeZai = nexoZCodeSiteSpec{
		id:   "zai",
		name: "Z.ai",
		api:  zcodeZaiAPI,
		base: ZCodeZaiBase,
	}
	nexoZCodeBigModel = nexoZCodeSiteSpec{
		id:   "bigmodel",
		name: "BigModel (智谱)",
		api:  zcodeBigModelAPI,
		base: ZCodeBigModelBase,
	}
)

type nexoZCodeAuth struct {
	Site    string `json:"site"`
	Device  string `json:"device"`
	Key     string `json:"apiKey,omitempty"`
	Base    string `json:"base"`
	JWT     string `json:"jwt,omitempty"`
	Token   string `json:"token,omitempty"`
	Org     string `json:"org,omitempty"`
	Project string `json:"project,omitempty"`
	UID     string `json:"uid,omitempty"`
}

func nexoZCodeModels() []catalog.Model {
	specs := []struct {
		id      string
		name    string
		efforts []string
	}{
		{"GLM-5.3", "GLM-5.3", []string{"none", "high", "max"}},
		{"GLM-5.3-Flash", "GLM-5.3-Flash", []string{"none", "high", "max"}},
		{"GLM-5.2", "GLM-5.2", []string{"none", "high", "max"}},
		{"GLM-5-Turbo", "GLM-5-Turbo", []string{"none", "high"}},
		{"glm-5", "GLM-5", []string{"none", "high"}},
		{"glm-4.7", "GLM-4.7", []string{"none", "high"}},
		{"glm-4.6", "GLM-4.6", []string{"none", "high"}},
	}
	out := make([]catalog.Model, 0, len(specs))
	for _, s := range specs {
		out = append(out, catalog.Model{
			ID:      s.id,
			Name:    s.name,
			Efforts: s.efforts,
			Images:  true,
			APIs:    []string{string(Anthropic)},
		})
	}
	return out
}

func zcodeJSONCall(ctx context.Context, client *http.Client, method, fullURL, auth, device string, extraHeaders map[string]string, body any, dst any) error {
	var rd io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rd = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, fullURL, rd)
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", "ZCode/"+zcodeAppVersion)
	if auth != "" {
		req.Header.Set("Authorization", auth)
	}
	if strings.HasPrefix(fullURL, zcodeAPI+"/") && device != "" {
		req.Header.Set("X-Device-Mid", device)
	}
	for k, v := range extraHeaders {
		req.Header.Set(k, v)
	}
	res, err := client.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 2<<20))
	var env struct {
		Code json.RawMessage `json:"code"`
		Msg  string          `json:"msg"`
		Data json.RawMessage `json:"data"`
	}
	_ = json.Unmarshal(raw, &env)
	c := strings.Trim(string(env.Code), `"`)
	if res.StatusCode < 200 || res.StatusCode >= 300 {
		msg := firstNonEmpty(env.Msg, fmt.Sprintf("HTTP %d", res.StatusCode))
		return &accountHTTPStatusError{status: res.StatusCode, msg: msg}
	}
	if c != "" && c != "0" && c != "200" && c != "null" {
		return errors.New(firstNonEmpty(env.Msg, "error "+c))
	}
	if dst != nil && len(env.Data) > 0 && string(env.Data) != "null" {
		if err := json.Unmarshal(env.Data, dst); err != nil {
			// Some CLI endpoints return bare JSON rather than wrapped {code,data}
			return json.Unmarshal(raw, dst)
		}
	}
	return nil
}

type accountHTTPStatusError struct {
	status int
	msg    string
}

func (e *accountHTTPStatusError) Error() string {
	return fmt.Sprintf("%s (%d)", e.msg, e.status)
}

func startNexoZCodeSignIn(siteParam string) (SignInState, error) {
	spec := nexoZCodeBigModel
	if strings.EqualFold(siteParam, "zai") || strings.EqualFold(siteParam, "z.ai") {
		spec = nexoZCodeZai
	}
	pollAuth := "Bearer " + cnRandHex(32)
	device := cnNewUUID()
	client := cnHTTPClient(25 * time.Second)
	var flow struct {
		FlowID          string  `json:"flow_id"`
		AuthorizeURL    string  `json:"authorize_url"`
		PollIntervalSec float64 `json:"poll_interval_sec"`
		ExpiresAt       int64   `json:"expires_at"`
	}
	if err := zcodeJSONCall(
		context.Background(), client, http.MethodPost, zcodeAPI+"/api/v1/oauth/cli/init",
		pollAuth, device, nil, map[string]any{"provider": spec.id}, &flow,
	); err != nil {
		return SignInState{}, fmt.Errorf("ZCode sign-in init: %w", err)
	}
	u, err := url.Parse(flow.AuthorizeURL)
	if err != nil || flow.FlowID == "" || u.Scheme != "https" {
		return SignInState{}, errors.New("ZCode did not provide a valid login URL")
	}
	back := zcodeAPI + "/app/oauth/login?" + url.Values{
		"redirect":    {"zcode://oauth/callback"},
		"app_version": {zcodeAppVersion},
	}.Encode()
	q := u.Query()
	if spec.id == "bigmodel" {
		q.Set("redirect", back)
	} else {
		q.Set("redirect_uri", back)
	}
	u.RawQuery = q.Encode()

	sess, ctx := newNexoCNSignInSession(NexoZCodeID, u.String(), "", false, nil)
	interval := time.Duration(max(int(flow.PollIntervalSec), 1)) * time.Second
	go pollNexoZCodeSignIn(ctx, sess, spec, flow.FlowID, pollAuth, device, interval)
	return sess.snapshot(), nil
}

func pollNexoZCodeSignIn(
	ctx context.Context,
	sess *nexoCNSignInSession,
	spec nexoZCodeSiteSpec,
	flowID, pollAuth, device string,
	interval time.Duration,
) {
	client := cnHTTPClient(25 * time.Second)
	ticker := time.NewTicker(interval)
	defer ticker.Stop()

	type tokenHolder struct {
		AccessToken string `json:"access_token"`
		CamelToken  string `json:"accessToken"`
	}
	var pollResp struct {
		Status   string      `json:"status"`
		Token    string      `json:"token"`
		BigModel tokenHolder `json:"bigmodel"`
		Zai      tokenHolder `json:"zai"`
		User     struct {
			UserID json.RawMessage `json:"user_id"`
			Email  string          `json:"email"`
			Name   string          `json:"name"`
		} `json:"user"`
	}

	pollURL := zcodeAPI + "/api/v1/oauth/cli/poll/" + url.PathEscape(flowID)
	for {
		select {
		case <-ctx.Done():
			sess.setFailed(errors.New("ZCode sign-in timed out or canceled"))
			return
		case <-ticker.C:
		}
		pollResp = struct {
			Status   string      `json:"status"`
			Token    string      `json:"token"`
			BigModel tokenHolder `json:"bigmodel"`
			Zai      tokenHolder `json:"zai"`
			User     struct {
				UserID json.RawMessage `json:"user_id"`
				Email  string          `json:"email"`
				Name   string          `json:"name"`
			} `json:"user"`
		}{}
		err := zcodeJSONCall(ctx, client, http.MethodGet, pollURL, pollAuth, device, nil, nil, &pollResp)
		if err != nil {
			var se *accountHTTPStatusError
			if errors.As(err, &se) && se.status >= 400 && se.status < 500 && se.status != 408 && se.status != 429 {
				sess.setFailed(fmt.Errorf("ZCode sign-in: %w", err))
				return
			}
			continue
		}
		if pollResp.Status == "" || pollResp.Status == "pending" {
			continue
		}
		if pollResp.Status == "failed" {
			sess.setFailed(fmt.Errorf("%s sign-in was declined", spec.name))
			return
		}
		if pollResp.Status != "ready" {
			sess.setFailed(fmt.Errorf("ZCode unexpected status: %s", pollResp.Status))
			return
		}
		break
	}

	oauthTok := ""
	if spec.id == "bigmodel" {
		oauthTok = firstNonEmpty(pollResp.BigModel.AccessToken, pollResp.BigModel.CamelToken)
	} else {
		oauthTok = firstNonEmpty(pollResp.Zai.AccessToken, pollResp.Zai.CamelToken)
	}
	jwt := strings.TrimSpace(pollResp.Token)
	if oauthTok == "" && jwt == "" {
		sess.setFailed(errors.New("ZCode ready without access token"))
		return
	}

	authState, planName, err := finalizeNexoZCodeAuth(ctx, client, spec, oauthTok, jwt, device)
	if err != nil {
		sess.setFailed(err)
		return
	}
	uid := strings.Trim(strings.TrimSpace(string(pollResp.User.UserID)), `"`)
	authState.UID = uid
	userLabel := firstNonEmpty(strings.TrimSuffix(pollResp.User.Email, "@phone.local"), pollResp.User.Name, uid, spec.name)

	rawAuth, _ := json.Marshal(authState)
	if err := upsertNexoCNRecord(nexoCNRecord{
		Agent: NexoZCodeID,
		User:  userLabel,
		UID:   uid,
		Plan:  firstNonEmpty(planName, spec.name),
		On:    true,
		Auth:  rawAuth,
	}); err != nil {
		sess.setFailed(err)
		return
	}
	sess.setDone(userLabel, firstNonEmpty(planName, spec.name))
}

func finalizeNexoZCodeAuth(
	ctx context.Context,
	client *http.Client,
	spec nexoZCodeSiteSpec,
	oauthTok, jwt, device string,
) (nexoZCodeAuth, string, error) {
	state := nexoZCodeAuth{
		Site:   spec.id,
		Device: device,
		Base:   spec.base,
		JWT:    jwt,
	}
	if oauthTok == "" {
		return state, "ZCode Start Plan", nil
	}
	bizToken := oauthTok
	if spec.id == "zai" {
		var biz struct {
			AccessToken string `json:"access_token"`
		}
		if err := zcodeJSONCall(ctx, client, http.MethodPost, zcodeZaiAPI+"/api/auth/z/login", "", device, nil, map[string]string{"token": oauthTok}, &biz); err != nil {
			if jwt != "" {
				return state, "ZCode Start Plan", nil
			}
			return state, "", fmt.Errorf("Z.ai login: %w", err)
		}
		if biz.AccessToken == "" {
			if jwt != "" {
				return state, "ZCode Start Plan", nil
			}
			return state, "", errors.New("Z.ai login returned empty token")
		}
		bizToken = "Bearer " + biz.AccessToken
	}

	var info struct {
		Organizations []struct {
			OrganizationID   string `json:"organizationId"`
			OrganizationName string `json:"organizationName"`
			Projects         []struct {
				ProjectID   string          `json:"projectId"`
				ProjectName string          `json:"projectName"`
				ProjectType json.RawMessage `json:"projectType"`
			} `json:"projects"`
		} `json:"organizations"`
	}
	if err := zcodeJSONCall(ctx, client, http.MethodGet, spec.api+"/api/biz/customer/getCustomerInfo", bizToken, device, nil, nil, &info); err != nil {
		if jwt != "" {
			return state, "ZCode Start Plan", nil
		}
		return state, "", fmt.Errorf("%s customer info: %w", spec.name, err)
	}

	// Pick personal default project key (projectType != 2)
	var orgID, projID string
	for _, o := range info.Organizations {
		var defProj string
		for _, p := range o.Projects {
			ptype := strings.Trim(string(p.ProjectType), `"`)
			if p.ProjectID == "" || ptype == "2" {
				continue
			}
			if defProj == "" || strings.Contains(p.ProjectName, "默认项目") {
				defProj = p.ProjectID
			}
		}
		if o.OrganizationID != "" && defProj != "" {
			if orgID == "" || strings.Contains(o.OrganizationName, "默认机构") {
				orgID, projID = o.OrganizationID, defProj
			}
		}
	}
	if orgID != "" && projID != "" {
		keysURL := fmt.Sprintf("%s/api/biz/v1/organization/%s/projects/%s/api_keys", spec.api, url.PathEscape(orgID), url.PathEscape(projID))
		if key, err := mintNexoZCodeKey(ctx, client, keysURL, bizToken, nil, "zcode-api-key", false); err == nil && key != "" {
			state.Key = key
			return state, spec.name + " Coding Plan", nil
		}
	}

	// Fallback: try team project seat key (projectType == 2)
	lang := "en"
	if spec.id == "bigmodel" {
		lang = "zh"
	}
	for _, o := range info.Organizations {
		for _, p := range o.Projects {
			ptype := strings.Trim(string(p.ProjectType), `"`)
			if o.OrganizationID == "" || p.ProjectID == "" || ptype != "2" {
				continue
			}
			hdr := map[string]string{
				"Bigmodel-Organization": o.OrganizationID,
				"Bigmodel-Project":      p.ProjectID,
				"Set-Language":          lang,
				"Accept-Language":       "en-US,en",
			}
			var sub struct {
				HasSubscription   *bool  `json:"hasSubscription"`
				Status            string `json:"status"`
				MemberGrantStatus string `json:"memberGrantStatus"`
				ProductName       string `json:"productName"`
			}
			if zcodeJSONCall(ctx, client, http.MethodGet, spec.api+"/api/biz/team/subscribe/product/querySubscribeDetail", bizToken, device, hdr, nil, &sub) != nil {
				continue
			}
			if strings.EqualFold(sub.Status, "EFFECTIVE") && strings.EqualFold(sub.MemberGrantStatus, "VALID") {
				keysURL := fmt.Sprintf("%s/api/biz/v1/organization/%s/projects/%s/api_keys", spec.api, url.PathEscape(o.OrganizationID), url.PathEscape(p.ProjectID))
				if key, err := mintNexoZCodeKey(ctx, client, keysURL, bizToken, hdr, "zcode-team-api-key", true); err == nil && key != "" {
					state.Key = key
					state.Token = bizToken
					state.Org = o.OrganizationID
					state.Project = p.ProjectID
					return state, firstNonEmpty(sub.ProductName, "GLM Coding Team"), nil
				}
			}
		}
	}

	if jwt != "" {
		return state, "ZCode Start Plan", nil
	}
	return state, "", fmt.Errorf("%s account has no active GLM Coding Plan or ZCode Start Plan", spec.name)
}

func mintNexoZCodeKey(ctx context.Context, client *http.Client, keysURL, auth string, hdr map[string]string, name string, team bool) (string, error) {
	var list []struct {
		Name    string          `json:"name"`
		KeyType json.RawMessage `json:"keyType"`
		APIKey  string          `json:"apiKey"`
	}
	if err := zcodeJSONCall(ctx, client, http.MethodGet, keysURL, auth, "", hdr, nil, &list); err != nil {
		return "", err
	}
	var id string
	for _, k := range list {
		kt := strings.Trim(string(k.KeyType), `"`)
		if k.Name == name && (!team || kt == "2") && strings.TrimSpace(k.APIKey) != "" {
			id = strings.TrimSpace(k.APIKey)
			break
		}
	}
	if id == "" {
		want := map[string]any{"name": name}
		if team {
			want["keyType"] = 2
		}
		var created struct {
			APIKey string `json:"apiKey"`
		}
		if err := zcodeJSONCall(ctx, client, http.MethodPost, keysURL, auth, "", hdr, want, &created); err != nil {
			return "", err
		}
		id = strings.TrimSpace(created.APIKey)
	}
	if id == "" {
		return "", errors.New("empty apiKey id")
	}
	var copied struct {
		SecretKey string `json:"secretKey"`
	}
	_ = zcodeJSONCall(ctx, client, http.MethodGet, keysURL+"/copy/"+url.PathEscape(id), auth, "", hdr, nil, &copied)
	secret := strings.TrimSpace(copied.SecretKey)
	if secret != "" {
		return id + "." + secret, nil
	}
	if team {
		return id, nil
	}
	return "", errors.New("missing secretKey")
}

func buildNexoZCodeProvider(records []nexoCNRecord) Provider {
	active := records[0]
	return Provider{
		ID:           NexoZCodeID,
		Name:         "ZCode · 智谱 GLM",
		Anthropic:    "https://nexo-cn.local/" + NexoZCodeID,
		ReplyHeaders: nexoCNReplyHeaders,
		Account: &Account{
			Agent: NexoZCodeID,
			User:  active.User,
			Plan:  active.Plan,
			models: func() []catalog.Model {
				return nexoZCodeModels()
			},
			fetch: func(ctx context.Context) ([]catalog.Model, error) {
				return nexoZCodeModels(), nil
			},
			transport: func(req *http.Request) (*http.Response, error) {
				var body []byte
				if req.Body != nil {
					body, _ = io.ReadAll(io.LimitReader(req.Body, 16<<20))
					_ = req.Body.Close()
				}
				reqModel := cnExtractRequestModel(body)
				client := cnHTTPClient(180 * time.Second)
				suffix := "/v1/messages"
				if req.URL != nil && strings.Contains(req.URL.RawQuery, "beta=true") {
					suffix = "/v1/messages?beta=true"
				}
				hint := nexoRequestHintFrom(req.Context())
				candidates, pinned := cnPoolSelectOrder(req.Context(), NexoZCodeID, listEnabledNexoCNRecords(NexoZCodeID))
				if pinned && len(candidates) == 0 {
					return cnErrorResponse(http.StatusBadRequest, "ZCode pinned account not found: "+hint.AccountPin), nil
				}
				var lastRes *http.Response
				var lastErr error
				fallbackReason := ""
				for idx, rec := range candidates {
					var a nexoZCodeAuth
					if json.Unmarshal(rec.Auth, &a) != nil {
						continue
					}
					var targetURL string
					hdr := req.Header.Clone()
					hdr.Del("Authorization")
					hdr.Del("x-api-key")
					hdr.Del("Content-Length")
					if strings.TrimSpace(a.Key) != "" {
						base := strings.TrimRight(firstNonEmpty(a.Base, ZCodeBigModelBase), "/")
						targetURL = base + suffix
						hdr.Set("x-api-key", a.Key)
						hdr.Set("Authorization", "Bearer "+a.Key)
						if a.Org != "" && a.Project != "" {
							hdr.Set("Bigmodel-Organization", a.Org)
							hdr.Set("Bigmodel-Project", a.Project)
						}
					} else if strings.TrimSpace(a.JWT) != "" {
						targetURL = zcodeAPI + "/api/v1/anthropic" + suffix
						hdr.Set("Authorization", "Bearer "+a.JWT)
						if a.Device != "" {
							hdr.Set("X-Device-Mid", a.Device)
						}
					} else {
						continue
					}
					release, inFlightNow := cnPoolAcquire(rec)
					upReq, err := http.NewRequestWithContext(req.Context(), http.MethodPost, targetURL, bytes.NewReader(body))
					if err != nil {
						release()
						return nil, err
					}
					upReq.Header = hdr
					if upReq.Header.Get("Content-Type") == "" {
						upReq.Header.Set("Content-Type", "application/json")
					}
					res, err := client.Do(upReq)
					if err != nil {
						release()
						lastErr = err
						if idx == 0 && fallbackReason == "" {
							fallbackReason = "failover:network"
						}
						continue
					}
					if res.StatusCode == http.StatusUnauthorized || res.StatusCode == http.StatusTooManyRequests || res.StatusCode == 405 || res.StatusCode == http.StatusServiceUnavailable {
						rawErr, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
						res.Body.Close()
						release()
						if res.StatusCode == http.StatusUnauthorized && a.Key == "" {
							updateNexoCNAuth(NexoZCodeID, a.UID, rec.User, a, "ZCode session expired")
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
						continue
					}
					if idx == 0 {
						fallbackReason = ""
					}
					cnPoolRememberSticky(req.Context(), NexoZCodeID, rec)
					return cnWrapResponseWithPool(res, release, NexoZCodeID, rec, reqModel, fallbackReason, inFlightNow), nil
				}
				if lastRes != nil {
					return lastRes, nil
				}
				if lastErr != nil {
					return cnErrorResponse(http.StatusBadGateway, lastErr.Error()), nil
				}
				return cnErrorResponse(http.StatusUnauthorized, "ZCode has no active signed-in account"), nil
			},
		},
	}
}
