// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package main

import (
	"bytes"
	"cmp"
	"context"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/yetone/magpie/internal/androiddns"
	"github.com/yetone/magpie/internal/appdir"
	"github.com/yetone/magpie/internal/gateway"
	"github.com/yetone/magpie/internal/nexosecure"
	"github.com/yetone/magpie/internal/provider"
	"github.com/yetone/magpie/internal/redact"
)

type daemonStartup struct {
	RedactionKey  string `json:"redactionKey"`
	Capability    string `json:"capability"`
	Proxy         string `json:"proxy,omitempty"`
	CredentialKey string `json:"credentialKey"`
}

var daemonAgents = []string{
	"codex",
	provider.ChatGPTAPIID,
	"copilot",
	"gemini",
	"antigravity",
	"claude",
}

func runDaemon() {
	if !filepath.IsAbs(os.Getenv("XDG_CONFIG_HOME")) || !filepath.IsAbs(os.Getenv("XDG_CACHE_HOME")) {
		os.Exit(2)
	}
	_ = os.Setenv("DO_NOT_TRACK", "1")
	log.SetOutput(io.Discard)
	androiddns.Install()
	appdir.UseExecutable("")
	gateway.Version = revision

	var cfg daemonStartup
	decoder := json.NewDecoder(io.LimitReader(os.Stdin, 1<<20))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&cfg) != nil || (cfg.RedactionKey != "" && !redact.NexoInitialize(cfg.RedactionKey)) {
		os.Exit(2)
	}
	cfg.RedactionKey = ""
	if len(cfg.Capability) != 64 || strings.Trim(cfg.Capability, "0123456789abcdef") != "" {
		os.Exit(2)
	}
	key, err := base64.StdEncoding.DecodeString(cfg.CredentialKey)
	if err != nil || nexosecure.Initialize(key, filepath.Dir(provider.Path())) != nil {
		os.Exit(2)
	}
	clear(key)
	cfg.CredentialKey = ""
	if cfg.Proxy != "" {
		u, err := url.Parse(cfg.Proxy)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
			os.Exit(2)
		}
		_ = os.Setenv("HTTP_PROXY", cfg.Proxy)
		_ = os.Setenv("HTTPS_PROXY", cfg.Proxy)
		_ = os.Setenv("ALL_PROXY", cfg.Proxy)
		_ = os.Setenv("NO_PROXY", "127.0.0.1,localhost,::1")
	}

	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		os.Exit(2)
	}
	addr := listener.Addr().String()
	gw := gateway.New().Handler()
	server := &http.Server{
		Handler:           daemonGateway(addr, cfg.Capability, gw),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       90 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	fmt.Fprintf(os.Stdout, "NEXO_MAGPIE_DAEMON %s %s\n", revision, addr)
	go func() {
		_, _ = io.Copy(io.Discard, os.Stdin)
		_ = server.Close()
	}()
	_ = server.Serve(listener)
}

func daemonGateway(host, capability string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != host || subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+capability)) != 1 || r.Header.Get("Origin") != "" {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		if strings.HasPrefix(r.URL.Path, "/nexo-magpie/") {
			handleDaemonControl(w, r)
			return
		}
		switch r.URL.Path {
		case "/api/hello", "/v1/models", "/models",
			"/v1/chat/completions", "/chat/completions",
			"/v1/responses", "/responses",
			"/v1/messages", "/messages",
			"/v1/messages/count_tokens",
			"/v1/magpie/quotas", "/v1/magpie/accounts", "/v1/magpie/route":
		default:
			if strings.HasPrefix(r.URL.Path, "/v1/models/") {
				break
			}
			http.NotFound(w, r)
			return
		}
		accountPin := strings.TrimSpace(cmp.Or(r.Header.Get("X-Nexo-Account"), r.Header.Get("X-Magpie-Account")))
		sessionID := strings.TrimSpace(cmp.Or(r.Header.Get("X-Magpie-Session"), r.Header.Get("X-Nexo-Conversation-Id")))
		if r.Method == http.MethodPost {
			switch r.URL.Path {
			case "/v1/chat/completions", "/chat/completions",
				"/v1/responses", "/responses",
				"/v1/messages", "/messages",
				"/v1/messages/count_tokens":
				var finish func()
				var ok bool
				w, finish, ok = privateModelRequest(w, r, 64<<20)
				if !ok {
					return
				}
				defer finish()
				if derivedPin := rewriteAccountScopedModelBody(r); derivedPin != "" && accountPin == "" {
					accountPin = derivedPin
				}
			}
		}
		clean := make(http.Header)
		for _, k := range []string{"Accept", "Content-Type", "X-Magpie-Session", "X-Magpie-Effort", "X-Magpie-Response-Model"} {
			if v := r.Header.Get(k); v != "" {
				clean.Set(k, v)
			}
		}
		if sessionID != "" && clean.Get("X-Magpie-Session") == "" {
			clean.Set("X-Magpie-Session", sessionID)
		}
		if accountPin != "" && !provider.MatchesNexoCNAccount(accountPin) {
			clean.Set("X-Magpie-Account", accountPin)
		}
		r.Header = clean
		r = r.WithContext(provider.WithNexoAttempt(r.Context()))
		if accountPin != "" || sessionID != "" {
			r = r.WithContext(provider.WithNexoRequestHint(r.Context(), accountPin, sessionID))
		}
		if r.Method == http.MethodGet && (r.URL.Path == "/v1/models" || r.URL.Path == "/models") {
			serveEnrichedModels(w, r, next)
			return
		}
		rw := &nexoRouteHeaderWriter{ResponseWriter: w, pinnedAccount: accountPin}
		next.ServeHTTP(rw, r)
	})
}

