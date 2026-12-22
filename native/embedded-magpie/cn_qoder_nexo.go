// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"bufio"
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/md5"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/yetone/magpie/internal/catalog"
	"github.com/yetone/magpie/internal/qoder"
)

const (
	qoderChatPath   = "/algo/api/v2/service/pro/sse/agent_chat_generation?FetchKeys=llm_model_result&AgentId=agent_common&Encode=1"
	qoderModelsPath = "/algo/api/v2/model/list?Encode=1"
	qoderCosyVer    = "1.1.96-hotfix.8"
	qoderWorkVer    = "1.1.59"
	qoderAlphabet   = "_doRTgHZBKcGVjlvpC,@aFSx#DPuNJme&i*MzLOEn)sUrthbf%Y^w.(kIQyXqWA!"
	qoderRSAKeyPEM  = `-----BEGIN PUBLIC KEY-----
MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDA8iMH5c02LilrsERw9t6Pv5Nc
4k6Pz1EaDicBMpdpxKduSZu5OANqUq8er4GM95omAGIOPOh+Nx0spthYA2BqGz+l
6HRkPJ7S236FZz73In/KVuLnwI8JJ2CbuJap8kvheCCZpmAWpb/cPx/3Vr/J6I17
XcW+ML9FoCI6AOvOzwIDAQAB
-----END PUBLIC KEY-----`
)

type nexoQoderSiteSpec struct {
	id              string
	name            string
	clientID        string
	web             string
	openapi         string
	api             string
	redirect        string
	deviceOnly      bool
	deviceChat      bool
	cosyVersion     string
	clientType      string
	businessProduct string
	modelScene      string
	sessionType     string
	userInfoPath    string
	systemPrompt    string
}

func qoderSiteSpecFor(agent string) nexoQoderSiteSpec {
	switch agent {
	case NexoQoderID:
		return nexoQoderSiteSpec{
			id:              NexoQoderID,
			name:            "Qoder",
			clientID:        "732aef47-9cf2-46a2-95fe-4cebb5d0d1fa",
			web:             "https://qoder.com",
			openapi:         "https://openapi.qoder.sh",
			api:             "https://api3.qoder.sh",
			cosyVersion:     qoderCosyVer,
			clientType:      "10",
			businessProduct: "app",
			modelScene:      "app",
			sessionType:     "app",
			userInfoPath:    "/api/v1/userinfo",
			systemPrompt:    "You are a Qoder agent. Use the instructions below and the tools available to you to assist the user.",
		}
	case NexoQwenWorkID:
		return nexoQoderSiteSpec{
			id:              NexoQwenWorkID,
			name:            "QwenWork",
			clientID:        "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb",
			web:             "https://gateway.qwenwork.cn",
			openapi:         "https://gateway.qwenwork.cn",
			api:             "https://gateway.qwenwork.cn",
			redirect:        "qwenwork-cn://",
			deviceOnly:      true,
			cosyVersion:     qoderWorkVer,
			clientType:      "6",
			businessProduct: "qoder_work",
			modelScene:      "qwork",
			sessionType:     "qoder_work",
			userInfoPath:    "/api/v1/adapter/user/account-context?include=user,plan,quota,page,data_sharing",
			systemPrompt:    "You are QwenWork (qw), a helpful assistant. Use the instructions below and the tools available to you to assist the user.",
		}
	default:
		return nexoQoderSiteSpec{
			id:              NexoQoderCNID,
			name:            "Qoder CN",
			clientID:        "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb",
			web:             "https://qoder.cn",
			openapi:         "https://openapi.qoder.com.cn",
			api:             "https://gateway.qoder.com.cn",
			deviceChat:      true,
			cosyVersion:     qoderCosyVer,
			clientType:      "10",
			businessProduct: "app",
			modelScene:      "app",
			sessionType:     "app",
			userInfoPath:    "/api/v1/userinfo",
			systemPrompt:    "You are a Qoder agent. Use the instructions below and the tools available to you to assist the user.",
		}
	}
}

// ---- Qoder Body Codec & COSY Envelope -------------------------------------

