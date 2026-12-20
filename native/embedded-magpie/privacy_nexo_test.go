package main

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"testing"

	"github.com/yetone/magpie/internal/redact"
)

func TestNexoPrivacy(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("XDG_CONFIG_HOME", dir)
	t.Setenv("XDG_CACHE_HOME", dir)
	salt := base64.StdEncoding.EncodeToString([]byte(strings.Repeat("x", 32)))
	if !redact.NexoInitialize(salt) || redact.NexoInitialize("invalid") {
		t.Fatal("key validation")
	}
	const secret = "sk-proj-Nex0TestOnlyWn4rT7yQ2mLx9VbK3cZp"
	const host = "127.0.0.1:29999"
	const path = "/v1/chat/completions"
	body := []byte(fmt.Sprintf("{\"model\":\"nexo-upstream/test\",\"messages\":[{\"role\":\"user\",\"content\":\"%s\"}]}", secret))
	re := regexp.MustCompile("[{][{][A-Z_]+_[a-z0-9]{8}[}][}]")
	var original, masked, token string
	var stream bool
	endpoint := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get(privacyHeader) != "" {
			t.Error("local setting escaped")
		}
		raw, err := io.ReadAll(r.Body)
		if err != nil || r.ContentLength != int64(len(raw)) {
			t.Fatal("body length")
		}
		original = string(raw)
		if r.GetBody != nil {
			replay, err := r.GetBody()
			if err != nil {
				t.Fatal(err)
			}
			again, err := io.ReadAll(replay)
			replay.Close()
			if err != nil || string(again) != original {
				t.Fatal("replay changed")
			}
		}
		if token == "" {
			token = re.FindString(original)
		}
		if stream {
			w.Header().Set("Content-Type", "text/event-stream")
			for _, piece := range []string{token[:6], token[6:]} {
				fmt.Fprintf(w, "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":%q}}]}\n\n", piece)
				w.(http.Flusher).Flush()
			}
			fmt.Fprint(w, "data: [DONE]\n\n")
		} else {
			w.Header().Set("Content-Type", "application/json")
			arg, _ := json.Marshal(map[string]string{"api_key": token})
			_ = json.NewEncoder(w).Encode(map[string]string{"arguments": string(arg)})
		}
	})
	call := func(handler http.Handler, raw string, enabled bool) string {
		req := httptest.NewRequest("POST", "http://"+host+path, strings.NewReader(raw))
		req.Header.Set("Authorization", "Bearer test-cap")
		if enabled {
			req.Header.Set(privacyHeader, "1")
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, req)
		if w.Code != 200 {
			t.Fatalf("HTTP %d", w.Code)
		}
		return w.Body.String()
	}
	relay := privateGateway(host, "test-cap", []string{"test"}, endpoint)
	daemon := daemonGateway(host, "test-cap", endpoint)
	call(relay, string(body), false)
	if original != string(body) || token != "" {
		t.Fatal("privacy default changed")
	}
	reply := call(relay, string(body), true)
	masked = original
	if token == "" || strings.Contains(masked, secret) || !strings.Contains(reply, secret) || !json.Valid([]byte(reply)) {
		t.Fatal("tool argument round trip failed")
	}
	if !redact.NexoInitialize(salt) {
		t.Fatal("reinitialize")
	}
	stream = true
	reply = call(daemon, string(body), true)
	if original != masked || !strings.Contains(reply, secret) || strings.Contains(reply, token) || !strings.Contains(reply, "[DONE]") {
		t.Fatal("unstable prefix or SSE")
	}
	stream = false
	reply = call(daemon, strings.ReplaceAll(string(body), secret, token), true)
	if strings.Contains(reply, secret) || !strings.Contains(reply, token) {
		t.Fatal("cross-request substitution")
	}
	signed := strings.TrimSuffix(string(body), "]}") + fmt.Sprintf(",{\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"%s\",\"signature\":\"sig-unchanged\"}]}]}", secret)
	call(daemon, signed, true)
	if strings.Contains(original, secret) || strings.Count(original, token) != 2 || !strings.Contains(original, "sig-unchanged") {
		t.Fatal("signed turn not replayed")
	}
	if entries, err := os.ReadDir(dir); err != nil || len(entries) != 0 {
		t.Fatal("unexpected on-disk data")
	}
}
