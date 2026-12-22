// Built inside the pinned Magpie source tree by scripts/build_embedded_magpie.py.
package provider

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/yetone/magpie/internal/catalog"
	"github.com/yetone/magpie/internal/steady"
)

const (
	NexoWorkBuddyID   = "workbuddy"
	NexoWorkBuddyAIID = "workbuddy-ai"
	NexoTraeCNID      = "trae-cn"
	NexoQoderID       = "qoder"
	NexoQoderCNID     = "qoder-cn"
	NexoQwenWorkID    = "qwenwork"
	NexoMiMoID        = "mimo-app"
	NexoZCodeID       = "zcode"
)

var nexoCNAgents = []string{
	NexoWorkBuddyID,
	NexoWorkBuddyAIID,
	NexoTraeCNID,
	NexoQoderCNID,
	NexoQoderID,
	NexoQwenWorkID,
	NexoMiMoID,
	NexoZCodeID,
}

func IsNexoCNAgent(agent string) bool {
	return slices.Contains(nexoCNAgents, strings.ToLower(strings.TrimSpace(agent)))
}

type nexoCNRecord struct {
	Agent     string          `json:"agent"`
	User      string          `json:"user"`
	UID       string          `json:"uid,omitempty"`
	Alias     string          `json:"alias,omitempty"`
	Plan      string          `json:"plan,omitempty"`
	On        bool            `json:"on"`
	Lapsed    string          `json:"lapsed,omitempty"`
	Auth      json.RawMessage `json:"auth"`
	UpdatedAt time.Time       `json:"updatedAt"`
}

// NexoCNRecordInfo enriches Login with stable UID, user alias, pin, and live pool stats.
type NexoCNRecordInfo struct {
	Agent         string `json:"agent"`
	ProviderName  string `json:"providerName"`
	User          string `json:"user"`
	UID           string `json:"uid,omitempty"`
	Alias         string `json:"alias,omitempty"`
	Pin           string `json:"pin"`
	Plan          string `json:"plan,omitempty"`
	Active        bool   `json:"active"`
	On            bool   `json:"on"`
	Lapsed        string `json:"lapsed,omitempty"`
	InFlight      int    `json:"inFlight,omitempty"`
	CooldownUntil int64  `json:"cooldownUntil,omitempty"`
}

// nexoCNReplyHeaders are forwarded by Magpie's PassedReplyHeaders from CN transports back to Nexo.
var nexoCNReplyHeaders = []string{
	"X-Nexo-Local-Error",
	"Retry-After",
	"X-Nexo-Upstream-Provider",
	"X-Nexo-Upstream-Account",
	"X-Nexo-Upstream-Uid",
	"X-Nexo-Upstream-Model",
	"X-Nexo-Route-Fallback",
	"X-Nexo-Pool-Inflight",
}

func NexoCNDisplayName(agent string) string {
	switch strings.ToLower(strings.TrimSpace(agent)) {
	case NexoWorkBuddyID:
		return "WorkBuddy 国内"
	case NexoWorkBuddyAIID:
		return "WorkBuddy 国际"
	case NexoTraeCNID:
		return "TRAE CN"
	case NexoQoderCNID:
		return "Qoder CN"
	case NexoQoderID:
		return "Qoder"
	case NexoQwenWorkID:
		return "QwenWork"
	case NexoMiMoID:
		return "小米 MiMo"
	case NexoZCodeID:
		return "ZCode · 智谱 GLM"
	case "codex":
		return "Codex"
	case ChatGPTAPIID:
		return "ChatGPT"
	case "copilot":
		return "GitHub Copilot"
	case "gemini":
		return "Gemini"
	case "antigravity":
		return "Antigravity"
	case "claude":
		return "Claude"
	default:
		if p, err := Find(agent); err == nil && strings.TrimSpace(p.Name) != "" {
			return p.Name
		}
		return agent
	}
}

func (r nexoCNRecord) displayLabel() string {
	return firstNonEmpty(strings.TrimSpace(r.Alias), strings.TrimSpace(r.User), strings.TrimSpace(r.UID), r.Agent)
}