func qoderSegmentEncode(raw []byte) string {
	var sb strings.Builder
	acc := 0
	nb := 0
	for _, b := range raw {
		acc = ((acc << 8) | int(b)) & 0xffffff
		nb += 8
		for nb >= 6 {
			nb -= 6
			sb.WriteByte(qoderAlphabet[(acc>>nb)&63])
		}
	}
	if nb > 0 {
		sb.WriteByte(qoderAlphabet[(acc<<(6-nb))&63])
	}
	for sb.Len()%4 != 0 {
		sb.WriteByte('$')
	}
	return sb.String()
}

func qoderSwapThirds(s string) string {
	t := len(s) / 3
	if t == 0 {
		return s
	}
	return s[len(s)-t:] + s[t:len(s)-t] + s[:t]
}

func qoderEncodeBody(plain string) string {
	return qoderSwapThirds(qoderSegmentEncode([]byte(plain)))
}

func qoderDecodeBody(wire string) string {
	s := qoderSwapThirds(wire)
	var out []byte
	for g := 0; g+4 <= len(s); g += 4 {
		var vals []int
		for _, ch := range []byte(s[g : g+4]) {
			if ch == '$' {
				continue
			}
			idx := strings.IndexByte(qoderAlphabet, ch)
			if idx >= 0 {
				vals = append(vals, idx)
			}
		}
		x := 0
		for _, v := range vals {
			x = x*64 + v
		}
		n := (6 * len(vals)) / 8
		for k := 0; k < n; k++ {
			shift := 6*len(vals) - 8*(k+1)
			out = append(out, byte((x>>shift)&255))
		}
	}
	return string(out)
}

func pkcs7Pad(src []byte, blockSize int) []byte {
	pad := blockSize - len(src)%blockSize
	out := make([]byte, len(src)+pad)
	copy(out, src)
	for i := len(src); i < len(out); i++ {
		out[i] = byte(pad)
	}
	return out
}

func qoderUserBlob(c qoder.Credential) (infoB64, wrappedKeyB64 string, err error) {
	userPayload, _ := json.Marshal(map[string]any{
		"uid":                  c.UID,
		"aid":                  "",
		"name":                 c.Name,
		"email":                c.Email,
		"security_oauth_token": c.Token,
	})
	aesKey := []byte(cnRandHex(8)) // 16 ASCII hex chars == AES-128 key & IV
	block, err := aes.NewCipher(aesKey)
	if err != nil {
		return "", "", err
	}
	padded := pkcs7Pad(userPayload, aes.BlockSize)
	encrypted := make([]byte, len(padded))
	cipher.NewCBCEncrypter(block, aesKey).CryptBlocks(encrypted, padded)

	pemBlock, _ := pem.Decode([]byte(qoderRSAKeyPEM))
	if pemBlock == nil {
		return "", "", errors.New("invalid Qoder RSA public key")
	}
	pubAny, err := x509.ParsePKIXPublicKey(pemBlock.Bytes)
	if err != nil {
		return "", "", err
	}
	rsaPub, ok := pubAny.(*rsa.PublicKey)
	if !ok {
		return "", "", errors.New("unexpected Qoder public key type")
	}
	wrapped, err := rsa.EncryptPKCS1v15(rand.Reader, rsaPub, aesKey)
	if err != nil {
		return "", "", err
	}
	return base64.StdEncoding.EncodeToString(encrypted), base64.StdEncoding.EncodeToString(wrapped), nil
}

