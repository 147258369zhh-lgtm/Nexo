// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/yetone/magpie/internal/catalog"
)

const (
	traeWebHost           = "https://www.trae.cn"
	traeAuthHost          = "https://api.trae.cn"
	traeAPIHost           = "https://trae-api-cn.mchost.guru"
	traeConsoleHost       = "https://console.enterprise.trae.cn"
	traeClientID          = "ono9krqynydwx5"
	traeSoloClientID      = "en1oxy7wnw8j9n"
	traeAppID             = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"
	traeIDEVersion        = "3.3.65"
	traeClientVersion     = "0.1.69"
	traeClientVersionCode = "20260917"
	traePluginVersion     = "2.3.24254"
	traeBrand             = "ASUS TUF Gaming A15 FA507RM_FA507RM"
)

var traeFunctions = []string{"chat_v3", "solo_work_lite", "solo_agent", "solo_agent_lite", "solo_coder"}

type nexoTraeAuth struct {
	Token         string `json:"token"`
	Refresh       string `json:"refresh"`
	ExpiresMs     int64  `json:"expiresMs"`
	ClientID      string `json:"clientId"`
	UID           string `json:"uid"`
	Name          string `json:"name,omitempty"`
	APIHost       string `json:"apiHost,omitempty"`
	AuthHost      string `json:"authHost,omitempty"`
	DeviceID      string `json:"deviceId"`
	MachineID     string `json:"machineId"`
	DevicePrivPEM string `json:"devicePrivPem,omitempty"`
	DevicePubB64  string `json:"devicePubB64,omitempty"`
	Enterprise    bool   `json:"enterprise,omitempty"`
}

func traeGenerateDeviceKeys() (privPEM, pubB64 string, err error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return "", "", err
	}
	privDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return "", "", err
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		return "", "", err
	}
	privBlock := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: privDER})
	return string(privBlock), base64.StdEncoding.EncodeToString(pubDER), nil
}

func traeSignProof(path, clientID, refresh, privPEM string) (map[string]any, error) {
	block, _ := pem.Decode([]byte(privPEM))
	if block == nil {
		return nil, errors.New("invalid EC private key")
	}
	key, err := x509.ParseECPrivateKey(block.Bytes)
	if err != nil {
		return nil, err
	}
	at := time.Now().Unix()
	nonce := cnRandHex(16)
	text := strings.Join([]string{"POST", path, clientID, refresh, strconv.FormatInt(at, 10), nonce}, "\n")
	digest := sha256.Sum256([]byte(text))
	sig, err := ecdsa.SignASN1(rand.Reader, key, digest[:])
	if err != nil {
		return nil, err
	}
	return map[string]any{
		"Signature": base64.StdEncoding.EncodeToString(sig),
		"Timestamp": at,
		"Nonce":     nonce,
	}, nil
}

func traeAllowedHost(raw string) string {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return ""
	}
	if !strings.Contains(raw, "://") {
		raw = "https://" + raw
	}
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || u.Host == "" {
		return ""
	}
	h := strings.ToLower(u.Hostname())
	if strings.HasSuffix(h, ".mchost.guru") || strings.HasSuffix(h, ".trae.cn") || h == "trae.cn" {
		return u.Scheme + "://" + u.Host
	}
	return ""
}

func traeParseWhenMs(v any) int64 {
	switch x := v.(type) {
	case float64:
		if x <= 0 {
			return 0
		}
		if x < 1e12 {
			return int64(x) * 1000
		}
		return int64(x)
	case string:
		s := strings.TrimSpace(x)
		if s == "" {
			return 0
		}
		if n, err := strconv.ParseInt(s, 10, 64); err == nil {
			if n < 1e12 {
				return n * 1000
			}
			return n
		}
		for _, layout := range []string{time.RFC3339Nano, time.RFC3339, "2006-01-02 15:04:05"} {
			if t, err := time.Parse(layout, s); err == nil {
				return t.UnixMilli()
			}
		}
	}
	return 0
}

