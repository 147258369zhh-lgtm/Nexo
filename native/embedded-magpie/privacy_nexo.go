package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"

	"github.com/yetone/magpie/internal/redact"
)

const privacyHeader = "X-Nexo-Redact-Secrets"

// This runs after capability and route checks, before provider routing or
// account rewriting. The control API and provider authentication are untouched.
func privateModelRequest(w http.ResponseWriter, r *http.Request, limit int64) (http.ResponseWriter, func(), bool) {
	if r.Header.Get(privacyHeader) != "1" {
		return w, func() {}, true
	}
	if !redact.NexoEmbedded() {
		http.Error(w, "redaction key unavailable", http.StatusServiceUnavailable)
		return nil, nil, false
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	_ = r.Body.Close()
	if err != nil || !json.Valid(body) || r.Header.Get("Content-Encoding") != "" {
		http.Error(w, "invalid private request", http.StatusBadRequest)
		return nil, nil, false
	}
	masked, rw := redact.NexoRequest(w, body)
	if !json.Valid(masked) {
		http.Error(w, "invalid masked request", http.StatusBadRequest)
		return nil, nil, false
	}
	r.ContentLength = int64(len(masked))
	r.GetBody = func() (io.ReadCloser, error) { return io.NopCloser(bytes.NewReader(masked)), nil }
	r.Body, _ = r.GetBody()
	return rw, rw.Finish, true
}
