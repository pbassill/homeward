package protocol

import (
	"bytes"
	"encoding/json"
	"strings"
	"testing"
)

func TestDecodeB64IsStrict(t *testing.T) {
	for _, s := range []string{"AAA=", "AA\nAA", "AAAA\n", "AA\r\nAA", "AB", "A", "+/AA", " AAAA"} {
		if _, err := DecodeB64(s); err == nil {
			t.Errorf("accepted %q", s)
		}
	}
	if b, err := DecodeB64("_-8"); err != nil || !bytes.Equal(b, []byte{0xff, 0xef}) {
		t.Errorf("%x %v", b, err)
	}
}

func TestValidID(t *testing.T) {
	for range 100 {
		if id := NewID(); !ValidID(id) || len(id) != IDChars {
			t.Fatalf("own id refused: %q", id)
		}
	}
	for _, s := range []string{"", "all", strings.Repeat("A", 21), strings.Repeat("A", 23),
		strings.Repeat(".", 22), "../" + strings.Repeat("A", 19), strings.Repeat("A", 21) + "B", strings.Repeat("A", 21) + "\n"} {
		if ValidID(s) {
			t.Errorf("accepted %q", s)
		}
	}
}

func TestValidSlot(t *testing.T) {
	for s, want := range map[string]bool{"policy": true, "a.b_c-9": true, strings.Repeat("a", 64): true,
		strings.Repeat("a", 65): false, "": false, "Policy": false, "a/b": false, "a\n": false, "é": false} {
		if ValidSlot(s) != want {
			t.Errorf("%q: want %v", s, want)
		}
	}
}

func TestParseUint(t *testing.T) {
	for _, s := range []string{"", "-1", "+1", "01", " 1", "1 ", "1.0", "1e3", "101", "99999999999999999999", "0x1"} {
		if _, err := ParseUint(s, 100); err == nil {
			t.Errorf("accepted %q", s)
		}
	}
	if n, err := ParseUint("100", 100); n != 100 || err != nil {
		t.Error(n, err)
	}
}

func TestCanonicalRefusesNewline(t *testing.T) {
	if _, err := Canonical("a", "b\nc"); err != ErrNewline {
		t.Error(err)
	}
	if s, err := Canonical("a", "", "b"); err != nil || s != "a\n\nb" {
		t.Errorf("%q %v", s, err)
	}
}

func TestDecodeExact(t *testing.T) {
	type thing struct {
		Role string `json:"role"`
		N    int64  `json:"n"`
	}
	var v thing
	if err := DecodeExact([]byte(`{"role":"child","Role":"parent","ROLE":1,"extra":{"a":[1]},"n":7}`), &v); err != nil || v != (thing{"child", 7}) {
		t.Errorf("%+v %v", v, err)
	}
	for _, s := range []string{``, `[]`, `null`, `{`, `{"n":1`, `{"n":1}}`, `{"n":1} {"n":2}`, `{"n":1,"n":2}`,
		`{"n":1.5}`, `{"n":1e2}`, `{"n":"1"}`, `{"x":1,"x":2}`, `{"n":1,}`} {
		if err := DecodeExact([]byte(s), &thing{}); err == nil {
			t.Errorf("accepted %s", s)
		}
	}
}

func testEnvelope(t *testing.T) (*Envelope, []byte) {
	t.Helper()
	key := RandomBytes(32)
	e := &Envelope{V: 1, ID: NewID(), Family: NewID(), From: NewID(), To: ToAll, Retain: RetainQueue, TS: 1}
	if err := e.SealF(key, RandomBytes(12), []byte("x")); err != nil {
		t.Fatal(err)
	}
	k, err := NewSigningKey()
	if err != nil {
		t.Fatal(err)
	}
	if err := e.SignWith(k); err != nil {
		t.Fatal(err)
	}
	if err := e.Validate(); err != nil {
		t.Fatal(err)
	}
	return e, key
}