func traePlainExchange(ctx context.Context, authHost, refresh, clientID string) (nexoTraeAuth, error) {
	payload, _ := json.Marshal(map[string]any{
		"ClientID":     firstNonEmpty(clientID, traeClientID),
		"RefreshToken": refresh,
		"ClientSecret": "-",
		"UserID":       "",
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(authHost, "/")+"/cloudide/api/v3/trae/oauth/ExchangeToken", bytes.NewReader(payload))
	if err != nil {
		return nexoTraeAuth{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	res, err := cnHTTPClient(20 * time.Second).Do(req)
	if err != nil {
		return nexoTraeAuth{}, err
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 1<<20))
	var outer struct {
		Result    json.RawMessage `json:"Result"`
		ResultLow json.RawMessage `json:"result"`
	}
	_ = json.Unmarshal(raw, &outer)
	innerRaw := outer.Result
	if len(innerRaw) == 0 {
		innerRaw = outer.ResultLow
	}
	if len(innerRaw) == 0 {
		innerRaw = raw
	}
	var r map[string]any
	if json.Unmarshal(innerRaw, &r) != nil {
		return nexoTraeAuth{}, fmt.Errorf("Trae ExchangeToken HTTP %d", res.StatusCode)
	}
	str := func(keys ...string) string {
		for _, k := range keys {
			if v, ok := r[k].(string); ok && strings.TrimSpace(v) != "" {
				return strings.TrimSpace(v)
			}
		}
		return ""
	}
	tok := str("Token", "token")
	if res.StatusCode < 200 || res.StatusCode >= 300 || tok == "" {
		return nexoTraeAuth{}, fmt.Errorf("Trae sign-in expired (HTTP %d)", res.StatusCode)
	}
	out := nexoTraeAuth{
		Token:     tok,
		Refresh:   firstNonEmpty(str("RefreshToken", "refreshToken"), refresh),
		ExpiresMs: firstNonZeroInt64(traeParseWhenMs(r["TokenExpireAt"]), traeParseWhenMs(r["tokenExpireAt"])),
		ClientID:  firstNonEmpty(str("ClientID", "clientId"), clientID),
	}
	if uiRaw, ok := r["UserInfo"]; ok {
		if uiMap, ok := uiRaw.(map[string]any); ok {
			out.UID = fmt.Sprint(firstNonNil(uiMap["UserID"], uiMap["userId"]))
			out.Name = fmt.Sprint(firstNonNil(uiMap["ScreenName"], uiMap["screenName"]))
			if h, ok := uiMap["Host"].(string); ok {
				out.APIHost = traeAllowedHost(h)
			}
		}
	}
	return out, nil
}

func firstNonZeroInt64(vals ...int64) int64 {
	for _, v := range vals {
		if v > 0 {
			return v
		}
	}
	return 0
}

func firstNonNil(vals ...any) any {
	for _, v := range vals {
		if v != nil {
			return v
		}
	}
	return ""
}

func traeBoundExchange(ctx context.Context, a nexoTraeAuth, authHost string) (nexoTraeAuth, error) {
	if a.DevicePrivPEM == "" || a.DevicePubB64 == "" {
		priv, pub, err := traeGenerateDeviceKeys()
		if err != nil {
			return a, err
		}
		a.DevicePrivPEM, a.DevicePubB64 = priv, pub
	}
	path := "/trae/api/v3/oauth/ExchangeToken"
	clients := []struct {
		clientID string
		platform string
		version  string
	}{
		{traeSoloClientID, "SOLO_PC", "0.1.64"},
		{traeClientID, "IDE_PC", "3.3.99"},
	}
	var lastErr error
	for _, c := range clients {
		proof, err := traeSignProof(path, c.clientID, a.Refresh, a.DevicePrivPEM)
		if err != nil {
			lastErr = err
			continue
		}
		payload, _ := json.Marshal(map[string]any{
			"ClientID":     c.clientID,
			"ClientSecret": "",
			"RefreshToken": a.Refresh,
			"DeviceInfo": map[string]any{
				"DeviceID":        a.DeviceID,
				"MachineID":       a.MachineID,
				"PlatformCode":    c.platform,
				"DeviceType":      "PC",
				"DeviceName":      "",
				"DeviceModel":     "",
				"ClientVersion":   c.version,
				"DevicePublicKey": a.DevicePubB64,
				"DeviceBrand":     traeBrand,
				"DeviceCPU":       "AMD",
				"OSInfo":          "Windows",
				"OSVersion":       "10.0.22631",
			},
			"DeviceProof": proof,
			"IDEVersion":  c.version,
		})
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(authHost, "/")+path, bytes.NewReader(payload))
		if err != nil {
			lastErr = err
			continue
		}
		req.Header.Set("Content-Type", "application/json")
		if a.Token != "" {
			req.Header.Set("Authorization", "Cloud-IDE-JWT "+a.Token)
		}
		res, err := cnHTTPClient(20 * time.Second).Do(req)
		if err != nil {
			lastErr = err
			continue
		}
		raw, _ := io.ReadAll(io.LimitReader(res.Body, 1<<20))
		res.Body.Close()
		var outer struct {
			Result    map[string]any `json:"Result"`
			ResultLow map[string]any `json:"result"`
		}
		_ = json.Unmarshal(raw, &outer)
		r := outer.Result
		if len(r) == 0 {
			r = outer.ResultLow
		}
		if res.StatusCode >= 200 && res.StatusCode < 300 && r != nil {
			tok, _ := r["Token"].(string)
			if tok == "" {
				tok, _ = r["token"].(string)
			}
			if tok != "" {
				a.Token = tok
				if rf, _ := r["RefreshToken"].(string); rf != "" {
					a.Refresh = rf
				} else if rf, _ := r["refreshToken"].(string); rf != "" {
					a.Refresh = rf
				}
				if exp := firstNonZeroInt64(traeParseWhenMs(r["TokenExpireAt"]), traeParseWhenMs(r["tokenExpireAt"])); exp > 0 {
					a.ExpiresMs = exp
				}
				return a, nil
			}
		}
		lastErr = fmt.Errorf("bound ExchangeToken status %d", res.StatusCode)
	}
	return a, lastErr
}

func startNexoTraeCNSignIn(siteParam string) (SignInState, error) {
	enterprise := strings.EqualFold(strings.TrimSpace(siteParam), "enterprise")
	deviceID := cnNewUUID()
	machineID := cnNewUUID()
	traceID := cnNewUUID()
	privPEM, pubB64, _ := traeGenerateDeviceKeys()

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return SignInState{}, fmt.Errorf("Trae CN callback listener: %w", err)
	}
	callbackURL := fmt.Sprintf("http://%s/authorize", ln.Addr().String())
	q := url.Values{
		"login_version":    {"1"},
		"auth_from":        {"solo"},
		"login_channel":    {"native_ide"},
		"plugin_version":   {traePluginVersion},
		"auth_type":        {"local"},
		"client_id":        {traeClientID},
		"redirect":         {"0"},
		"login_trace_id":   {traceID},
		"auth_callback_url": {callbackURL},
		"machine_id":       {machineID},
		"device_id":        {deviceID},
		"x_device_id":      {deviceID},
		"x_machine_id":     {machineID},
		"x_device_brand":   {traeBrand},
		"x_device_type":    {"windows"},
		"x_os_version":     {"Windows 10 Pro"},
		"x_env":            {""},
		"x_app_version":    {traeIDEVersion},
		"x_app_type":       {"stable"},
		"hide_saas_login":  {"false"},
	}
	authPage := traeWebHost + "/authorization?" + q.Encode()
	if enterprise {
		authPage = traeConsoleHost + "/authorization?" + q.Encode()
	}

	var finishOnce sync.Once
	var sess *nexoCNSignInSession

	handleCallbackURL := func(raw string) error {
		u, err := url.Parse(strings.TrimSpace(raw))
		if err != nil {
			return errors.New("invalid Trae callback URL")
		}
		qp := u.Query()
		if errCode := qp.Get("error"); errCode != "" {
			msg := firstNonEmpty(qp.Get("error_description"), errCode)
			finishOnce.Do(func() { sess.setFailed(errors.New(msg)) })
			return errors.New(msg)
		}
		var jwtObj, infoObj map[string]any
		_ = json.Unmarshal([]byte(qp.Get("userJwt")), &jwtObj)
		_ = json.Unmarshal([]byte(qp.Get("userInfo")), &infoObj)
		strFrom := func(m map[string]any, keys ...string) string {
			for _, k := range keys {
				if v, ok := m[k]; ok && v != nil {
					if s := strings.TrimSpace(fmt.Sprint(v)); s != "" && s != "<nil>" {
						return s
					}
				}
			}
			return ""
		}
		token := strFrom(jwtObj, "Token", "token")
		refresh := firstNonEmpty(strFrom(jwtObj, "RefreshToken", "refreshToken"), qp.Get("refreshToken"))
		expiresMs := firstNonZeroInt64(traeParseWhenMs(jwtObj["TokenExpireAt"]), traeParseWhenMs(jwtObj["tokenExpireAt"]))
		clientID := firstNonEmpty(strFrom(jwtObj, "ClientID", "clientId"), qp.Get("clientId"), traeClientID)
		uid := firstNonEmpty(strFrom(infoObj, "UserID", "userId"), qp.Get("userId"))
		name := strFrom(infoObj, "ScreenName", "screenName")
		host := firstNonEmpty(
			traeAllowedHost(qp.Get("host")),
			traeAllowedHost(strFrom(infoObj, "Host")),
		)
		if enterprise && host == "" {
			host = firstNonEmpty(traeAllowedHost(qp.Get("consoleHost")), traeConsoleHost)
		}
		authHost := firstNonEmpty(traeAllowedHost(qp.Get("authHost")), traeAllowedHost(qp.Get("auth_host")), traeAuthHost)

		if token == "" && refresh != "" {
			ex, exErr := traePlainExchange(context.Background(), authHost, refresh, clientID)
			if exErr != nil {
				finishOnce.Do(func() { sess.setFailed(exErr) })
				return exErr
			}
			token = ex.Token
			refresh = firstNonEmpty(ex.Refresh, refresh)
			if ex.ExpiresMs > 0 {
				expiresMs = ex.ExpiresMs
			}
			uid = firstNonEmpty(uid, ex.UID)
			name = firstNonEmpty(name, ex.Name)
			host = firstNonEmpty(host, ex.APIHost)
		}
		if token == "" {
			err := errors.New("Trae callback contained no token")
			finishOnce.Do(func() { sess.setFailed(err) })
			return err
		}
		auth := nexoTraeAuth{
			Token:         token,
			Refresh:       refresh,
			ExpiresMs:     expiresMs,
			ClientID:      clientID,
			UID:           uid,
			Name:          name,
			APIHost:       firstNonEmpty(host, traeAPIHost),
			AuthHost:      authHost,
			DeviceID:      deviceID,
			MachineID:     machineID,
			DevicePrivPEM: privPEM,
			DevicePubB64:  pubB64,
			Enterprise:    enterprise,
		}
		if auth.Refresh != "" {
			if bound, bErr := traeBoundExchange(context.Background(), auth, authHost); bErr == nil {
				auth = bound
			}
		}
		label := firstNonEmpty(auth.Name, auth.UID, "Trae CN")
		plan := "Trae CN"
		if enterprise {
			plan = "Trae CN 企业版"
		}
		rawAuth, _ := json.Marshal(auth)
		if err := upsertNexoCNRecord(nexoCNRecord{
			Agent: NexoTraeCNID,
			User:  label,
			UID:   auth.UID,
			Plan:  plan,
			On:    true,
			Auth:  rawAuth,
		}); err != nil {
			finishOnce.Do(func() { sess.setFailed(err) })
			return err
		}
		finishOnce.Do(func() { sess.setDone(label, plan) })
		return nil
	}

	var ctx context.Context
	sess, ctx = newNexoCNSignInSession(NexoTraeCNID, authPage, "", true, handleCallbackURL)

	srv := &http.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Access-Control-Allow-Origin", "*")
			w.Header().Set("Access-Control-Allow-Methods", "GET, OPTIONS")
			w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
			if r.Method == http.MethodOptions {
				w.WriteHeader(http.StatusNoContent)
				return
			}
			if r.URL.Path != "/authorize" {
				http.NotFound(w, r)
				return
			}
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			if err := handleCallbackURL(r.URL.String()); err != nil {
				_, _ = io.WriteString(w, "<html><body><h3>Trae 登录未完成</h3><p>"+err.Error()+"</p></body></html>")
				return
			}
			_, _ = io.WriteString(w, "<html><body><h3>Trae 登录成功</h3><p>您可以关闭此页面返回 Nexo。</p></body></html>")
		}),
	}
	go func() { _ = srv.Serve(ln) }()
	go func() {
		<-ctx.Done()
		_ = srv.Close()
		_ = ln.Close()
		sess.setFailed(errors.New("Trae sign-in timed out or canceled"))
	}()
	return sess.snapshot(), nil
}

