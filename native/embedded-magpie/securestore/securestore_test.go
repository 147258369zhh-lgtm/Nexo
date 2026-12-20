package nexosecure

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func validJSON(data []byte) error { var v any; return json.Unmarshal(data, &v) }

func TestMigrationAndAuthentication(t *testing.T) {
	path := filepath.Join(t.TempDir(), "credentials.json")
	original := []byte(`{"token":"private"}`)
	if err := os.WriteFile(path, original, 0600); err != nil {
		t.Fatal(err)
	}
	store, err := New(bytes.Repeat([]byte{1}, 32))
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Migrate(path, validJSON); err != nil {
		t.Fatal(err)
	}
	encrypted, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(encrypted, original) || bytes.Contains(encrypted, []byte("private")) {
		t.Fatal("plaintext leaked")
	}
	if err := store.Migrate(path, validJSON); err != nil {
		t.Fatal(err)
	}
	after, _ := os.ReadFile(path)
	if !bytes.Equal(after, encrypted) {
		t.Fatal("migration is not idempotent")
	}
	got, err := store.ReadFile(path)
	if err != nil || !bytes.Equal(got, original) {
		t.Fatalf("read: %v", err)
	}
	wrong, _ := New(bytes.Repeat([]byte{2}, 32))
	if err := wrong.Migrate(path, validJSON); err == nil {
		t.Fatal("wrong key accepted")
	}
	after, _ = os.ReadFile(path)
	if !bytes.Equal(after, encrypted) {
		t.Fatal("wrong key replaced data")
	}
	encrypted[len(encrypted)-1] ^= 1
	if _, err := store.Open(encrypted); err == nil {
		t.Fatal("tampering accepted")
	}
}

func TestInvalidLegacyPreserved(t *testing.T) {
	path := filepath.Join(t.TempDir(), "credentials.json")
	original := []byte("invalid")
	if err := os.WriteFile(path, original, 0600); err != nil {
		t.Fatal(err)
	}
	store, _ := New(bytes.Repeat([]byte{1}, 32))
	if err := store.Migrate(path, validJSON); err == nil {
		t.Fatal("invalid legacy data accepted")
	}
	after, _ := os.ReadFile(path)
	if !bytes.Equal(after, original) {
		t.Fatal("legacy data changed")
	}
	if _, err := New(nil); err == nil {
		t.Fatal("missing key accepted")
	}
}

func TestDamagedBackupMigrationAndRefuseOverwrite(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "logins.json.bad-old")
	bad := []byte("broken credential token")
	if err := os.WriteFile(path, bad, 0600); err != nil {
		t.Fatal(err)
	}
	key := bytes.Repeat([]byte{3}, 32)
	if err := Initialize(key, dir); err != nil {
		t.Fatal(err)
	}
	got, err := Read(path)
	if err != nil || !bytes.Equal(got, bad) {
		t.Fatalf("backup: %v", err)
	}
	before, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	wrong, _ := New(bytes.Repeat([]byte{4}, 32))
	if err := wrong.WriteFile(path, []byte("replacement")); err == nil {
		t.Fatal("wrong key overwrote backup")
	}
	after, err := os.ReadFile(path)
	if err != nil || !bytes.Equal(after, before) {
		t.Fatal("backup changed")
	}
}

func TestAllCredentialFilesAndBackups(t *testing.T) {
	dir := t.TempDir()
	names := []string{"providers.json", "logins.json", "nexo-cn-accounts.json", "plugin-auth.json", "qianfan-auth.json", "qianwen-auth.json", "stepfun-auth.json"}
	key := bytes.Repeat([]byte{21}, 32)
	secret := []byte("{\"token\":\"fixture-secret\"}")
	for _, name := range names {
		for _, suffix := range []string{"", ".bak", ".tmp", ".bad-01"} {
			if err := os.WriteFile(filepath.Join(dir, name+suffix), secret, 0600); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := Initialize(key, dir); err != nil {
		t.Fatal(err)
	}
	for _, name := range names {
		for _, suffix := range []string{"", ".bak", ".tmp", ".bad-01"} {
			path := filepath.Join(dir, name+suffix)
			raw, err := os.ReadFile(path)
			if err != nil || !Protected(path) || bytes.Contains(raw, secret) {
				t.Fatal("unprotected", name+suffix, err)
			}
			if got, err := Read(path); err != nil || !bytes.Equal(got, secret) {
				t.Fatal("failed to read", name+suffix, err)
			}
		}
	}
	if err := Initialize(bytes.Repeat([]byte{20}, 32), dir); err == nil {
		t.Fatal("accepted wrong key")
	}
	if err := Initialize(key, dir); err != nil {
		t.Fatal(err)
	}
}