type nexoRouteHeaderWriter struct {
	http.ResponseWriter
	pinnedAccount string
	wroteHeader   bool
}

func (w *nexoRouteHeaderWriter) WriteHeader(statusCode int) {
	if !w.wroteHeader {
		w.wroteHeader = true
		h := w.Header()
		if h.Get("X-Nexo-Upstream-Provider") == "" {
			if mp := strings.TrimSpace(h.Get("X-Magpie-Provider")); mp != "" {
				h.Set("X-Nexo-Upstream-Provider", mp)
				if h.Get("X-Nexo-Upstream-Account") == "" {
					if acct := resolveDaemonUpstreamAccountLabel(mp, w.pinnedAccount); acct != "" {
						h.Set("X-Nexo-Upstream-Account", acct)
					}
				}
			}
		}
		if h.Get("X-Nexo-Upstream-Model") == "" {
			if mm := strings.TrimSpace(h.Get("X-Magpie-Model")); mm != "" {
				if _, bare, ok := strings.Cut(mm, "/"); ok && bare != "" {
					h.Set("X-Nexo-Upstream-Model", bare)
				} else {
					h.Set("X-Nexo-Upstream-Model", mm)
				}
			}
		}
	}
	w.ResponseWriter.WriteHeader(statusCode)
}

func (w *nexoRouteHeaderWriter) Write(p []byte) (int, error) {
	if !w.wroteHeader {
		w.WriteHeader(http.StatusOK)
	}
	return w.ResponseWriter.Write(p)
}

func (w *nexoRouteHeaderWriter) Flush() {
	if fl, ok := w.ResponseWriter.(http.Flusher); ok {
		fl.Flush()
	}
}

func resolveDaemonUpstreamAccountLabel(providerID, pinned string) string {
	if pinned == "" {
		return ""
	}
	pinProvider, identity, ok := strings.Cut(pinned, "/")
	if !ok || !strings.EqualFold(pinProvider, providerID) {
		return ""
	}
	for _, account := range provider.NexoCNRecordsDetail() {
		if strings.EqualFold(account.Agent, providerID) && account.Pin == pinned {
			return cmp.Or(strings.TrimSpace(account.Alias), strings.TrimSpace(account.User), strings.TrimSpace(account.UID))
		}
	}
	for _, login := range provider.Logins(providerID) {
		if login.User == identity {
			return strings.TrimSpace(login.User)
		}
	}
	return ""
}