var (
	nexoTraeRefreshMu sync.Mutex
	nexoTraeModelsMu  sync.Mutex
	nexoTraeModels    []catalog.Model
)

func nexoTraeFallbackModels() []catalog.Model {
	return []catalog.Model{
		{ID: "glm-5.2", Name: "GLM-5.2", Images: true},
		{ID: "glm-5", Name: "GLM-5", Images: true},
		{ID: "kimi-k2.6", Name: "Kimi K2.6", Images: true},
		{ID: "qwen-3.7-plus", Name: "Qwen 3.7 Plus", Images: true},
		{ID: "DeepSeek-V4-Pro", Name: "DeepSeek V4 Pro", Images: true},
		{ID: "DeepSeek-V4-Flash", Name: "DeepSeek V4 Flash", Images: true},
		{ID: "deepseek-v4.1-flash", Name: "DeepSeek V4.1 Flash", Images: true},
	}
}

func refreshNexoTraeIfNeeded(ctx context.Context, a nexoTraeAuth, user string, force bool) (nexoTraeAuth, error) {
	now := time.Now().UnixMilli()
	if !force && a.Token != "" && (a.ExpiresMs == 0 || now < a.ExpiresMs-5*60*1000) {
		return a, nil
	}
	if strings.TrimSpace(a.Refresh) == "" {
		return a, nil
	}
	nexoTraeRefreshMu.Lock()
	defer nexoTraeRefreshMu.Unlock()

	authHost := firstNonEmpty(a.AuthHost, traeAuthHost)
	if next, err := traeBoundExchange(ctx, a, authHost); err == nil {
		updateNexoCNAuth(NexoTraeCNID, next.UID, user, next, "")
		return next, nil
	}
	ex, err := traePlainExchange(ctx, authHost, a.Refresh, a.ClientID)
	if err != nil {
		if force {
			updateNexoCNAuth(NexoTraeCNID, a.UID, user, a, err.Error())
		}
		return a, err
	}
	a.Token = ex.Token
	a.Refresh = firstNonEmpty(ex.Refresh, a.Refresh)
	if ex.ExpiresMs > 0 {
		a.ExpiresMs = ex.ExpiresMs
	}
	updateNexoCNAuth(NexoTraeCNID, a.UID, user, a, "")
	return a, nil
}