func (r nexoCNRecord) stableKey() string {
	return r.Agent + "|" + firstNonEmpty(strings.TrimSpace(r.UID), strings.ToLower(strings.TrimSpace(r.User)))
}

func (r nexoCNRecord) pinID() string {
	return r.Agent + "/" + firstNonEmpty(strings.TrimSpace(r.UID), strings.TrimSpace(r.User))
}

var nexoCNStoreMu sync.Mutex

func nexoCNStorePath() string {
	return filepath.Join(filepath.Dir(Path()), "nexo-cn-accounts.json")
}

func readNexoCNRecordsLocked() []nexoCNRecord {
	data, err := steady.ReadFile(nexoCNStorePath())
	if err != nil {
		return nil
	}
	var records []nexoCNRecord
	if json.Unmarshal(data, &records) != nil {
		return nil
	}
	return records
}

func writeNexoCNRecordsLocked(records []nexoCNRecord) error {
	path := nexoCNStorePath()
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(records, "", "  ")
	if err != nil {
		return err
	}
	if err := steady.WriteFile(path, raw, 0o600); err != nil {
		return err
	}
	dropHeld()
	return nil
}

func listNexoCNRecords(agent string) []nexoCNRecord {
	nexoCNStoreMu.Lock()
	defer nexoCNStoreMu.Unlock()
	all := readNexoCNRecordsLocked()
	var out []nexoCNRecord
	for _, r := range all {
		if agent == "" || r.Agent == agent {
			out = append(out, r)
		}
	}
	return out
}

func listEnabledNexoCNRecords(agent string) []nexoCNRecord {
	all := listNexoCNRecords(agent)
	var out []nexoCNRecord
	for _, r := range all {
		if r.On {
			out = append(out, r)
		}
	}
	return out
}

func upsertNexoCNRecord(rec nexoCNRecord) error {
	nexoCNStoreMu.Lock()
	defer nexoCNStoreMu.Unlock()
	rec.Agent = strings.ToLower(strings.TrimSpace(rec.Agent))
	rec.User = strings.TrimSpace(rec.User)
	rec.UID = strings.TrimSpace(rec.UID)
	rec.Plan = strings.TrimSpace(rec.Plan)
	rec.UpdatedAt = time.Now().UTC()
	if rec.User == "" {
		rec.User = firstNonEmpty(rec.UID, rec.Agent)
	}
	all := readNexoCNRecordsLocked()
	replaced := false
	for i := range all {
		if all[i].Agent != rec.Agent {
			continue
		}
		sameUID := rec.UID != "" && all[i].UID == rec.UID
		sameUser := rec.UID == "" && strings.EqualFold(all[i].User, rec.User)
		if sameUID || sameUser {
			if strings.TrimSpace(rec.Alias) == "" {
				rec.Alias = all[i].Alias
			}
			all[i] = rec
			replaced = true
			break
		}
	}
	if !replaced {
		all = append(all, rec)
	}
	return writeNexoCNRecordsLocked(all)
}

func updateNexoCNAuth(agent, uid, user string, authObj any, lapsed string) {
	raw, err := json.Marshal(authObj)
	if err != nil {
		return
	}
	nexoCNStoreMu.Lock()
	defer nexoCNStoreMu.Unlock()
	all := readNexoCNRecordsLocked()
	changed := false
	for i := range all {
		if all[i].Agent != agent {
			continue
		}
		if (uid != "" && all[i].UID == uid) || (user != "" && strings.EqualFold(all[i].User, user)) {
			all[i].Auth = raw
			all[i].Lapsed = lapsed
			all[i].UpdatedAt = time.Now().UTC()
			changed = true
			break
		}
	}
	if changed {
		_ = writeNexoCNRecordsLocked(all)
	}
}

func NexoCNLogins() []Login {
	nexoCNStoreMu.Lock()
	defer nexoCNStoreMu.Unlock()
	all := readNexoCNRecordsLocked()
	activeUsed := map[string]bool{}
	out := make([]Login, 0, len(all))
	for _, r := range all {
		active := false
		if r.On && r.Lapsed == "" && !activeUsed[r.Agent] {
			active = true
			activeUsed[r.Agent] = true
		}
		out = append(out, Login{
			Agent:  r.Agent,
			User:   r.User,
			Plan:   r.Plan,
			Active: active,
			On:     r.On,
			Lapsed: r.Lapsed,
		})
	}
	return out
}