func TestEnvelopeValidate(t *testing.T) {
	good, _ := testEnvelope(t)
	for name, change := range map[string]func(e *Envelope){
		"version":       func(e *Envelope) { e.V = 2 },
		"id":            func(e *Envelope) { e.ID = "x" },
		"family":        func(e *Envelope) { e.Family = "" },
		"from":          func(e *Envelope) { e.From += "\n" },
		"to":            func(e *Envelope) { e.To = "everyone" },
		"retain":        func(e *Envelope) { e.Retain = "for ever" },
		"slot":          func(e *Envelope) { e.Retain = "latest:" },
		"slot path":     func(e *Envelope) { e.Retain = "latest:../x" },
		"ts":            func(e *Envelope) { e.TS = -1 },
		"ts too big":    func(e *Envelope) { e.TS = 1 << 53 },
		"key":           func(e *Envelope) { e.Key = "X" },
		"epk with F":    func(e *Envelope) { e.EPK = "AAAA" },
		"P without epk": func(e *Envelope) { e.Key = KeyP },
		"nonce":         func(e *Envelope) { e.Nonce = e.Nonce[:8] },
		"no tag":        func(e *Envelope) { e.CT = "AAAA" },
		"ct too long":   func(e *Envelope) { e.CT = EncodeB64(make([]byte, MaxCTBytes+1)) },
		"sig":           func(e *Envelope) { e.Sig = "" },
		"sig newline":   func(e *Envelope) { e.Sig = e.Sig[:4] + "\n" + e.Sig[4:] },
	} {
		e := *good
		change(&e)
		if e.Validate() == nil {
			t.Errorf("accepted bad %s", name)
		}
	}
	e := *good
	e.CT = EncodeB64(make([]byte, MaxCTBytes))
	if err := e.Validate(); err != nil {
		t.Errorf("64 KiB ciphertext refused: %v", err)
	}
}

func TestCheckSend(t *testing.T) {
	dev := NewID()
	for _, c := range []struct {
		role, to, key string
		ok            bool
	}{
		{"parent", "all", "F", true}, {"parent", "children", "F", true}, {"parent", dev, "F", true},
		{"parent", "parents", "F", true}, {"parent", "parents", "P", true},
		{"parent", "all", "P", false}, {"parent", dev, "P", false},
		{"child", "parents", "P", true}, {"child", "parents", "F", false}, {"child", "all", "P", false},
		{"child", "children", "P", false}, {"child", dev, "P", false}, {"", "parents", "P", false},
	} {
		if err := CheckSend(c.role, &Envelope{To: c.to, Key: c.key}); (err == nil) != c.ok {
			t.Errorf("%s to %s with %s: %v", c.role, c.to, c.key, err)
		}
	}
}

func TestRosterLimits(t *testing.T) {
	fam := NewID()
	device := func(role string) Device {
		k, err := NewSigningKey()
		if err != nil {
			t.Fatal(err)
		}
		return Device{ID: NewID(), Role: role, SignPub: SignPub(k), NameNonce: EncodeB64(make([]byte, 12)), NameCt: EncodeB64(make([]byte, 20))}
	}
	r := Roster{V: 1, Family: fam, Version: 1}
	for range MaxDevices {
		r.Devices = append(r.Devices, device(RoleParent))
	}
	if err := r.Validate(); err != nil {
		t.Fatal(err)
	}
	more := r
	more.Devices = append(append([]Device{}, r.Devices...), device(RoleChild))
	if more.Validate() == nil {
		t.Error("17 devices accepted")
	}
	dup := r
	dup.Devices = append([]Device{}, r.Devices...)
	dup.Devices[1].SignPub = dup.Devices[0].SignPub
	if dup.Validate() == nil {
		t.Error("shared key accepted")
	}
	none := r
	none.Devices = nil
	if none.Validate() == nil {
		t.Error("empty roster accepted")
	}
	// A member that differs only in case must not change a role.
	b, _ := json.Marshal(Roster{V: 1, Family: fam, Version: 1, Devices: []Device{r.Devices[0], device(RoleChild)}})
	s := SignedRoster{Body: EncodeB64([]byte(strings.Replace(string(b), `"role":"child"`, `"role":"child","Role":"parent"`, 1)))}
	got, err := s.Parse()
	if err != nil || got.Devices[1].Role != RoleChild {
		t.Errorf("%+v %v", got, err)
	}
}