func traeApplyIDEHeaders(h http.Header, a nexoTraeAuth, reqID string) {
	h.Set("Content-Type", "application/json")
	h.Set("Accept", "application/json")
	h.Set("Authorization", "Cloud-IDE-JWT "+a.Token)
	h.Set("X-Cloudide-Token", a.Token)
	h.Set("x-ide-token", a.Token)
	h.Set("x-uid", a.UID)
	h.Set("x-app-id", traeAppID)
	h.Set("x-device-id", a.DeviceID)
	h.Set("x-machine-id", a.MachineID)
	h.Set("x-request-id", reqID)
	h.Set("x-app-version", traeClientVersion)
	h.Set("x-app-version-code", traeClientVersionCode)
	h.Set("x-ide-version", traeClientVersion)
	h.Set("x-ide-version-code", traeClientVersionCode)
	h.Set("x-ide-version-type", "stable")
	h.Set("x-device-cpu", "AMD")
	h.Set("x-device-brand", traeBrand)
	h.Set("x-device-type", "windows")
	h.Set("x-os-version", "Windows 10")
	h.Set("x-system-type", "Windows")
}

func fetchNexoTraeModels(ctx context.Context, rec nexoCNRecord) ([]catalog.Model, error) {
	var a nexoTraeAuth
	if json.Unmarshal(rec.Auth, &a) != nil || a.Token == "" {
		return nexoTraeFallbackModels(), nil
	}
	a, _ = refreshNexoTraeIfNeeded(ctx, a, rec.User, false)
	host := firstNonEmpty(a.APIHost, traeAPIHost)
	payload, _ := json.Marshal(map[string]any{
		"functions":          traeFunctions,
		"agent_type":         "",
		"current_config_info": map[string]any{"config_name": "", "is_custom_model": false},
		"mode_type":          0,
		"access_type":        0,
		"ab_force_vids":      "",
		"show_custom_model":  true,
	})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(host, "/")+"/api/ide/v1/batch_get_detail_param", bytes.NewReader(payload))
	if err != nil {
		return nexoTraeFallbackModels(), nil
	}
	traeApplyIDEHeaders(req.Header, a, cnNewUUID())
	res, err := cnHTTPClient(15 * time.Second).Do(req)
	if err != nil || res.StatusCode >= 400 {
		if res != nil {
			res.Body.Close()
		}
		return nexoTraeFallbackModels(), nil
	}
	defer res.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	var parsed struct {
		FunctionConfigs []struct {
			ConfigInfoList []struct {
				ConfigName    string `json:"config_name"`
				DisplayName   string `json:"display_name"`
				DisplayConfig struct {
					DisplayName string `json:"display_name"`
				} `json:"display_config"`
			} `json:"config_info_list"`
		} `json:"function_configs"`
		Data struct {
			FunctionConfigs []struct {
				ConfigInfoList []struct {
					ConfigName    string `json:"config_name"`
					DisplayName   string `json:"display_name"`
					DisplayConfig struct {
						DisplayName string `json:"display_name"`
					} `json:"display_config"`
				} `json:"config_info_list"`
			} `json:"function_configs"`
		} `json:"data"`
	}
	_ = json.Unmarshal(raw, &parsed)
	groups := parsed.FunctionConfigs
	if len(groups) == 0 {
		groups = parsed.Data.FunctionConfigs
	}
	seen := map[string]bool{}
	var out []catalog.Model
	for _, g := range groups {
		for _, m := range g.ConfigInfoList {
			id := strings.TrimSpace(m.ConfigName)
			if id == "" || seen[id] {
				continue
			}
			seen[id] = true
			name := firstNonEmpty(m.DisplayConfig.DisplayName, m.DisplayName, id)
			out = append(out, catalog.Model{ID: id, Name: name, Images: true})
		}
	}
	if len(out) == 0 {
		return nexoTraeFallbackModels(), nil
	}
	nexoTraeModelsMu.Lock()
	nexoTraeModels = out
	nexoTraeModelsMu.Unlock()
	return out, nil
}

