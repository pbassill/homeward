// Package protocol implements the parts of docs/PROTOCOL.md that the relay, the simulator
// and the shared test vectors have in common: canonical strings, strict validation,
// signatures, the roster chain, and sealing.
//
// The relay itself never calls the Open functions. It has no keys to call them with.
package protocol

import (
	"bytes"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"reflect"
	"strconv"
	"strings"
)

// Limits and fixed sizes from the protocol.
const (
	Version = 1

	IDBytes      = 16
	IDChars      = 22
	PointBytes   = 65
	NonceBytes   = 12
	TagBytes     = 16
	KeyBytes     = 32
	MaxSigBytes  = 72 // the longest DER encoding of a P-256 signature
	MinSigBytes  = 8
	MaxCTBytes   = 64 << 10
	MaxTimestamp = 1<<53 - 1

	// MaxChildCTBytes is the limit for envelopes from children. Nothing they send is long.
	MaxChildCTBytes = 4 << 10
)

var b64 = base64.RawURLEncoding.Strict()

// EncodeB64 returns base64url without padding.
func EncodeB64(b []byte) string { return b64.EncodeToString(b) }

// DecodeB64 decodes base64url without padding. It is stricter than the standard library:
// line breaks, which encoding/base64 skips silently, are refused, and so are encodings
// whose unused trailing bits are not zero. Every value therefore has exactly one spelling.
func DecodeB64(s string) ([]byte, error) {
	if strings.ContainsAny(s, "\r\n") {
		return nil, errors.New("line break in base64url value")
	}
	b, err := b64.DecodeString(s)
	if err != nil {
		return nil, errors.New("invalid base64url value")
	}
	return b, nil
}

func decodeLen(name, s string, want int) ([]byte, error) {
	b, err := DecodeB64(s)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", name, err)
	}
	if len(b) != want {
		return nil, fmt.Errorf("%s: want %d bytes, got %d", name, want, len(b))
	}
	return b, nil
}

// ValidID reports whether s is 16 bytes in canonical base64url.
func ValidID(s string) bool {
	if len(s) != IDChars {
		return false
	}
	b, err := DecodeB64(s)
	return err == nil && len(b) == IDBytes
}

// IDHex converts a valid id to lower-case hex. File names use it because base64url ids that
// differ only in letter case would collide on a case-insensitive file system.
func IDHex(s string) (string, error) {
	if !ValidID(s) {
		return "", errors.New("invalid id")
	}
	b, err := DecodeB64(s)
	if err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

// ValidSlot reports whether s matches ^[a-z0-9._-]{1,64}$.
func ValidSlot(s string) bool {
	if len(s) < 1 || len(s) > 64 {
		return false
	}
	for _, c := range []byte(s) {
		switch {
		case c >= 'a' && c <= 'z', c >= '0' && c <= '9', c == '.', c == '_', c == '-':
		default:
			return false
		}
	}
	return true
}

// ParseUint parses a canonical non-negative decimal: no sign, no leading zero, no spaces.
func ParseUint(s string, max int64) (int64, error) {
	n, err := strconv.ParseInt(s, 10, 64)
	if err != nil || n < 0 || n > max || strconv.FormatInt(n, 10) != s {
		return 0, errors.New("invalid number")
	}
	return n, nil
}

// ErrNewline is returned when a field of a signed string contains a line feed.
var ErrNewline = errors.New("field contains a newline")

// Canonical joins fields with a single line feed. It refuses any field that contains one,
// because otherwise two different messages could share a signed string.
func Canonical(fields ...string) (string, error) {
	for _, f := range fields {
		if strings.Contains(f, "\n") {
			return "", ErrNewline
		}
	}
	return strings.Join(fields, "\n"), nil
}

// DecodeExact decodes one JSON object into the struct v points to.
//
// encoding/json matches member names without regard to case and lets a repeated member
// override an earlier one. The phones' parser may not, so the two ends could read the same
// bytes differently. Here names match exactly, repeats are refused, unknown members are
// ignored as the protocol requires, and nothing may follow the object.
func DecodeExact(data []byte, v any) error {
	t := reflect.TypeOf(v)
	if t == nil || t.Kind() != reflect.Pointer || t.Elem().Kind() != reflect.Struct {
		return errors.New("DecodeExact needs a pointer to a struct")
	}
	t = t.Elem()
	known := make(map[string]bool, t.NumField())
	for i := range t.NumField() {
		name, _, _ := strings.Cut(t.Field(i).Tag.Get("json"), ",")
		known[name] = true
	}

	dec := json.NewDecoder(bytes.NewReader(data))
	tok, err := dec.Token()
	if err != nil {
		return errors.New("invalid JSON")
	}
	if tok != json.Delim('{') {
		return errors.New("not a JSON object")
	}
	seen := make(map[string]bool)
	var out bytes.Buffer
	out.WriteByte('{')
	for dec.More() {
		tok, err := dec.Token()
		if err != nil {
			return errors.New("invalid JSON")
		}
		name, ok := tok.(string)
		if !ok {
			return errors.New("invalid JSON")
		}
		if seen[name] {
			return errors.New("repeated JSON member")
		}
		seen[name] = true
		var raw json.RawMessage
		if err := dec.Decode(&raw); err != nil {
			return errors.New("invalid JSON")
		}
		if !known[name] {
			continue
		}
		if out.Len() > 1 {
			out.WriteByte(',')
		}
		key, _ := json.Marshal(name)
		out.Write(key)
		out.WriteByte(':')
		out.Write(raw)
	}
	if _, err := dec.Token(); err != nil {
		return errors.New("invalid JSON")
	}
	if _, err := dec.Token(); err != io.EOF {
		return errors.New("data after the JSON object")
	}
	out.WriteByte('}')
	if err := json.Unmarshal(out.Bytes(), v); err != nil {
		return errors.New("JSON member has the wrong type")
	}
	return nil
}