func qoderSignHeaders(spec nexoQoderSiteSpec, rawURL string, c qoder.Credential, wireBody string) (http.Header, error) {
	infoB64, wrappedKey, err := qoderUserBlob(c)
	if err != nil {
		return nil, err
	}
	payloadJSON, _ := json.Marshal(map[string]any{
		"version":     "v1",
		"requestId":   cnNewUUID(),
		"info":        infoB64,
		"cosyVersion": spec.cosyVersion,
		"ideVersion":  "",
	})
	payloadB64 := base64.StdEncoding.EncodeToString(payloadJSON)
	u, _ := url.Parse(rawURL)
	path := ""
	if u != nil {
		path = u.Path
		path = strings.TrimPrefix(path, "/algo")
	}
	ts := strconv.FormatInt(time.Now().Unix(), 10)
	sigInput := fmt.Sprintf("%s\n%s\n%s\n%s\n%s", payloadB64, wrappedKey, ts, wireBody, path)
	sum := md5.Sum([]byte(sigInput))
	sig := hex.EncodeToString(sum[:])

	h := http.Header{}
	h.Set("Accept", "application/json")
	h.Set("Accept-Encoding", "identity")
	h.Set("Content-Type", "application/json")
	h.Set("Authorization", "Bearer COSY."+payloadB64+"."+sig)
	h.Set("Cosy-Business-Product", spec.businessProduct)
	h.Set("Cosy-Business-Type", "agent")
	h.Set("Cosy-ClientIp", c.MachineID)
	h.Set("Cosy-ClientType", spec.clientType)
	h.Set("Cosy-Data-Policy", "disagree")
	h.Set("Cosy-Date", ts)
	h.Set("Cosy-Key", wrappedKey)
	h.Set("Cosy-MachineId", c.MachineID)
	h.Set("Cosy-MachineToken", c.MachineID)
	h.Set("Cosy-MachineType", "5")
	h.Set("Cosy-MachineOS", "aarch64_linux")
	h.Set("Cosy-Scene", spec.modelScene)
	h.Set("Cosy-User", c.UID)
	h.Set("Cosy-Version", spec.cosyVersion)
	h.Set("Login-Version", "v2")
	return h, nil
}

// ---- Qoder Sign-In & Refresh ----------------------------------------------

func qoderOpenAPICall(ctx context.Context, client *http.Client, spec nexoQoderSiteSpec, method, path, bearer string, body any, dst any) (int, []byte, error) {
	var rd io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rd = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimRight(spec.openapi, "/")+path, rd)
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	if spec.id == NexoQwenWorkID {
		req.Header.Set("User-Agent", "qoderwork/1.2.1")
		req.Header.Set("X-Request-Id", cnNewUUID())
		req.Header.Set("X-QwenWork-Version", "1.2.1")
		req.Header.Set("X-QwenWork-Channel", "stable")
	} else {
		req.Header.Set("Cosy-ClientType", "10")
	}
	res, err := client.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 2<<20))
	if dst != nil && len(raw) > 0 {
		_ = json.Unmarshal(raw, dst)
	}
	return res.StatusCode, raw, nil
}

func qoderParseExpiryMs(v any) int64 {
	return traeParseWhenMs(v)
}

func startNexoQoderSignIn(agent, _ string) (SignInState, error) {
	spec := qoderSiteSpecFor(agent)
	verifierRaw := make([]byte, 64)
	_, _ = rand.Read(verifierRaw)
	verifier := base64.RawURLEncoding.EncodeToString(verifierRaw)
	sum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(sum[:])
	nonce := cnNewUUID()
	machineID := qoder.NewMachineID()

	q := url.Values{
		"challenge":        {challenge},
		"challenge_method": {"S256"},
		"nonce":            {nonce},
		"machine_id":       {machineID},
		"client_id":        {spec.clientID},
	}
	if spec.redirect != "" {
		q.Set("redirect_uri", spec.redirect)
	}
	authURL := spec.web + "/device/selectAccounts?" + q.Encode()

	sess, ctx := newNexoCNSignInSession(spec.id, authURL, "", false, nil)
	go pollNexoQoderSignIn(ctx, sess, spec, verifier, nonce, machineID)
	return sess.snapshot(), nil
}