func traeExtractParts(content any) (text string, images []map[string]any) {
	switch v := content.(type) {
	case string:
		return v, nil
	case []any:
		var sb strings.Builder
		for _, raw := range v {
			p, _ := raw.(map[string]any)
			if p == nil {
				continue
			}
			pt, _ := p["type"].(string)
			switch pt {
			case "text", "input_text":
				if s, ok := p["text"].(string); ok {
					sb.WriteString(s)
				}
			case "image_url", "input_image":
				if iu, ok := p["image_url"].(map[string]any); ok {
					if u, ok := iu["url"].(string); ok && u != "" {
						images = append(images, map[string]any{"type": "image_url", "image_url": map[string]any{"url": u}})
					}
				} else if u, ok := p["url"].(string); ok && u != "" {
					images = append(images, map[string]any{"type": "image_url", "image_url": map[string]any{"url": u}})
				}
			}
		}
		return sb.String(), images
	}
	return "", nil
}

func traeBuildMessages(rawMsgs []any) []map[string]any {
	var out []map[string]any
	for _, item := range rawMsgs {
		m, _ := item.(map[string]any)
		if m == nil {
			continue
		}
		role, _ := m["role"].(string)
		if role == "developer" {
			role = "system"
		}
		text, images := traeExtractParts(m["content"])
		msg := map[string]any{"role": role}
		switch role {
		case "assistant":
			msg["text"] = text
			if len(images) > 0 {
				msg["images"] = images
			}
			if rawTCs, ok := m["tool_calls"].([]any); ok && len(rawTCs) > 0 {
				var calls []map[string]any
				for idx, rtc := range rawTCs {
					tc, _ := rtc.(map[string]any)
					if tc == nil {
						continue
					}
					fn, _ := tc["function"].(map[string]any)
					name, _ := fn["name"].(string)
					if strings.TrimSpace(name) == "" {
						continue
					}
					args, _ := fn["arguments"].(string)
					if args == "" {
						args = "{}"
					}
					calls = append(calls, map[string]any{
						"id":   firstNonEmpty(fmt.Sprint(tc["id"]), fmt.Sprintf("call_%d", idx+1)),
						"type": "function",
						"function_call": map[string]any{
							"name":      name,
							"arguments": args,
						},
					})
				}
				if len(calls) > 0 {
					msg["calls"] = calls
				}
			}
		case "tool":
			msg["role"] = "tool"
			msg["tool_call_id"] = fmt.Sprint(m["tool_call_id"])
			if text == "" {
				text = "(no output)"
			}
			msg["text"] = text
		default:
			if role != "system" {
				msg["role"] = "user"
			}
			msg["text"] = text
			if len(images) > 0 {
				msg["images"] = images
			}
		}
		out = append(out, msg)
	}
	return out
}