func NexoCNRecordsDetail() []NexoCNRecordInfo {
	nexoCNStoreMu.Lock()
	all := readNexoCNRecordsLocked()
	nexoCNStoreMu.Unlock()

	activeUsed := map[string]bool{}
	out := make([]NexoCNRecordInfo, 0, len(all))
	for _, r := range all {
		active := false
		if r.On && r.Lapsed == "" && !activeUsed[r.Agent] {
			active = true
			activeUsed[r.Agent] = true
		}
		inFlight, cooldownUntil := NexoCNAccountRuntimeStatus(r.Agent, r.UID, r.User)
		out = append(out, NexoCNRecordInfo{
			Agent:         r.Agent,
			ProviderName:  NexoCNDisplayName(r.Agent),
			User:          r.User,
			UID:           r.UID,
			Alias:         r.Alias,
			Pin:           r.pinID(),
			Plan:          r.Plan,
			Active:        active,
			On:            r.On,
			Lapsed:        r.Lapsed,
			InFlight:      inFlight,
			CooldownUntil: cooldownUntil,
		})
	}
	return out
}

func NexoCNSetAlias(agent, uid, user, alias string) error {
	agent = strings.ToLower(strings.TrimSpace(agent))
	uid = strings.TrimSpace(uid)
	user = strings.TrimSpace(user)
	alias = strings.TrimSpace(alias)
	if len(alias) > 48 {
		alias = alias[:48]
	}
	nexoCNStoreMu.Lock()
	defer nexoCNStoreMu.Unlock()
	all := readNexoCNRecordsLocked()
	for i := range all {
		if all[i].Agent != agent {
			continue
		}
		if (uid != "" && all[i].UID == uid) || (user != "" && strings.EqualFold(all[i].User, user)) {
			all[i].Alias = alias
			all[i].UpdatedAt = time.Now().UTC()
			return writeNexoCNRecordsLocked(all)
		}
	}
	return fmt.Errorf("account not found: %s (%s)", agent, firstNonEmpty(user, uid))
}

func NexoCNSetOn(agent, user string, on bool) error {
	agent = strings.ToLower(strings.TrimSpace(agent))
	user = strings.TrimSpace(user)
	nexoCNStoreMu.Lock()
	defer nexoCNStoreMu.Unlock()
	all := readNexoCNRecordsLocked()
	for i := range all {
		if all[i].Agent == agent && strings.EqualFold(all[i].User, user) {
			all[i].On = on
			all[i].UpdatedAt = time.Now().UTC()
			return writeNexoCNRecordsLocked(all)
		}
	}
	return fmt.Errorf("account not found: %s (%s)", agent, user)
}

func NexoCNForget(agent, user string) error {
	agent = strings.ToLower(strings.TrimSpace(agent))
	user = strings.TrimSpace(user)
	nexoCNStoreMu.Lock()
	defer nexoCNStoreMu.Unlock()
	all := readNexoCNRecordsLocked()
	kept := make([]nexoCNRecord, 0, len(all))
	found := false
	for _, r := range all {
		if r.Agent == agent && strings.EqualFold(r.User, user) {
			found = true
			continue
		}
		kept = append(kept, r)
	}
	if !found {
		return fmt.Errorf("account not found: %s (%s)", agent, user)
	}
	return writeNexoCNRecordsLocked(kept)
}

func nexoCNAccountProviders() []Provider {
	records := listEnabledNexoCNRecords("")
	if len(records) == 0 {
		return nil
	}
	byAgent := map[string][]nexoCNRecord{}
	for _, r := range records {
		byAgent[r.Agent] = append(byAgent[r.Agent], r)
	}
	var out []Provider
	for _, agent := range nexoCNAgents {
		rs := byAgent[agent]
		if len(rs) == 0 {
			continue
		}
		switch agent {
		case NexoWorkBuddyID, NexoWorkBuddyAIID:
			out = append(out, buildNexoWorkBuddyProvider(agent, rs))
		case NexoTraeCNID:
			out = append(out, buildNexoTraeCNProvider(rs))
		case NexoQoderID, NexoQoderCNID, NexoQwenWorkID:
			out = append(out, buildNexoQoderProvider(agent, rs))
		case NexoMiMoID:
			out = append(out, buildNexoMiMoProvider(rs))
		case NexoZCodeID:
			out = append(out, buildNexoZCodeProvider(rs))
		}
	}
	return out
}