func serveEnrichedModels(w http.ResponseWriter, r *http.Request, next http.Handler) {
	rec := httptest.NewRecorder()
	next.ServeHTTP(rec, r)
	for k, vs := range rec.Header() {
		if strings.EqualFold(k, "Content-Length") {
			continue
		}
		w.Header()[k] = slices.Clone(vs)
	}
	body := rec.Body.Bytes()
	if rec.Code != http.StatusOK {
		w.WriteHeader(rec.Code)
		_, _ = w.Write(body)
		return
	}
	var payload map[string]any
	if json.Unmarshal(body, &payload) != nil {
		w.WriteHeader(rec.Code)
		_, _ = w.Write(body)
		return
	}
	items, ok := payload["data"].([]any)
	if !ok {
		w.WriteHeader(rec.Code)
		_, _ = w.Write(body)
		return
	}
	acctIndex := buildDaemonUpstreamAccountIndex()
	payload["data"] = expandEnrichedModelItems(items, acctIndex)
	enriched, err := json.Marshal(payload)
	if err != nil {
		w.WriteHeader(rec.Code)
		_, _ = w.Write(body)
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(enriched)
}

type daemonAccountSummary struct {
	User     string `json:"user"`
	UID      string `json:"uid,omitempty"`
	Alias    string `json:"alias,omitempty"`
	Pin      string `json:"pin"`
	InFlight int    `json:"inFlight,omitempty"`
}

func expandEnrichedModelItems(items []any, acctIndex map[string][]daemonAccountSummary) []any {
	out := make([]any, 0, len(items))
	for _, raw := range items {
		m, ok := raw.(map[string]any)
		if !ok || m == nil {
			out = append(out, raw)
			continue
		}
		idStr, _ := m["id"].(string)
		ownedBy, _ := m["owned_by"].(string)
		if ownedBy == "" && strings.Contains(idStr, "/") {
			ownedBy, _, _ = strings.Cut(idStr, "/")
		}
		if ownedBy == "" {
			out = append(out, m)
			continue
		}
		displayName := provider.NexoCNDisplayName(ownedBy)
		accts := acctIndex[ownedBy]
		m["x_nexo_upstream_provider"] = ownedBy
		if len(accts) >= 2 {
			m["x_nexo_upstream_display_name"] = displayName + " · 自动并行"
		} else {
			m["x_nexo_upstream_display_name"] = displayName
		}
		if len(accts) > 0 {
			m["x_nexo_upstream_account_count"] = len(accts)
			m["x_nexo_upstream_accounts"] = accts
		}
		out = append(out, m)

		_, slug, hasSlash := strings.Cut(idStr, "/")
		if len(accts) < 2 || !hasSlash || slug == "" {
			continue
		}
		origDisplay, _ := m["display_name"].(string)
		if strings.TrimSpace(origDisplay) == "" {
			if nameStr, _ := m["name"].(string); strings.TrimSpace(nameStr) != "" {
				origDisplay = nameStr
			} else {
				origDisplay = idStr
			}
		}
		seenLabels := make(map[string]int, len(accts))
		for idx, acct := range accts {
			_, pinSuffix, hasPinSlash := strings.Cut(strings.TrimSpace(acct.Pin), "/")
			if !hasPinSlash || pinSuffix == "" {
				pinSuffix = strings.TrimSpace(cmp.Or(acct.UID, acct.User))
			}
			if pinSuffix == "" {
				continue
			}
			encodedPin := strings.ReplaceAll(pinSuffix, "/", "%2F")
			baseLabel := strings.TrimSpace(cmp.Or(acct.Alias, acct.User, acct.UID))
			if baseLabel == "" {
				baseLabel = fmt.Sprintf("账号 %d", idx+1)
			}
			seenLabels[baseLabel]++
			acctLabel := baseLabel
			if seenLabels[baseLabel] > 1 {
				acctLabel = fmt.Sprintf("%s #%d", baseLabel, seenLabels[baseLabel])
			}
			clone := make(map[string]any, len(m)+2)
			for k, v := range m {
				clone[k] = v
			}
			clone["id"] = ownedBy + "@" + encodedPin + "/" + slug
			clone["display_name"] = origDisplay
			clone["x_nexo_upstream_provider"] = ownedBy
			clone["x_nexo_upstream_display_name"] = displayName + " · " + acctLabel
			clone["x_nexo_upstream_account_pin"] = acct.Pin
			clone["x_nexo_upstream_account_count"] = 1
			clone["x_nexo_upstream_accounts"] = []daemonAccountSummary{acct}
			out = append(out, clone)
		}
	}
	return out
}

func parseAccountScopedModel(model string) (rewrittenModel, derivedPin string, ok bool) {
	prefix, slug, hasSlash := strings.Cut(strings.TrimSpace(model), "/")
	if !hasSlash || slug == "" || !strings.Contains(prefix, "@") {
		return "", "", false
	}
	agent, rawPin, hasAt := strings.Cut(prefix, "@")
	agent = strings.TrimSpace(agent)
	rawPin = strings.TrimSpace(rawPin)
	if !hasAt || agent == "" || rawPin == "" {
		return "", "", false
	}
	pinSuffix := strings.ReplaceAll(rawPin, "%2F", "/")
	return agent + "/" + slug, agent + "/" + pinSuffix, true
}

func rewriteAccountScopedModelBody(r *http.Request) string {
	if r == nil || r.Body == nil {
		return ""
	}
	raw, err := io.ReadAll(r.Body)
	_ = r.Body.Close()
	restore := func(b []byte) {
		r.Body = io.NopCloser(bytes.NewReader(b))
		r.ContentLength = int64(len(b))
		r.GetBody = func() (io.ReadCloser, error) {
			return io.NopCloser(bytes.NewReader(b)), nil
		}
	}
	if err != nil || len(raw) == 0 {
		restore(raw)
		return ""
	}
	if !bytes.Contains(raw, []byte("@")) {
		restore(raw)
		return ""
	}
	var peek struct {
		Model string `json:"model"`
	}
	if json.Unmarshal(raw, &peek) != nil {
		restore(raw)
		return ""
	}
	rewrittenModel, derivedPin, ok := parseAccountScopedModel(peek.Model)
	if !ok {
		restore(raw)
		return ""
	}
	var bodyMap map[string]json.RawMessage
	if json.Unmarshal(raw, &bodyMap) != nil || bodyMap == nil {
		restore(raw)
		return ""
	}
	encodedModel, err := json.Marshal(rewrittenModel)
	if err != nil {
		restore(raw)
		return ""
	}
	bodyMap["model"] = encodedModel
	updated, err := json.Marshal(bodyMap)
	if err != nil {
		restore(raw)
		return ""
	}
	restore(updated)
	return derivedPin
}

func buildDaemonUpstreamAccountIndex() map[string][]daemonAccountSummary {
	out := map[string][]daemonAccountSummary{}
	for _, agent := range daemonAgents {
		for _, l := range provider.Logins(agent) {
			if !l.On {
				continue
			}
			out[agent] = append(out[agent], daemonAccountSummary{
				User: l.User,
				Pin:  agent + "/" + l.User,
			})
		}
	}
	for _, c := range provider.NexoCNRecordsDetail() {
		if !c.On {
			continue
		}
		out[c.Agent] = append(out[c.Agent], daemonAccountSummary{
			User:     c.User,
			UID:      c.UID,
			Alias:    c.Alias,
			Pin:      c.Pin,
			InFlight: c.InFlight,
		})
	}
	for _, p := range provider.All() {
		if p.Account != nil || p.Off {
			continue
		}
		for _, k := range p.KeyList() {
			if !k.On {
				continue
			}
			out[p.ID] = append(out[p.ID], daemonAccountSummary{
				User: cmp.Or(k.Name, k.Masked, k.ID),
				UID:  k.ID,
				Pin:  p.ID + "/" + k.ID,
			})
		}
	}
	return out
}

// A truncated body or misspelled account field must not turn a single
// account action into a bulk operation. The Android caller sends an explicit
// empty user for a bulk operation.
func decodeCheckinAction(w http.ResponseWriter, r *http.Request, dst any) bool {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32<<10))
	dec.DisallowUnknownFields()
	return dec.Decode(dst) == nil && dec.Decode(new(any)) == io.EOF
}