func traeBuildChatPayload(openAIReq map[string]any, fnName, sessionID, reqID string) map[string]any {
	model, _ := openAIReq["model"].(string)
	rawMsgs, _ := openAIReq["messages"].([]any)
	body := map[string]any{
		"messages":    traeBuildMessages(rawMsgs),
		"function":    fnName,
		"config_name": model,
		"model":       model,
		"stream":      true,
		"request_id":  reqID,
		"session_id":  sessionID,
	}
	if eff, ok := openAIReq["reasoning_effort"].(string); ok && eff != "" {
		body["reasoning_effort"] = eff
	}
	if temp, ok := openAIReq["temperature"].(float64); ok {
		body["temperature"] = temp
	}
	if mt, ok := openAIReq["max_completion_tokens"].(float64); ok && mt > 0 {
		body["max_tokens"] = int(mt)
	} else if mt, ok := openAIReq["max_tokens"].(float64); ok && mt > 0 {
		body["max_tokens"] = int(mt)
	}
	if tools, ok := openAIReq["tools"].([]any); ok && len(tools) > 0 {
		body["tools"] = tools
		if tc, ok := openAIReq["tool_choice"]; ok {
			body["tool_choice"] = tc
		}
	}
	return body
}

var traeAnswerEvents = map[string]bool{
	"": true, "output": true, "message": true, "delta": true,
	"content": true, "text": true, "answer": true, "chunk": true,
	"output_delta": true, "message_delta": true,
}

func traeNormalizeEvent(s string) string {
	s = strings.TrimSpace(strings.ToLower(s))
	s = strings.ReplaceAll(s, "-", "_")
	return s
}

