// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package main

import (
	"bytes"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/yetone/magpie/internal/appdir"
	"github.com/yetone/magpie/internal/gateway"
	"github.com/yetone/magpie/internal/provider"
	"github.com/yetone/magpie/internal/redact"
)

const revision = "v0.1.6903"

type startup struct {
	RedactionKey string   `json:"redactionKey"`
	Capability   string   `json:"capability"`
	Base         string   `json:"base"`
	Key          string   `json:"key"`
	Models       []string `json:"models"`
	IPs          []string `json:"ips"`
}

func (cfg startup) upstream() (provider.Provider, error) {
	u, err := url.Parse(cfg.Base)
	if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || u.Opaque != "" || u.ForceQuery || (u.Port() != "" && u.Port() != "443") || len(cfg.Base) > 2048 {
		return provider.Provider{}, errors.New("invalid HTTPS upstream")
	}
	if len(cfg.Capability) != 64 || strings.Trim(cfg.Capability, "0123456789abcdef") != "" || len(cfg.Key) == 0 || len(cfg.Key) > 8192 || strings.ContainsAny(cfg.Key, "\r\n\x00") || len(cfg.Models) == 0 || len(cfg.Models) > 2048 {
		return provider.Provider{}, errors.New("invalid startup configuration")
	}
	for _, id := range cfg.Models {
		if id == "" || len(id) > 256 || strings.TrimSpace(id) != id || strings.ContainsAny(id, "\r\n\x00") {
			return provider.Provider{}, errors.New("invalid model identifier")
		}
	}
	return provider.Provider{ID: "nexo-upstream", Name: "Nexo upstream", Key: cfg.Key, Chat: strings.TrimRight(cfg.Base, "/"), Models: cfg.Models}, nil
}

// Loopback is not private on Android. Authenticate every request, and never
// expose the upstream desktop UI, OAuth endpoints, plugins, or admin surface.
func privateGateway(host, capability string, ids []string, next http.Handler) http.Handler {
	models := make(map[string]bool, len(ids))
	for _, id := range ids {
		models["nexo-upstream/"+id] = true
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != host || subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+capability)) != 1 || r.Header.Get("Origin") != "" {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		if r.URL.RawQuery != "" || r.URL.RawPath != "" {
			http.NotFound(w, r)
			return
		}
		switch {
		case r.Method == "GET" && (r.URL.Path == "/api/hello" || r.URL.Path == "/v1/models"):
		case r.Method == "POST" && r.URL.Path == "/v1/chat/completions":
			const max = 16 << 20
			body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, max))
			if err != nil {
				http.Error(w, "invalid body", http.StatusBadRequest)
				return
			}
			if !models[requestModel(body)] || !safeChatContent(body) {
				http.Error(w, "model unavailable", http.StatusBadRequest)
				return
			}
			r.Body = io.NopCloser(bytes.NewReader(body))
			var finish func()
			var ok bool
			w, finish, ok = privateModelRequest(w, r, max)
			if !ok {
				return
			}
			defer finish()
		default:
			http.NotFound(w, r)
			return
		}
		clean := make(http.Header)
		for _, k := range []string{"Accept", "Content-Type"} {
			if v := r.Header.Get(k); v != "" {
				clean.Set(k, v)
			}
		}
		r.Header = clean
		next.ServeHTTP(w, r)
	})
}

// Keep URL inputs from invoking Magpie's external image fetcher. Nexo sends
// user-authorized images as data, and exposes only its own function tools.
func safeChatContent(body []byte) bool {
	var req struct {
		Messages []struct{ Content json.RawMessage }
		Tools    []struct{ Type string }
	}
	if json.Unmarshal(body, &req) != nil {
		return false
	}
	for _, tool := range req.Tools {
		if tool.Type != "function" {
			return false
		}
	}
	for _, msg := range req.Messages {
		raw := bytes.TrimSpace(msg.Content)
		if len(raw) == 0 || raw[0] != '[' {
			continue
		}
		var parts []struct {
			Type     string
			ImageURL struct{ URL string } `json:"image_url"`
		}
		if json.Unmarshal(raw, &parts) != nil {
			return false
		}
		for _, part := range parts {
			switch part.Type {
			case "text":
			case "image_url":
				if !strings.HasPrefix(part.ImageURL.URL, "data:image/") {
					return false
				}
			default:
				return false
			}
		}
	}
	return true
}

// Reject duplicate top-level fields and model casing aliases. The gateway
// and Go's standard JSON decoder must not disagree about the model pin.
func requestModel(body []byte) string {
	decoder := json.NewDecoder(bytes.NewReader(body))
	token, err := decoder.Token()
	if err != nil || token != json.Delim('{') {
		return ""
	}
	var model string
	seen := make(map[string]bool)
	for decoder.More() {
		key, err := decoder.Token()
		name, ok := key.(string)
		if err != nil || !ok || seen[name] || len(seen) >= 256 || name != "model" && strings.EqualFold(name, "model") {
			return ""
		}
		seen[name] = true
		var value json.RawMessage
		if decoder.Decode(&value) != nil {
			return ""
		}
		if name == "model" && json.Unmarshal(value, &model) != nil {
			return ""
		}
	}
	if token, err = decoder.Token(); err != nil || token != json.Delim('}') {
		return ""
	}
	if _, err := decoder.Token(); err != io.EOF {
		return ""
	}
	return model
}

func main() {
	if os.Getenv("NEXO_MAGPIE_DAEMON") == "1" {
		runDaemon()
		return
	}
	// No update, telemetry, desktop key discovery, or plugin host. HOME and
	// XDG_CONFIG_HOME are set by the Android owner to app-private directories.
	if os.Getenv("NEXO_EMBEDDED_MAGPIE") != "1" || !filepath.IsAbs(os.Getenv("XDG_CONFIG_HOME")) ||
		!filepath.IsAbs(os.Getenv("XDG_CACHE_HOME")) {
		os.Exit(2)
	}
	_ = os.Setenv("DO_NOT_TRACK", "1")
	log.SetOutput(io.Discard) // Upstream diagnostics may include excerpts from provider failures.
	appdir.UseExecutable("")  // Never inspect the executable directory for desktop portable state.
	gateway.Version = revision
	var cfg startup
	// The parent sends one startup object over an anonymous pipe, not argv,
	// environment, or a plaintext file. EOF after the object terminates us.
	decoder := json.NewDecoder(io.LimitReader(os.Stdin, 1<<20))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&cfg) != nil || (cfg.RedactionKey != "" && !redact.NexoInitialize(cfg.RedactionKey)) {
		os.Exit(2)
	}
	cfg.RedactionKey = ""
	p, err := cfg.upstream()
	if err != nil {
		os.Exit(2)
	}
	provider.SetNexoEmbeddedProvider(p)
	target, _ := url.Parse(p.Chat)
	if len(cfg.IPs) == 0 || len(cfg.IPs) > 32 {
		os.Exit(2)
	}
	gateway.SetNexoEmbeddedUpstream(target, cfg.IPs)
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		os.Exit(2)
	}
	addr := listener.Addr().String()
	server := &http.Server{Handler: privateGateway(addr, cfg.Capability, p.Models, gateway.New().Handler()), ReadHeaderTimeout: 5 * time.Second, IdleTimeout: 45 * time.Second, MaxHeaderBytes: 32 << 10}
	fmt.Fprintf(os.Stdout, "NEXO_MAGPIE %s %s\n", revision, addr)
	go func() { _, _ = io.Copy(io.Discard, os.Stdin); _ = server.Close() }()
	_ = server.Serve(listener)
}