func validCheckinTarget(user *string) bool {
	return user != nil && (*user == "" || strings.TrimSpace(*user) != "")
}

func handleDaemonControl(w http.ResponseWriter, r *http.Request) {
	switch {
	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/health":
		writeDaemonJSON(w, http.StatusOK, map[string]any{
			"ok":       true,
			"revision": revision,
		})

	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/accounts":
		type daemonAccountDTO struct {
			Agent           string `json:"agent"`
			ProviderName    string `json:"providerName"`
			User            string `json:"user"`
			UID             string `json:"uid,omitempty"`
			Alias           string `json:"alias,omitempty"`
			Pin             string `json:"pin"`
			Plan            string `json:"plan,omitempty"`
			Active          bool   `json:"active"`
			On              bool   `json:"on"`
			Lapsed          string `json:"lapsed,omitempty"`
			InFlight        int    `json:"inFlight,omitempty"`
			CooldownUntil   int64  `json:"cooldownUntil,omitempty"`
			SupportsCheckin bool   `json:"supportsCheckin,omitempty"`
			RoutingOrder    *int   `json:"routingOrder,omitempty"`
			RoutingSticky   bool   `json:"routingSticky,omitempty"`
			RoutingStrategy string `json:"routingStrategy,omitempty"`
		}
		provider.NexoRefreshRoutingQuotas()
		strategy := provider.NexoCNGetRoutingConfig().Strategy
		all := make([]daemonAccountDTO, 0)
		for _, agent := range daemonAgents {
			logins := provider.Logins(agent)
			pins, sticky := provider.NexoNativeRoutingOrder(agent, logins)
			orders := make(map[string]int, len(pins))
			for i, pin := range pins {
				orders[pin] = i
			}
			for _, l := range logins {
				var order *int
				if rank, ok := orders[l.Agent+"/"+l.User]; ok {
					order = &rank
				}
				all = append(all, daemonAccountDTO{
					Agent:           l.Agent,
					ProviderName:    provider.NexoCNDisplayName(l.Agent),
					User:            l.User,
					Pin:             l.Agent + "/" + l.User,
					Plan:            l.Plan,
					Active:          l.Active,
					On:              l.On,
					Lapsed:          l.Lapsed,
					RoutingOrder:    order,
					RoutingSticky:   sticky,
					RoutingStrategy: strategy,
				})
			}
		}
		orders := map[string]map[string]int{}
		sticky := map[string]bool{}
		for _, c := range provider.NexoCNRecordsDetail() {
			if _, ok := orders[c.Agent]; !ok {
				pins, enabled := provider.NexoCNRoutingOrder(c.Agent)
				orders[c.Agent] = map[string]int{}
				sticky[c.Agent] = enabled
				for i, pin := range pins {
					orders[c.Agent][pin] = i
				}
			}
			var order *int
			if rank, ok := orders[c.Agent][c.Pin]; ok {
				order = &rank
			}
			all = append(all, daemonAccountDTO{
				Agent:           c.Agent,
				ProviderName:    c.ProviderName,
				User:            c.User,
				UID:             c.UID,
				Alias:           c.Alias,
				Pin:             c.Pin,
				Plan:            c.Plan,
				Active:          c.Active,
				On:              c.On,
				Lapsed:          c.Lapsed,
				InFlight:        c.InFlight,
				CooldownUntil:   c.CooldownUntil,
				SupportsCheckin: provider.NexoAgentSupportsCheckin(c.Agent),
				RoutingOrder:    order,
				RoutingSticky:   sticky[c.Agent],
				RoutingStrategy: strategy,
			})
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{
			"accounts": all,
		})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/accounts/alias":
		var req struct {
			Agent string `json:"agent"`
			UID   string `json:"uid"`
			User  string `json:"user"`
			Alias string `json:"alias"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 32<<10)).Decode(&req) != nil || strings.TrimSpace(req.Agent) == "" || (strings.TrimSpace(req.UID) == "" && strings.TrimSpace(req.User) == "") {
			writeDaemonError(w, http.StatusBadRequest, "invalid alias payload")
			return
		}
		if !provider.IsNexoCNAgent(req.Agent) {
			writeDaemonError(w, http.StatusBadRequest, "alias is currently supported for CN multi-account providers")
			return
		}
		if err := provider.NexoCNSetAlias(req.Agent, req.UID, req.User, req.Alias); err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true})

	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/routing":
		writeDaemonJSON(w, http.StatusOK, provider.NexoCNGetRoutingConfig())

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/routing":
		var req provider.NexoCNRoutingConfig
		if json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&req) != nil {
			writeDaemonError(w, http.StatusBadRequest, "invalid routing config")
			return
		}
		if err := provider.NexoCNSetRoutingConfig(req); err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, provider.NexoCNGetRoutingConfig())

	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/quotas":
		refresh := strings.EqualFold(r.URL.Query().Get("refresh"), "1") || strings.EqualFold(r.URL.Query().Get("refresh"), "true")
		ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
		defer cancel()
		cards := provider.NexoAllQuotas(ctx, refresh)
		if cards == nil {
			cards = []provider.NexoQuotaCard{}
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{
			"quotas": cards,
		})

	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/checkin/status":
		items := provider.NexoCNCheckinStatus()
		if items == nil {
			items = []provider.NexoCheckinRecord{}
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{
			"day":      time.Now().In(time.Local).Format("2006-01-02"),
			"checkins": items,
		})

	case r.URL.Path == "/nexo-magpie/checkin/settings" && r.Method == http.MethodGet:
		settings, err := provider.NexoGetCheckinSettings()
		if err != nil {
			writeDaemonError(w, http.StatusInternalServerError, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, settings)

	case r.URL.Path == "/nexo-magpie/checkin/settings" && r.Method == http.MethodPost:
		var req struct {
			Agent   string  `json:"agent"`
			User    *string `json:"user"`
			Enabled *bool   `json:"enabled"`
		}
		if !decodeCheckinAction(w, r, &req) || !validCheckinTarget(req.User) || req.Enabled == nil {
			writeDaemonError(w, http.StatusBadRequest, "invalid check-in settings payload")
			return
		}
		settings, err := provider.NexoSetCheckinEnabled(req.Agent, *req.User, *req.Enabled)
		if err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, settings)

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/checkin/run":
		var req struct {
			Agent              string  `json:"agent"`
			User               *string `json:"user"`
			Force              bool    `json:"force"`
			IncludeGrowthTasks bool    `json:"includeGrowthTasks"`
		}
		if !decodeCheckinAction(w, r, &req) || !validCheckinTarget(req.User) {
			writeDaemonError(w, http.StatusBadRequest, "invalid check-in payload")
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
		defer cancel()
		results := provider.NexoCNRunCheckins(ctx, req.Agent, *req.User, req.Force, req.IncludeGrowthTasks)
		if results == nil {
			results = []provider.NexoCheckinRecord{}
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{
			"day":     time.Now().In(time.Local).Format("2006-01-02"),
			"results": results,
		})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/quota-action":
		var req struct {
			Provider           string  `json:"provider"`
			Action             string  `json:"action"`
			User               *string `json:"user"`
			IncludeGrowthTasks bool    `json:"includeGrowthTasks"`
		}
		if !decodeCheckinAction(w, r, &req) || !validCheckinTarget(req.User) || strings.TrimSpace(req.Provider) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid quota action payload")
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
		defer cancel()
		switch strings.ToLower(strings.TrimSpace(req.Action)) {
		case "", "checkin":
			results := provider.NexoCNRunCheckins(ctx, req.Provider, *req.User, true, req.IncludeGrowthTasks)
			writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true, "results": results})
		case "refresh":
			cards := provider.NexoAllQuotas(ctx, true)
			writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true, "quotas": cards})
		default:
			writeDaemonError(w, http.StatusBadRequest, "unsupported quota action: "+req.Action)
		}

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/signin/start":
		var req struct {
			Agent string `json:"agent"`
			Site  string `json:"site"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&req) != nil || strings.TrimSpace(req.Agent) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid sign-in request")
			return
		}
		agent := strings.TrimSpace(req.Agent)
		site := strings.TrimSpace(req.Site)
		var st provider.SignInState
		var err error
		if provider.IsNexoCNAgent(agent) {
			st, err = provider.NexoCNStartSignIn(agent, site)
		} else if site != "" {
			st, err = provider.StartSignInAt(agent, site)
		} else {
			st, err = provider.StartSignIn(agent)
		}
		if err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, st)

	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/signin/status":
		id := strings.TrimSpace(r.URL.Query().Get("id"))
		if id == "" {
			writeDaemonError(w, http.StatusBadRequest, "missing sign-in id")
			return
		}
		if st, ok := provider.NexoCNSignInStatus(id); ok {
			writeDaemonJSON(w, http.StatusOK, st)
			return
		}
		st, ok := provider.SignInStatus(id)
		if !ok {
			writeDaemonError(w, http.StatusNotFound, "sign-in session not found")
			return
		}
		writeDaemonJSON(w, http.StatusOK, st)

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/signin/callback":
		var req struct {
			ID  string `json:"id"`
			Raw string `json:"raw"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&req) != nil || strings.TrimSpace(req.ID) == "" || strings.TrimSpace(req.Raw) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid callback payload")
			return
		}
		id := strings.TrimSpace(req.ID)
		raw := strings.TrimSpace(req.Raw)
		var err error
		if _, ok := provider.NexoCNSignInStatus(id); ok {
			err = provider.NexoCNSubmitCallback(id, raw)
		} else {
			err = provider.SubmitSignInCallback(id, raw)
		}
		if err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/signin/cancel":
		var req struct {
			ID string `json:"id"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&req) != nil || strings.TrimSpace(req.ID) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid cancel payload")
			return
		}
		id := strings.TrimSpace(req.ID)
		if !provider.NexoCNCancelSignIn(id) {
			provider.CancelSignIn(id)
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/accounts/forget":
		var req struct {
			Agent string `json:"agent"`
			User  string `json:"user"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 32<<10)).Decode(&req) != nil || strings.TrimSpace(req.Agent) == "" || strings.TrimSpace(req.User) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid account payload")
			return
		}
		agent := strings.TrimSpace(req.Agent)
		user := strings.TrimSpace(req.User)
		var err error
		if provider.IsNexoCNAgent(agent) {
			err = provider.NexoCNForget(agent, user)
		} else {
			err = provider.ForgetLogin(agent, user)
		}
		if err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/accounts/toggle":
		var req struct {
			Agent string `json:"agent"`
			User  string `json:"user"`
			On    bool   `json:"on"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 32<<10)).Decode(&req) != nil || strings.TrimSpace(req.Agent) == "" || strings.TrimSpace(req.User) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid toggle payload")
			return
		}
		agent := strings.TrimSpace(req.Agent)
		user := strings.TrimSpace(req.User)
		var err error
		if provider.IsNexoCNAgent(agent) {
			err = provider.NexoCNSetOn(agent, user, req.On)
		} else {
			err = provider.SetLoginOn(agent, user, req.On)
		}
		if err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true})

	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/presets":
		type regionDTO struct {
			ID        string `json:"id"`
			Name      string `json:"name"`
			Chat      string `json:"chat,omitempty"`
			Responses string `json:"responses,omitempty"`
			Anthropic string `json:"anthropic,omitempty"`
		}
		type presetDTO struct {
			ID          string      `json:"id"`
			Name        string      `json:"name"`
			Short       string      `json:"short,omitempty"`
			Icon        string      `json:"icon,omitempty"`
			Kind        string      `json:"kind"`
			RegionGroup string      `json:"regionGroup"`
			Note        string      `json:"note,omitempty"`
			RegionLabel string      `json:"regionLabel,omitempty"`
			NoKey       bool        `json:"noKey,omitempty"`
			Website     string      `json:"website,omitempty"`
			KeysURL     string      `json:"keysUrl,omitempty"`
			Regions     []regionDTO `json:"regions,omitempty"`
		}
		allPresets := provider.Presets()
		out := make([]presetDTO, 0, len(allPresets))
		for _, pr := range allPresets {
			if pr.Kind != provider.KindVendor && pr.Kind != provider.KindRelay {
				continue
			}
			regions := make([]regionDTO, 0, len(pr.Regions))
			for _, reg := range pr.Regions {
				regions = append(regions, regionDTO{
					ID:        reg.ID,
					Name:      reg.Name,
					Chat:      reg.Chat,
					Responses: reg.Responses,
					Anthropic: reg.Anthropic,
				})
			}
			out = append(out, presetDTO{
				ID:          pr.ID,
				Name:        pr.Name,
				Short:       pr.Short,
				Icon:        pr.Icon,
				Kind:        string(pr.Kind),
				RegionGroup: daemonPresetRegionGroup(pr.ID),
				Note:        pr.Note,
				RegionLabel: pr.RegionLabel,
				NoKey:       pr.NoKey,
				Website:     pr.Website,
				KeysURL:     pr.KeysURL,
				Regions:     regions,
			})
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"presets": out})

	case r.Method == http.MethodGet && r.URL.Path == "/nexo-magpie/providers":
		type providerDTO struct {
			ID         string `json:"id"`
			Name       string `json:"name"`
			Preset     string `json:"preset,omitempty"`
			Region     string `json:"region,omitempty"`
			Enabled    bool   `json:"enabled"`
			KeyCount   int    `json:"keyCount"`
			KeyPreview string `json:"keyPreview,omitempty"`
			Chat       string `json:"chat,omitempty"`
			Responses  string `json:"responses,omitempty"`
			Anthropic  string `json:"anthropic,omitempty"`
		}
		all := provider.All()
		out := make([]providerDTO, 0, len(all))
		for _, p := range all {
			if p.Account != nil {
				continue
			}
			keys := p.KeyList()
			preview := ""
			if len(keys) > 0 {
				preview = keys[0].Masked
			}
			out = append(out, providerDTO{
				ID:         p.ID,
				Name:       p.Name,
				Preset:     p.Preset,
				Region:     p.KeyPlan,
				Enabled:    !p.Off,
				KeyCount:   len(keys),
				KeyPreview: preview,
				Chat:       p.Chat,
				Responses:  p.Responses,
				Anthropic:  p.Anthropic,
			})
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"providers": out})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/providers/add":
		var req struct {
			Preset  string   `json:"preset"`
			Region  string   `json:"region"`
			Name    string   `json:"name"`
			APIKey  string   `json:"apiKey"`
			APIKeys []string `json:"apiKeys"`
			BaseURL string   `json:"baseUrl"`
			BaseAPI string   `json:"baseApi"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 128<<10)).Decode(&req) != nil {
			writeDaemonError(w, http.StatusBadRequest, "invalid provider payload")
			return
		}
		presetID := strings.TrimSpace(req.Preset)
		regionID := strings.TrimSpace(req.Region)
		customName := strings.TrimSpace(req.Name)
		baseURL := strings.TrimRight(strings.TrimSpace(req.BaseURL), "/")
		var p provider.Provider
		var err error
		if presetID == "" || presetID == "custom" {
			if baseURL == "" {
				writeDaemonError(w, http.StatusBadRequest, "custom provider requires baseUrl")
				return
			}
			if customName == "" {
				customName = "Custom Provider"
			}
			p = provider.Provider{Name: customName}
			switch strings.ToLower(strings.TrimSpace(req.BaseAPI)) {
			case "anthropic":
				p.Anthropic = baseURL
				p.BaseAPI = "anthropic"
			case "responses":
				p.Responses = baseURL
				p.BaseAPI = "responses"
			default:
				p.Chat = baseURL
				p.BaseAPI = "chat"
			}
		} else {
			p, err = provider.FromPreset(presetID)
			if err != nil {
				writeDaemonError(w, http.StatusBadRequest, err.Error())
				return
			}
			if pr := provider.Preset(presetID); pr != nil && regionID != "" {
				resolvedRegion := provider.RegionID(presetID, regionID)
				for _, reg := range pr.Regions {
					if reg.ID == resolvedRegion || reg.ID == regionID {
						p.Chat = reg.Chat
						p.Responses = reg.Responses
						p.Anthropic = reg.Anthropic
						p.Decide = cmp.Or(reg.Decide, p.Decide)
						p.Catalog = cmp.Or(reg.Catalog, p.Catalog)
						p.KeysURL = cmp.Or(reg.KeysURL, p.KeysURL)
						p.Website = cmp.Or(reg.Website, p.Website)
						p.KeyPlan = reg.ID
						if len(reg.Models) > 0 {
							p.Models = slices.Clone(reg.Models)
						}
						break
					}
				}
			} else if pr := provider.Preset(presetID); pr != nil && len(pr.Models) > 0 {
				p.Models = slices.Clone(pr.Models)
			}
			if customName != "" {
				p.Name = customName
			}
			if baseURL != "" {
				p.Chat = baseURL
			}
		}
		keys := splitDaemonKeys(req.APIKey, req.APIKeys)
		if len(keys) == 0 {
			pr := provider.Preset(presetID)
			if pr == nil || !pr.NoKey {
				writeDaemonError(w, http.StatusBadRequest, "at least one API key is required")
				return
			}
		} else {
			p.Key = keys[0]
			for _, extra := range keys[1:] {
				p.Keys = append(p.Keys, provider.KeyAccount{
					Key:  extra,
					Plan: p.KeyPlan,
				})
			}
		}
		savedID, err := provider.Add(p)
		if err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true, "id": savedID})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/providers/toggle":
		var req struct {
			ID string `json:"id"`
			On bool   `json:"on"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 32<<10)).Decode(&req) != nil || strings.TrimSpace(req.ID) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid provider toggle payload")
			return
		}
		p, err := provider.Find(strings.TrimSpace(req.ID))
		if err != nil {
			writeDaemonError(w, http.StatusNotFound, err.Error())
			return
		}
		p.Off = !req.On
		if err := provider.Save(*p); err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true})

	case r.Method == http.MethodPost && r.URL.Path == "/nexo-magpie/providers/remove":
		var req struct {
			ID string `json:"id"`
		}
		if json.NewDecoder(io.LimitReader(r.Body, 32<<10)).Decode(&req) != nil || strings.TrimSpace(req.ID) == "" {
			writeDaemonError(w, http.StatusBadRequest, "invalid provider remove payload")
			return
		}
		if err := provider.Delete(strings.TrimSpace(req.ID)); err != nil {
			writeDaemonError(w, http.StatusBadRequest, err.Error())
			return
		}
		writeDaemonJSON(w, http.StatusOK, map[string]any{"ok": true})

	default:
		http.NotFound(w, r)
	}
}