func traeTranslateSSEToOpenAI(body io.Reader, model string) *http.Response {
	pr, pw := io.Pipe()
	go func() {
		defer pw.Close()
		defer func() {
			if rc, ok := body.(io.Closer); ok {
				_ = rc.Close()
			}
		}()

		id := "chatcmpl-" + cnRandHex(12)
		created := time.Now().Unix()
		sc := bufio.NewScanner(body)
		sc.Buffer(make([]byte, 0, 64<<10), 16<<20)

		var curEvent string
		var dataLines []string
		finish := "stop"
		var sawTool bool

		emitDelta := func(delta map[string]any, fr *string, usage map[string]any) {
			chunk := cnOpenAIDeltaChunk{
				ID:      id,
				Object:  "chat.completion.chunk",
				Created: created,
				Model:   model,
				Choices: []struct {
					Index        int            `json:"index"`
					Delta        map[string]any `json:"delta,omitempty"`
					FinishReason *string        `json:"finish_reason"`
				}{{
					Index:        0,
					Delta:        delta,
					FinishReason: fr,
				}},
				Usage: usage,
			}
			cnWriteSSEData(pw, chunk)
		}

		flush := func() bool {
			if len(dataLines) == 0 {
				return true
			}
			raw := strings.Join(dataLines, "\n")
			dataLines = nil
			ev := traeNormalizeEvent(curEvent)
			curEvent = ""
			if raw == "[DONE]" {
				return false
			}
			var d map[string]any
			if json.Unmarshal([]byte(raw), &d) != nil {
				return true
			}
			if ev == "" {
				if e, _ := d["event"].(string); e != "" {
					ev = traeNormalizeEvent(e)
				} else if t, _ := d["type"].(string); t != "" {
					ev = traeNormalizeEvent(t)
				}
			}
			if ev == "token_usage" {
				if u, ok := d["usage"].(map[string]any); ok {
					emitDelta(map[string]any{}, nil, u)
				} else {
					emitDelta(map[string]any{}, nil, d)
				}
				return true
			}
			if ev == "done" || ev == "response_done" || ev == "stream_done" {
				if fr, _ := d["finish_reason"].(string); fr != "" {
					finish = fr
				}
				if u, ok := d["usage"].(map[string]any); ok {
					emitDelta(map[string]any{}, nil, u)
				}
				return false
			}
			if ev == "error" {
				return false
			}
			if !traeAnswerEvents[ev] {
				return true
			}
			deltaObj, _ := d["delta"].(map[string]any)
			var outDelta = map[string]any{}
			for _, rk := range []string{"reasoning_content", "reasoning"} {
				if rs, _ := d[rk].(string); rs != "" {
					outDelta["reasoning_content"] = rs
					break
				}
				if deltaObj != nil {
					if rs, _ := deltaObj[rk].(string); rs != "" {
						outDelta["reasoning_content"] = rs
						break
					}
				}
			}
			text := ""
			for _, tk := range []string{"response", "content"} {
				if s, _ := d[tk].(string); s != "" {
					text = s
					break
				}
			}
			if text == "" && deltaObj != nil {
				if s, _ := deltaObj["content"].(string); s != "" {
					text = s
				}
			}
			if text == "" {
				if s, ok := d["delta"].(string); ok {
					text = s
				}
			}
			if text != "" && !strings.HasPrefix(text, "Building prompt:") && !strings.HasPrefix(text, "Completed building prompt") {
				outDelta["content"] = text
			}
			if tcs, ok := d["tool_calls"].([]any); ok && len(tcs) > 0 {
				sawTool = true
				outDelta["tool_calls"] = tcs
			}
			if len(outDelta) > 0 {
				emitDelta(outDelta, nil, nil)
			}
			return true
		}

		for sc.Scan() {
			line := strings.TrimRight(sc.Text(), "\r")
			if line == "" {
				if !flush() {
					break
				}
				continue
			}
			if strings.HasPrefix(line, ":") {
				continue
			}
			if strings.HasPrefix(line, "event:") {
				if !flush() {
					break
				}
				curEvent = strings.TrimSpace(strings.TrimPrefix(line, "event:"))
			} else if strings.HasPrefix(line, "data:") {
				dataLines = append(dataLines, strings.TrimLeft(strings.TrimPrefix(line, "data:"), " "))
			}
		}
		_ = flush()
		if sawTool && finish == "stop" {
			finish = "tool_calls"
		}
		emitDelta(map[string]any{}, &finish, nil)
		_, _ = io.WriteString(pw, "data: [DONE]\n\n")
	}()

	return &http.Response{
		StatusCode: http.StatusOK,
		Status:     "200 OK",
		Header:     http.Header{"Content-Type": {"text/event-stream; charset=utf-8"}},
		Body:       pr,
	}
}