// ---- Unified Sign-In Session Registry -------------------------------------

type nexoCNSignInSession struct {
	mu      sync.Mutex
	state   SignInState
	cancel  context.CancelFunc
	onPaste func(rawURL string) error
	created time.Time
}

var (
	nexoCNSignInMu sync.Mutex
	nexoCNSignIns  = map[string]*nexoCNSignInSession{}
)

func newNexoCNSignInSession(agent, url, code string, pasteCallback bool, onPaste func(string) error) (*nexoCNSignInSession, context.Context) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Minute)
	id := "cn_" + cnRandHex(12)
	s := &nexoCNSignInSession{
		state: SignInState{
			ID:            id,
			Agent:         agent,
			URL:           url,
			Code:          code,
			State:         "pending",
			PasteCallback: pasteCallback,
		},
		cancel:  cancel,
		onPaste: onPaste,
		created: time.Now(),
	}
	nexoCNSignInMu.Lock()
	cutoff := time.Now().Add(-30 * time.Minute)
	for k, existing := range nexoCNSignIns {
		if existing.created.Before(cutoff) {
			existing.cancel()
			delete(nexoCNSignIns, k)
		}
	}
	nexoCNSignIns[id] = s
	nexoCNSignInMu.Unlock()
	return s, ctx
}

func (s *nexoCNSignInSession) setDone(user, plan string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.state.State == "canceled" {
		return
	}
	s.state.State = "done"
	s.state.User = user
	s.state.Plan = plan
	s.state.Error = ""
}

func (s *nexoCNSignInSession) setFailed(err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.state.State == "canceled" || s.state.State == "done" {
		return
	}
	s.state.State = "failed"
	if err != nil {
		s.state.Error = err.Error()
	} else {
		s.state.Error = "sign-in failed"
	}
}

func (s *nexoCNSignInSession) snapshot() SignInState {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.state
}

func NexoCNStartSignIn(agent, site string) (SignInState, error) {
	agent = strings.ToLower(strings.TrimSpace(agent))
	site = strings.TrimSpace(site)
	switch agent {
	case NexoWorkBuddyID, NexoWorkBuddyAIID:
		return startNexoWorkBuddySignIn(agent)
	case NexoTraeCNID:
		return startNexoTraeCNSignIn(site)
	case NexoQoderCNID, NexoQoderID, NexoQwenWorkID:
		return startNexoQoderSignIn(agent, site)
	case NexoMiMoID:
		return startNexoMiMoSignIn()
	case NexoZCodeID:
		return startNexoZCodeSignIn(site)
	default:
		return SignInState{}, fmt.Errorf("unsupported CN agent: %s", agent)
	}
}

func NexoCNSignInStatus(id string) (SignInState, bool) {
	nexoCNSignInMu.Lock()
	s := nexoCNSignIns[id]
	nexoCNSignInMu.Unlock()
	if s == nil {
		return SignInState{}, false
	}
	return s.snapshot(), true
}

func NexoCNSubmitCallback(id, raw string) error {
	nexoCNSignInMu.Lock()
	s := nexoCNSignIns[id]
	nexoCNSignInMu.Unlock()
	if s == nil {
		return errors.New("sign-in session not found")
	}
	if s.onPaste == nil {
		return errors.New("callback paste not supported for this session")
	}
	return s.onPaste(raw)
}

func NexoCNCancelSignIn(id string) bool {
	nexoCNSignInMu.Lock()
	s := nexoCNSignIns[id]
	nexoCNSignInMu.Unlock()
	if s == nil {
		return false
	}
	s.mu.Lock()
	if s.state.State == "pending" {
		s.state.State = "canceled"
	}
	s.mu.Unlock()
	s.cancel()
	return true
}

// ---- Shared HTTP / Crypto / SSE Helpers -----------------------------------