func daemonPresetRegionGroup(id string) string {
	switch id {
	case "deepseek", "moonshot-cn", "kimi-code-cn", "zhipu", "minimax-cn",
		"stepfun-cn", "xiaomi", "longcat", "teleai", "baidu-qianfan", "tencent-cloud",
		"huaweicloud", "volcengine", "volcengine-decision", "qwen-cn", "qwen-token-plan",
		"bailian-token-plan", "bailian-decision", "siliconflow", "modelscope", "302ai",
		"aihubmix", "cherryin", "yylx", "pipellm":
		return "cn"
	default:
		return "global"
	}
}

func splitDaemonKeys(raw string, extra []string) []string {
	seen := make(map[string]bool)
	var out []string
	add := func(s string) {
		trimmed := strings.TrimSpace(strings.Trim(s, `"'`))
		if trimmed == "" || seen[trimmed] {
			return
		}
		seen[trimmed] = true
		out = append(out, trimmed)
	}
	for _, item := range extra {
		add(item)
	}
	replacer := strings.NewReplacer("\r\n", "\n", ",", "\n", ";", "\n")
	for _, line := range strings.Split(replacer.Replace(raw), "\n") {
		add(line)
	}
	return out
}

func writeDaemonJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func writeDaemonError(w http.ResponseWriter, status int, msg string) {
	writeDaemonJSON(w, status, map[string]any{"error": msg})
}