func buildNexoTraeCNProvider(records []nexoCNRecord) Provider {
	active := records[0]
	return Provider{
		ID:           NexoTraeCNID,
		Name:         "TRAE CN",
		Chat:         "https://nexo-cn.local/" + NexoTraeCNID + "/v1",
		ReplyHeaders: nexoCNReplyHeaders,
		Account: &Account{
			Agent: NexoTraeCNID,
			User:  active.User,
			Plan:  active.Plan,
			models: func() []catalog.Model {
				nexoTraeModelsMu.Lock()
				cached := nexoTraeModels
				nexoTraeModelsMu.Unlock()
				if len(cached) > 0 {
					return cached
				}
				return nexoTraeFallbackModels()
			},
			fetch: func(ctx context.Context) ([]catalog.Model, error) {
				return fetchNexoTraeModels(ctx, active)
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
				hint := nexoRequestHintFrom(req.Context())
				sessionID := cnNewUUID()
				if hint.SessionID != "" {
					sessionID = cnUUIDFromSeed("trae:" + hint.SessionID)
				}
				client := cnHTTPClient(180 * time.Second)

				candidates, pinned := cnPoolSelectOrder(req.Context(), NexoTraeCNID, listEnabledNexoCNRecords(NexoTraeCNID))
				if pinned && len(candidates) == 0 {
					return cnErrorResponse(http.StatusBadRequest, "TRAE CN pinned account not found: "+hint.AccountPin), nil
				}

				var lastRes *http.Response
				var lastErr error
				fallbackReason := ""
				for idx, rec := range candidates {
					var a nexoTraeAuth
					if json.Unmarshal(rec.Auth, &a) != nil || a.Token == "" {
						continue
					}
					release, inFlightNow := cnPoolAcquire(rec)
					a, err := refreshNexoTraeIfNeeded(req.Context(), a, rec.User, false)
					if err != nil {
						release()
						lastErr = err
						if idx == 0 && fallbackReason == "" {
							fallbackReason = "failover:auth_refresh"
						}
						continue
					}
					host := firstNonEmpty(a.APIHost, traeAPIHost)
					handled := false
					for _, fnName := range traeFunctions {
						reqID := cnNewUUID()
						payload, _ := json.Marshal(traeBuildChatPayload(openAIReq, fnName, sessionID, reqID))
						upReq, err := http.NewRequestWithContext(req.Context(), http.MethodPost, strings.TrimRight(host, "/")+"/api/agent/v3/llm_utils_chat", bytes.NewReader(payload))
						if err != nil {
							release()
							return nil, err
						}
						traeApplyIDEHeaders(upReq.Header, a, reqID)
						upReq.Header.Set("Accept", "text/event-stream")
						res, err := client.Do(upReq)
						if err != nil {
							lastErr = err
							continue
						}
						if res.StatusCode == http.StatusUnauthorized {
							res.Body.Close()
							next, rErr := refreshNexoTraeIfNeeded(req.Context(), a, rec.User, true)
							if rErr != nil {
								lastErr = rErr
								break
							}
							a = next
							continue
						}
						if res.StatusCode >= 400 {
							errRaw, _ := io.ReadAll(io.LimitReader(res.Body, 512<<10))
							res.Body.Close()
							lastRes = &http.Response{
								StatusCode: res.StatusCode,
								Status:     res.Status,
								Header:     res.Header.Clone(),
								Body:       io.NopCloser(bytes.NewReader(errRaw)),
							}
							if res.StatusCode == http.StatusBadRequest {
								continue // try next function
							}
							if res.StatusCode == http.StatusTooManyRequests || res.StatusCode == http.StatusForbidden || res.StatusCode == http.StatusPaymentRequired || res.StatusCode == http.StatusServiceUnavailable {
								cnPoolMarkCooldown(rec, res.StatusCode, res.Header.Get("Retry-After"))
								if idx == 0 && fallbackReason == "" {
									fallbackReason = fmt.Sprintf("failover:http_%d", res.StatusCode)
								}
							}
							break
						}
						if idx == 0 {
							fallbackReason = ""
						}
						cnPoolRememberSticky(req.Context(), NexoTraeCNID, rec)
						handled = true
						out := traeTranslateSSEToOpenAI(res.Body, model)
						if !wantStream {
							collected := cnCollectOpenAISSEToJSON(out, model)
							return cnWrapResponseWithPool(collected, release, NexoTraeCNID, rec, model, fallbackReason, inFlightNow), nil
						}
						return cnWrapResponseWithPool(out, release, NexoTraeCNID, rec, model, fallbackReason, inFlightNow), nil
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
				return cnErrorResponse(http.StatusUnauthorized, "TRAE CN has no active signed-in account"), nil
			},
		},
	}
}