func pollNexoQoderSignIn(ctx context.Context, sess *nexoCNSignInSession, spec nexoQoderSiteSpec, verifier, nonce, machineID string) {
	client := cnHTTPClient(20 * time.Second)
	pollPath := "/api/v1/deviceToken/poll?" + url.Values{
		"nonce":            {nonce},
		"verifier":         {verifier},
		"challenge_method": {"S256"},
	}.Encode()

	var dt struct {
		Token        string `json:"token"`
		RefreshToken string `json:"refresh_token"`
		ExpiresAt    any    `json:"expires_at"`
		UserID       string `json:"user_id"`
		UserName     string `json:"user_name"`
	}
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()

	for {
		st, _, err := qoderOpenAPICall(ctx, client, spec, http.MethodGet, pollPath, "", nil, &dt)
		if err == nil && st == http.StatusOK && strings.TrimSpace(dt.Token) != "" {
			break
		}
		select {
		case <-ctx.Done():
			sess.setFailed(errors.New(spec.name + " sign-in timed out or canceled"))
			return
		case <-ticker.C:
		}
	}

	cred := qoder.Credential{
		UID:           strings.TrimSpace(dt.UserID),
		Name:          strings.TrimSpace(dt.UserName),
		DeviceToken:   strings.TrimSpace(dt.Token),
		DeviceRefresh: strings.TrimSpace(dt.RefreshToken),
		MachineID:     machineID,
		Site:          spec.id,
	}

	if spec.deviceOnly {
		cred.Token = cred.DeviceToken
		cred.RefreshToken = cred.DeviceRefresh
		cred.ExpiresAt = qoderParseExpiryMs(dt.ExpiresAt)
		cred.DeviceChat = true
	} else {
		var jt struct {
			Token        string `json:"token"`
			RefreshToken string `json:"refresh_token"`
			ExpiresAt    any    `json:"expires_at"`
		}
		st, _, _ := qoderOpenAPICall(ctx, client, spec, http.MethodPost, "/api/v1/me/jobToken", cred.DeviceToken, map[string]string{"clientId": spec.clientID}, &jt)
		if st == http.StatusOK && strings.TrimSpace(jt.Token) != "" {
			cred.Token = strings.TrimSpace(jt.Token)
			cred.RefreshToken = strings.TrimSpace(jt.RefreshToken)
			cred.ExpiresAt = qoderParseExpiryMs(jt.ExpiresAt)
		} else if spec.deviceChat && st >= 400 && st < 500 {
			cred.Token = cred.DeviceToken
			cred.RefreshToken = cred.DeviceRefresh
			cred.ExpiresAt = qoderParseExpiryMs(dt.ExpiresAt)
			cred.DeviceChat = true
		} else {
			sess.setFailed(fmt.Errorf("%s jobToken exchange failed (status %d)", spec.name, st))
			return
		}
	}

	// Enrich UID/email/name from userInfo endpoint
	_, uiRaw, err := qoderOpenAPICall(ctx, client, spec, http.MethodGet, spec.userInfoPath, cred.DeviceToken, nil, nil)
	if err == nil && len(uiRaw) > 0 {
		var ui map[string]any
		if json.Unmarshal(uiRaw, &ui) == nil {
			if d, ok := ui["data"].(map[string]any); ok {
				ui = d
			}
			if u, ok := ui["user"].(map[string]any); ok {
				ui = u
			}
			if v, _ := ui["email"].(string); v != "" {
				cred.Email = v
			}
			if v, _ := ui["name"].(string); v != "" {
				cred.Name = v
			}
			for _, k := range []string{"id", "user_id", "uid"} {
				if v := strings.TrimSpace(fmt.Sprint(ui[k])); v != "" && v != "<nil>" && cred.UID == "" {
					cred.UID = v
					break
				}
			}
		}
	}

	userLabel := firstNonEmpty(cred.Email, cred.Name, cred.UID, spec.name)
	rawCred, _ := json.Marshal(cred)
	if err := upsertNexoCNRecord(nexoCNRecord{
		Agent: spec.id,
		User:  userLabel,
		UID:   cred.UID,
		Plan:  spec.name,
		On:    true,
		Auth:  rawCred,
	}); err != nil {
		sess.setFailed(err)
		return
	}
	sess.setDone(userLabel, spec.name)
}

var (
	nexoQoderRefreshMu sync.Mutex
	nexoQoderModelsMu  sync.Mutex
	nexoQoderModels    = map[string][]catalog.Model{}
)