func cnHTTPClient(timeout time.Duration) *http.Client {
	if timeout <= 0 {
		timeout = 120 * time.Second
	}
	return &http.Client{Timeout: timeout}
}

func cnNewUUID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	h := hex.EncodeToString(b[:])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:32]
}

func cnUUIDFromSeed(seed string) string {
	sum := sha256.Sum256([]byte(seed))
	sum[6] = (sum[6] & 0x0f) | 0x40
	sum[8] = (sum[8] & 0x3f) | 0x80
	h := hex.EncodeToString(sum[:16])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:32]
}

func cnRandHex(numBytes int) string {
	b := make([]byte, numBytes)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func cnErrorResponse(status int, message string, code ...string) *http.Response {
	if status < 400 {
		status = http.StatusBadGateway
	}
	errCode := any(nil)
	if len(code) > 0 && code[0] != "" {
		errCode = code[0]
	}
	raw, _ := json.Marshal(map[string]any{
		"error": map[string]any{
			"message": message,
			"type":    "api_error",
			"code":    errCode,
		},
	})
	return &http.Response{
		StatusCode: status,
		Status:     fmt.Sprintf("%d %s", status, http.StatusText(status)),
		Header:     http.Header{"Content-Type": {"application/json; charset=utf-8"}, "X-Nexo-Local-Error": {"1"}},
		Body:       io.NopCloser(bytes.NewReader(raw)),
	}
}

func cnCatalogModelsFromSpecs(specs []struct {
	ID      string
	Name    string
	Context int
	Output  int
	Efforts []string
	Images  bool
}) []catalog.Model {
	out := make([]catalog.Model, 0, len(specs))
	for _, s := range specs {
		out = append(out, catalog.Model{
			ID:      s.ID,
			Name:    s.Name,
			Efforts: slices.Clone(s.Efforts),
			Images:  s.Images,
		})
	}
	return out
}

type cnOpenAIDeltaChunk struct {
	ID      string `json:"id"`
	Object  string `json:"object"`
	Created int64  `json:"created"`
	Model   string `json:"model"`
	Choices []struct {
		Index        int            `json:"index"`
		Delta        map[string]any `json:"delta,omitempty"`
		FinishReason *string        `json:"finish_reason"`
	} `json:"choices"`
	Usage map[string]any `json:"usage,omitempty"`
}

func cnWriteSSEData(w io.Writer, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		return
	}
	_, _ = io.WriteString(w, "data: ")
	_, _ = w.Write(b)
	_, _ = io.WriteString(w, "\n\n")
}

// HTTP headers may already be on the wire. Signal failure to both SSE clients
// and in-process readers, without forwarding upstream diagnostics or secrets.
func cnInterruptStream(pw *io.PipeWriter, err error) {
	if err == nil {
		err = io.ErrUnexpectedEOF
	}
	cnWriteSSEData(pw, map[string]any{"error": map[string]any{
		"code": "stream_incomplete", "message": "Upstream stream ended without a valid completion",
	}})
	_ = pw.CloseWithError(err)
}

