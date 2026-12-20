// Compiled inside internal/redact in the pinned upstream tree.
package redact

import (
	"encoding/base64"
	"net/http"
	"strings"
)

var nexoEmbedded bool

// Called once, before gateway.New or any goroutine uses the redactor.
// SetKeyPath cannot override an installed key. No sent cache is opened.
func NexoInitialize(encoded string) bool {
	k, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil || len(k) != 32 {
		return false
	}
	mu.Lock()
	defer mu.Unlock()
	keyOf = k
	nexoEmbedded = true
	return true
}

func NexoEmbedded() bool { return nexoEmbedded }

func (o Options) nexoPut(kind, v string) string {
	p := placeholder(kind, v)
	o.nexoValues[p] = strings.Clone(v)
	return p
}

func NexoRequest(w http.ResponseWriter, body []byte) ([]byte, *Writer) {
	rw := NewWriter(w)
	rw.nexoValues = make(map[string]string)
	masked, _ := MaskJSON(body, Options{Secrets: true, nexoValues: rw.nexoValues})
	return masked, rw
}