func refreshNexoQoderIfNeeded(ctx context.Context, spec nexoQoderSiteSpec, cred qoder.Credential, user string, force bool) (qoder.Credential, error) {
	now := time.Now().UnixMilli()
	if !force && cred.Token != "" && (cred.ExpiresAt == 0 || now < cred.ExpiresAt-5*60*1000) {
		return cred, nil
	}
	refreshTok := cred.RefreshToken
	path := "/api/v1/jobToken/refresh"
	body := map[string]any{"refresh_token": refreshTok}
	if cred.DeviceChat || spec.deviceOnly {
		if cred.DeviceRefresh != "" {
			refreshTok = cred.DeviceRefresh
		}
		if refreshTok != "" {
			path = "/api/v1/deviceToken/refresh"
			body = map[string]any{
				"refresh_token": refreshTok,
				"client_id":     spec.clientID,
			}
		}
	}
	if strings.TrimSpace(refreshTok) == "" {
		return cred, nil
	}
	nexoQoderRefreshMu.Lock()
	defer nexoQoderRefreshMu.Unlock()

	var resp struct {
		Token        string `json:"token"`
		RefreshToken string `json:"refresh_token"`
		ExpiresAt    any    `json:"expires_at"`
	}
	st, _, err := qoderOpenAPICall(ctx, cnHTTPClient(20*time.Second), spec, http.MethodPost, path, "", body, &resp)
	if err != nil || st >= 400 || strings.TrimSpace(resp.Token) == "" {
		if force || st == http.StatusUnauthorized || st == http.StatusForbidden {
			updateNexoCNAuth(spec.id, cred.UID, user, cred, fmt.Sprintf("session expired (HTTP %d)", st))
			return cred, fmt.Errorf("%s token expired; please sign in again", spec.name)
		}
		return cred, nil
	}
	cred.Token = strings.TrimSpace(resp.Token)
	if strings.TrimSpace(resp.RefreshToken) != "" {
		cred.RefreshToken = strings.TrimSpace(resp.RefreshToken)
		if cred.DeviceChat || spec.deviceOnly {
			cred.DeviceRefresh = cred.RefreshToken
		}
	}
	if exp := qoderParseExpiryMs(resp.ExpiresAt); exp > 0 {
		cred.ExpiresAt = exp
	}
	updateNexoCNAuth(spec.id, cred.UID, user, cred, "")
	return cred, nil
}

func nexoQoderFallbackModels(agent string) []catalog.Model {
	if agent == NexoQwenWorkID {
		return []catalog.Model{
			{ID: "flash", Name: "标准", Images: true},
			{ID: "pro", Name: "高级", Images: true},
			{ID: "qwen3.8-max-preview", Name: "Qwen3.8-Max", Images: true},
		}
	}
	if agent == NexoQoderCNID {
		return []catalog.Model{
			{ID: "ultimate", Name: "Ultimate", Images: true},
			{ID: "performance", Name: "Performance", Images: true},
			{ID: "efficient", Name: "Efficient", Images: true},
			{ID: "lite", Name: "Lite", Images: true},
		}
	}
	ids := []string{"ultimate", "fast", "performance", "efficient", "smodel", "cmodel", "qmodel_38max", "qfmodel", "kmodel_latest", "gmodel", "dmodel", "mmodel"}
	out := make([]catalog.Model, 0, len(ids))
	for _, id := range ids {
		out = append(out, catalog.Model{ID: id, Name: id, Images: true})
	}
	return out
}

