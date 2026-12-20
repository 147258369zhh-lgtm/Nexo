// Package securestore provides authenticated, atomic storage for Magpie credentials.
package nexosecure

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

var marker = []byte("NEXO-MAGPIE-AEAD-1\n")

// Store uses the RAW AES-256-GCM encoding used by Tink, with an outer format marker.
type Store struct{ aead cipher.AEAD }

func New(key []byte) (*Store, error) {
	if len(key) != 32 {
		return nil, errors.New("credential key must be 32 bytes")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	return &Store{aead: aead}, nil
}

func (s *Store) Seal(plaintext []byte) ([]byte, error) {
	nonce := make([]byte, s.aead.NonceSize())
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return nil, err
	}
	result := append(bytes.Clone(marker), nonce...)
	return s.aead.Seal(result, nonce, plaintext, nil), nil
}

func (s *Store) Open(encoded []byte) ([]byte, error) {
	if !bytes.HasPrefix(encoded, marker) {
		return nil, errors.New("credential file is not encrypted")
	}
	raw := encoded[len(marker):]
	if len(raw) < s.aead.NonceSize()+s.aead.Overhead() {
		return nil, errors.New("credential ciphertext is truncated")
	}
	return s.aead.Open(nil, raw[:s.aead.NonceSize()], raw[s.aead.NonceSize():], nil)
}

func (s *Store) ReadFile(path string) ([]byte, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	return s.Open(data)
}

// WriteFile verifies the staged ciphertext before atomically replacing the destination.
func (s *Store) WriteFile(path string, plaintext []byte) error {
	if current, err := os.ReadFile(path); err == nil {
		if _, err := s.Open(current); err != nil {
			return fmt.Errorf("refuse to replace unauthenticated credential file: %w", err)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return s.writeFile(path, plaintext)
}

func (s *Store) writeFile(path string, plaintext []byte) error {
	sealed, err := s.Seal(plaintext)
	if err != nil {
		return err
	}
	f, err := os.CreateTemp(filepath.Dir(path), ".nexo-credential-*")
	if err != nil {
		return err
	}
	name := f.Name()
	defer os.Remove(name)
	if err = f.Chmod(0600); err == nil {
		_, err = f.Write(sealed)
	}
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	staged, err := os.ReadFile(name)
	if err != nil {
		return err
	}
	decoded, err := s.Open(staged)
	if err != nil {
		return err
	}
	if !bytes.Equal(decoded, plaintext) {
		return errors.New("credential verification failed")
	}
	return os.Rename(name, path)
}

// Migrate converts an existing plaintext file after validation. An encrypted file
// must authenticate and validate, so a wrong or missing key never replaces it.
func (s *Store) Migrate(path string, validate func([]byte) error) error {
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if bytes.HasPrefix(data, marker) {
		data, err = s.Open(data)
		if err != nil {
			return fmt.Errorf("authenticate credential file: %w", err)
		}
		return validate(data)
	}
	if err := validate(data); err != nil {
		return fmt.Errorf("validate legacy credential file: %w", err)
	}
	return s.writeFile(path, data)
}

var active *Store
var protectedDir string
var hostKey []byte

// Initialize authenticates and migrates known credential generations before serving.
func Initialize(key []byte, configDir string) error {
	store, err := New(key)
	if err != nil {
		return err
	}
	entries, err := os.ReadDir(configDir)
	if errors.Is(err, os.ErrNotExist) {
		entries = nil
	} else if err != nil {
		return err
	}
	for _, entry := range entries {
		if entry.IsDir() || !credentialName(entry.Name()) {
			continue
		}
		if err := store.Migrate(filepath.Join(configDir, entry.Name()), func(data []byte) error {
			if !strings.Contains(entry.Name(), ".bad-") && !strings.Contains(entry.Name(), ".tmp") && !json.Valid(data) {
				return errors.New("invalid credential JSON")
			}
			return nil
		}); err != nil {
			return err
		}
	}
	protectedDir = filepath.Clean(configDir)
	active = store
	hostKey = bytes.Clone(key)
	return nil
}

func credentialName(name string) bool {
	for _, base := range []string{"providers.json", "logins.json", "nexo-cn-accounts.json", "plugin-auth.json", "qianfan-auth.json", "qianwen-auth.json", "stepfun-auth.json"} {
		if name == base || name == base+".bak" || strings.HasPrefix(name, base+".tmp") || strings.HasPrefix(name, base+".bad-") {
			return true
		}
	}
	return false
}

func Protected(path string) bool {
	return active != nil && filepath.Clean(filepath.Dir(path)) == protectedDir && credentialName(filepath.Base(path))
}

func Read(path string) ([]byte, error)     { return active.ReadFile(path) }
func Write(path string, data []byte) error { return active.WriteFile(path, data) }

// HostKey gives the in-process plugin host its credential key through its private RPC pipe.
func HostKey() []byte { return bytes.Clone(hostKey) }