// cnCollectOpenAISSEToJSON converts a synthetic OpenAI SSE stream into a single non-streaming JSON body.
func cnCollectOpenAISSEToJSON(stream *http.Response, model string) *http.Response {
	defer stream.Body.Close()
	if stream.StatusCode >= 400 {
		b, _ := io.ReadAll(io.LimitReader(stream.Body, 1<<20))
		return &http.Response{
			StatusCode: stream.StatusCode,
			Status:     stream.Status,
			Header:     stream.Header.Clone(),
			Body:       io.NopCloser(bytes.NewReader(b)),
		}
	}
	var (
		id        = "chatcmpl-" + cnRandHex(12)
		created   = time.Now().Unix()
		content   strings.Builder
		reasoning strings.Builder
		finish    string
		done      bool
		usage     map[string]any
	)
	type callAccum struct {
		id   string
		name string
		args strings.Builder
	}
	calls := map[int]*callAccum{}
	var callOrder []int

	sc := bufio.NewScanner(stream.Body)
	sc.Buffer(make([]byte, 0, 64<<10), 16<<20)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if !strings.HasPrefix(line, "data:") {
			continue
		}
		payload := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
		if payload == "" {
			continue
		}
		if payload == "[DONE]" {
			done = true
			break
		}
		var chunk map[string]any
		if json.Unmarshal([]byte(payload), &chunk) != nil || chunk == nil || chunk["error"] != nil {
			return cnErrorResponse(http.StatusBadGateway, "Invalid upstream stream", "stream_incomplete")
		}
		if v, ok := chunk["id"].(string); ok && v != "" {
			id = v
		}
		if v, ok := chunk["created"].(float64); ok && v > 0 {
			created = int64(v)
		}
		if u, ok := chunk["usage"].(map[string]any); ok && len(u) > 0 {
			usage = u
		}
		choices, _ := chunk["choices"].([]any)
		for _, rawChoice := range choices {
			ch, _ := rawChoice.(map[string]any)
			if ch == nil {
				return cnErrorResponse(http.StatusBadGateway, "Invalid upstream choice", "stream_incomplete")
			}
			// Nexo requests a single answer. Do not mix in a second choice's text or finish reason.
			if idx, ok := ch["index"].(float64); ok && idx != 0 {
				continue
			}
			if fr, ok := ch["finish_reason"].(string); ok && fr != "" {
				if fr == "error" {
					return cnErrorResponse(http.StatusBadGateway, "Upstream generation failed", "stream_incomplete")
				}
				finish = fr
			}
			delta, _ := ch["delta"].(map[string]any)
			if delta == nil {
				continue
			}
			if s, ok := delta["content"].(string); ok {
				content.WriteString(s)
			}
			if s, ok := delta["reasoning_content"].(string); ok {
				reasoning.WriteString(s)
			}
			if tcs, ok := delta["tool_calls"].([]any); ok {
				for _, rawTC := range tcs {
					tc, _ := rawTC.(map[string]any)
					if tc == nil {
						continue
					}
					idx := int(0)
					if fi, ok := tc["index"].(float64); ok {
						idx = int(fi)
					}
					cur := calls[idx]
					if cur == nil {
						cur = &callAccum{}
						calls[idx] = cur
						callOrder = append(callOrder, idx)
					}
					if v, ok := tc["id"].(string); ok && v != "" {
						cur.id = v
					}
					if fn, ok := tc["function"].(map[string]any); ok {
						if n, ok := fn["name"].(string); ok && n != "" {
							cur.name += n
						}
						if a, ok := fn["arguments"].(string); ok && a != "" {
							cur.args.WriteString(a)
						}
					}
				}
			}
		}
	}

	if sc.Err() != nil || (!done && finish == "") {
		return cnErrorResponse(http.StatusBadGateway, "Incomplete upstream response", "stream_incomplete")
	}
	if finish == "" {
		finish = "stop" // Only [DONE], never an unconfirmed EOF, reaches this default.
	}
	msg := map[string]any{
		"role":    "assistant",
		"content": content.String(),
	}
	if reasoning.Len() > 0 {
		msg["reasoning_content"] = reasoning.String()
	}
	if len(callOrder) > 0 {
		slices.Sort(callOrder)
		var outCalls []map[string]any
		for _, idx := range callOrder {
			c := calls[idx]
			outCalls = append(outCalls, map[string]any{
				"id":   firstNonEmpty(c.id, "call_"+cnRandHex(8)),
				"type": "function",
				"function": map[string]any{
					"name":      c.name,
					"arguments": c.args.String(),
				},
			})
		}
		msg["tool_calls"] = outCalls
		if finish == "stop" {
			finish = "tool_calls"
		}
	}
	respObj := map[string]any{
		"id":      id,
		"object":  "chat.completion",
		"created": created,
		"model":   model,
		"choices": []map[string]any{{
			"index":         0,
			"message":       msg,
			"finish_reason": finish,
		}},
	}
	if usage != nil {
		respObj["usage"] = usage
	}
	raw, _ := json.Marshal(respObj)
	return &http.Response{
		StatusCode: http.StatusOK,
		Status:     "200 OK",
		Header:     http.Header{"Content-Type": {"application/json; charset=utf-8"}},
		Body:       io.NopCloser(bytes.NewReader(raw)),
	}
}