func fetchNexoQoderModels(ctx context.Context, spec nexoQoderSiteSpec, rec nexoCNRecord) ([]catalog.Model, error) {
	var cred qoder.Credential
	if json.Unmarshal(rec.Auth, &cred) != nil || cred.Token == "" {
		return nexoQoderFallbackModels(spec.id), nil
	}
	cred, err := refreshNexoQoderIfNeeded(ctx, spec, cred, rec.User, false)
	if err != nil {
		return nexoQoderFallbackModels(spec.id), nil
	}
	listURL := strings.TrimRight(spec.api, "/") + qoderModelsPath
	hdr, err := qoderSignHeaders(spec, listURL, cred, "")
	if err != nil {
		return nexoQoderFallbackModels(spec.id), nil
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, listURL, nil)
	if err != nil {
		return nexoQoderFallbackModels(spec.id), nil
	}
	req.Header = hdr
	res, err := cnHTTPClient(15 * time.Second).Do(req)
	if err != nil || res.StatusCode >= 400 {
		if res != nil {
			res.Body.Close()
		}
		return nexoQoderFallbackModels(spec.id), nil
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	var parsed map[string]any
	if json.Unmarshal(raw, &parsed) != nil {
		return nexoQoderFallbackModels(spec.id), nil
	}
	// Flatten arrays under root or parsed["data"] containing model objects with key/display_name
	seen := map[string]bool{}
	var out []catalog.Model
	var scan func(v any)
	scan = func(v any) {
		switch x := v.(type) {
		case []any:
			for _, item := range x {
				if m, ok := item.(map[string]any); ok {
					if key, _ := m["key"].(string); strings.TrimSpace(key) != "" {
						id := strings.TrimSpace(key)
						if seen[id] {
							continue
						}
						seen[id] = true
						name := firstNonEmpty(fmt.Sprint(m["display_name"]), fmt.Sprint(m["name"]), id)
						if name == "<nil>" {
							name = id
						}
						vl, _ := m["is_vl"].(bool)
						out = append(out, catalog.Model{ID: id, Name: name, Images: vl})
					}
				}
			}
		case map[string]any:
			for _, sub := range x {
				scan(sub)
			}
		}
	}
	scan(parsed)
	if len(out) == 0 {
		return nexoQoderFallbackModels(spec.id), nil
	}
	nexoQoderModelsMu.Lock()
	nexoQoderModels[spec.id] = out
	nexoQoderModelsMu.Unlock()
	return out, nil
}

func qoderBuildChatBody(spec nexoQoderSiteSpec, openAIReq map[string]any) map[string]any {
	model, _ := openAIReq["model"].(string)
	if model == "" {
		model = "performance"
	}
	maxTokens := 32000
	if mt, ok := openAIReq["max_completion_tokens"].(float64); ok && mt > 0 {
		maxTokens = int(mt)
	} else if mt, ok := openAIReq["max_tokens"].(float64); ok && mt > 0 {
		maxTokens = int(mt)
	}
	if model == "lmodel" && maxTokens > 131072 {
		maxTokens = 131072
	}
	enableThinking := false
	eff, _ := openAIReq["reasoning_effort"].(string)
	if eff != "" && eff != "none" {
		enableThinking = true
	}

	rawMsgs, _ := openAIReq["messages"].([]any)
	var sysParts []string
	var convMsgs []map[string]any
	for _, rm := range rawMsgs {
		m, _ := rm.(map[string]any)
		if m == nil {
			continue
		}
		role, _ := m["role"].(string)
		txt, imgs := traeExtractParts(m["content"])
		if role == "system" || role == "developer" {
			if txt != "" {
				sysParts = append(sysParts, txt)
			}
			continue
		}
		var parts []map[string]any
		if txt != "" {
			parts = append(parts, map[string]any{"type": "text", "text": txt})
		}
		for _, img := range imgs {
			parts = append(parts, img)
		}
		if len(parts) == 0 {
			parts = append(parts, map[string]any{"type": "text", "text": " "})
		}
		entry := map[string]any{"role": role, "content": parts}
		if role == "tool" {
			entry["tool_call_id"] = fmt.Sprint(m["tool_call_id"])
		}
		if tcs, ok := m["tool_calls"].([]any); ok && len(tcs) > 0 {
			entry["tool_calls"] = tcs
		}
		convMsgs = append(convMsgs, entry)
	}
	sysText := spec.systemPrompt
	if len(sysParts) > 0 {
		sysText += "\n\n" + strings.Join(sysParts, "\n\n")
	}
	sysItem := map[string]any{"type": "text", "text": sysText}
	allMsgs := append([]map[string]any{{"role": "system", "content": []map[string]any{sysItem}}}, convMsgs...)

	reqID := cnNewUUID()
	taskID := cnNewUUID()
	sessionID := cnNewUUID()
	params := map[string]any{
		"enable_thinking": enableThinking,
		"max_tokens":      maxTokens,
	}
	if eff != "" {
		params["reasoning_effort"] = eff
	}
	biz := map[string]any{
		"product":  spec.businessProduct,
		"version":  spec.cosyVersion,
		"type":     "agent",
		"id":       taskID,
		"name":     "",
		"begin_at": time.Now().UnixMilli(),
		"stage":    "start",
	}
	if spec.id != NexoQwenWorkID {
		biz["model_key"] = model
	}
	body := map[string]any{
		"request_id":     reqID,
		"request_set_id": taskID,
		"chat_record_id": reqID,
		"session_id":     sessionID,
		"parameters":     params,
		"business":       biz,
		"agent_id":       "agent_common",
		"task_id":        "common",
		"session_type":   spec.sessionType,
		"model_config": map[string]any{
			"key":             model,
			"enable_thinking": enableThinking,
		},
		"system":   []map[string]any{sysItem},
		"messages": allMsgs,
	}
	if spec.id != NexoQwenWorkID {
		body["stream"] = true
		body["chat_task"] = "FREE_INPUT"
		body["is_reply"] = true
		body["is_retry"] = false
		body["source"] = 1
		body["version"] = "3"
		body["aliyun_user_type"] = ""
	}
	if tools, ok := openAIReq["tools"].([]any); ok && len(tools) > 0 {
		body["tools"] = tools
	}
	return body
}

func qoderTranslateSSEToOpenAI(body io.Reader, model string) *http.Response {
	pr, pw := io.Pipe()
	go func() {
		defer pw.Close()
		defer func() {
			if rc, ok := body.(io.Closer); ok {
				_ = rc.Close()
			}
		}()

		sc := bufio.NewScanner(body)
		sc.Buffer(make([]byte, 0, 64<<10), 16<<20)
		sawFinish := false
		for sc.Scan() {
			line := strings.TrimSpace(sc.Text())
			if !strings.HasPrefix(line, "data:") {
				continue
			}
			payload := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
			var env struct {
				StatusCodeValue *int   `json:"statusCodeValue"`
				Body            string `json:"body"`
			}
			if json.Unmarshal([]byte(payload), &env) != nil || (env.StatusCodeValue != nil && *env.StatusCodeValue >= 400) {
				cnInterruptStream(pw, errors.New("invalid Qoder stream envelope"))
				return
			}
			inner := strings.TrimSpace(env.Body)
			if inner == "" {
				continue
			}
			if inner == "[DONE]" {
				_, _ = io.WriteString(pw, "data: [DONE]\n\n")
				return
			}
			var chunk map[string]any
			if json.Unmarshal([]byte(inner), &chunk) != nil || chunk == nil || chunk["error"] != nil {
				cnInterruptStream(pw, errors.New("invalid Qoder stream event"))
				return
			}
			if choices, ok := chunk["choices"].([]any); ok && len(choices) > 0 {
				first, _ := choices[0].(map[string]any)
				if reason, _ := first["finish_reason"].(string); reason != "" {
					if reason == "error" {
						cnInterruptStream(pw, errors.New("Qoder generation failed"))
						return
					}
					sawFinish = true
				}
			}
			if chunk["model"] == nil || chunk["model"] == "" {
				chunk["model"] = model
			}
			cnWriteSSEData(pw, chunk)
		}
		if sc.Err() != nil || !sawFinish {
			cnInterruptStream(pw, sc.Err())
		}
	}()
	return &http.Response{
		StatusCode: http.StatusOK,
		Status:     "200 OK",
		Header:     http.Header{"Content-Type": {"text/event-stream; charset=utf-8"}},
		Body:       pr,
	}
}

func buildNexoQoderProvider(agent string, records []nexoCNRecord) Provider {
	spec := qoderSiteSpecFor(agent)
	active := records[0]
	return Provider{
		ID:           spec.id,
		Name:         spec.name,
		Chat:         "https://nexo-cn.local/" + spec.id + "/v1",
		ReplyHeaders: nexoCNReplyHeaders,
		Account: &Account{
			Agent: spec.id,
			User:  active.User,
			Plan:  active.Plan,
			models: func() []catalog.Model {
				nexoQoderModelsMu.Lock()
				cached := slices.Clone(nexoQoderModels[spec.id])
				nexoQoderModelsMu.Unlock()
				if len(cached) > 0 {
					return cached
				}
				return nexoQoderFallbackModels(spec.id)
			},
			fetch: func(ctx context.Context) ([]catalog.Model, error) {
				return fetchNexoQoderModels(ctx, spec, active)
			},
			transport: func(req *http.Request) (*http.Response, error) {
				var rawBody []byte
				if req.Body != nil {
					rawBody, _ = io.ReadAll(io.LimitReader(req.Body, 16<<20))
					_ = req.Body.Close()
				}
				var openAIReq map[string]any
				if json.Unmarshal(rawBody, &openAIReq) != nil {
					return cnErrorResponse(http.StatusBadRequest, "invalid OpenAI chat request"), nil
				}
				model, _ := openAIReq["model"].(string)
				wantStream, _ := openAIReq["stream"].(bool)
				chatBody := qoderBuildChatBody(spec, openAIReq)
				hint := nexoRequestHintFrom(req.Context())
				if hint.SessionID != "" {
					chatBody["session_id"] = cnUUIDFromSeed(spec.id + ":" + hint.SessionID)
				}
				plainJSON, _ := json.Marshal(chatBody)
				wire := qoderEncodeBody(string(plainJSON))
				chatURL := strings.TrimRight(spec.api, "/") + qoderChatPath

				candidates, unavailable := cnPoolReady(req.Context(), spec.id, listEnabledNexoCNRecords(spec.id))
				if unavailable != nil {
					return unavailable, nil
				}

				var lastErr error
				fallbackReason := ""
				for idx, rec := range candidates {
					var cred qoder.Credential
					if json.Unmarshal(rec.Auth, &cred) != nil || cred.Token == "" {
						continue
					}
					release, inFlightNow := cnPoolAcquire(rec)
					if release == nil {
						return cnErrorResponse(http.StatusTooManyRequests, "account cooling down", "rate_limit_exceeded"), nil
					}
					stopRelease := context.AfterFunc(req.Context(), release)
					originalRelease := release
					release = func() { stopRelease(); originalRelease() }
					cred, err := refreshNexoQoderIfNeeded(req.Context(), spec, cred, rec.User, false)
					if err != nil {
						release()
						lastErr = err
						if idx == 0 && fallbackReason == "" {
							fallbackReason = "failover:auth_refresh"
						}
						continue
					}
					hdr, err := qoderSignHeaders(spec, chatURL, cred, wire)
					if err != nil {
						release()
						lastErr = err
						continue
					}
					hdr.Set("Accept", "text/event-stream")
					hdr.Set("Cache-Control", "no-cache")
					hdr.Set("X-Model-Key", model)
					hdr.Set("X-Model-Source", "system")

					upReq, err := http.NewRequestWithContext(req.Context(), http.MethodPost, chatURL, strings.NewReader(wire))
					if err != nil {
						release()
						return nil, err
					}
					upReq.Header = hdr
					res, err := cnSendModel(upReq)
					if err != nil {
						release()
						return nil, err
					}
					if res.StatusCode == http.StatusUnauthorized {
						res.Body.Close()
						release()
						next, failure := refreshNexoQoderIfNeeded(req.Context(), spec, cred, rec.User, true)
						return cnAuthRefreshResult(req.Context(), failure == nil && next.Token != "" && next.Token != cred.Token)
					}
					if res.StatusCode >= 400 {
						if cnShouldCoolDown(res.StatusCode) && res.Header.Get("X-Nexo-Local-Error") == "" {
							cnPoolMarkCooldown(rec, res.StatusCode, res.Header.Get("Retry-After"))
						}
						release()
						return cnWrapResponseWithPool(res, nil, spec.id, rec, model, fallbackReason, inFlightNow), nil
					}
					cnPoolMarkSuccess(rec)
					cnPoolRememberSticky(req.Context(), spec.id, rec)
					out := qoderTranslateSSEToOpenAI(res.Body, model)
					if !wantStream {
						collected := cnCollectOpenAISSEToJSON(out, model)
						return cnWrapResponseWithPool(collected, release, spec.id, rec, model, fallbackReason, inFlightNow), nil
					}
					return cnWrapResponseWithPool(out, release, spec.id, rec, model, fallbackReason, inFlightNow), nil
				}
				if lastErr != nil {
					return cnErrorResponse(http.StatusBadGateway, lastErr.Error()), nil
				}
				return cnErrorResponse(http.StatusUnauthorized, spec.name+" has no active signed-in account"), nil
			},
		},
	}
}
