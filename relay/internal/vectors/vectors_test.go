package vectors

import (
	"bytes"
	"crypto/ecdh"
	"encoding/json"
	"os"
	"strings"
	"testing"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

const path = "../../../testdata/vectors.json"

// TestFileIsCurrent fails when the generator and the checked-in file have drifted apart.
func TestFileIsCurrent(t *testing.T) {
	got, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(bytes.ReplaceAll(got, []byte("\r\n"), []byte("\n")), JSON()) {
		t.Fatal("testdata/vectors.json is out of date: run go run ./cmd/vectors in relay/")
	}
}

// TestVectors uses only what is in the file, the way the Kotlin tests have to.
func TestVectors(t *testing.T) {
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var f File
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	dec := func(s string) []byte {
		t.Helper()
		b, err := protocol.DecodeB64(s)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	priv := func(s string) *ecdh.PrivateKey {
		t.Helper()
		k, err := ecdh.P256().NewPrivateKey(dec(s))
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	eq := func(what, got, want string) {
		t.Helper()
		if got != want {
			t.Errorf("%s:\n got %q\nwant %q", what, got, want)
		}
	}
	familyKey, parents := dec(f.Keys.FamilyKey), priv(f.Keys.ParentsPriv)
	eq("parents public key", protocol.EncodeB64(parents.PublicKey().Bytes()), f.Keys.ParentsPub)

	for _, c := range f.Envelopes {
		e := c.Envelope
		if err := e.Validate(); err != nil {
			t.Errorf("%s: %v", c.Name, err)
		}
		h, _ := e.Header()
		s, _ := e.SignedString()
		eq(c.Name+" header", h, c.Header)
		eq(c.Name+" signed string", s, c.SignedString)
		if err := e.VerifySig(c.SignPub); err != nil {
			t.Errorf("%s: %v", c.Name, err)
		}
		pt, err := e.Open(familyKey, parents)
		if err != nil {
			t.Errorf("%s: %v", c.Name, err)
		}
		eq(c.Name+" plaintext", string(pt), c.Plaintext)

		again := e
		if e.Key == "F" {
			err = again.SealF(familyKey, dec(e.Nonce), []byte(c.Plaintext))
		} else {
			err = again.SealP(f.Keys.ParentsPub, priv(c.EphemeralPriv), dec(e.Nonce), []byte(c.Plaintext))
		}
		if err != nil || again != e {
			t.Errorf("%s: sealing again gives a different envelope (%v)", c.Name, err)
		}
	}

	z, err := priv(f.HKDF.EphemeralPriv).ECDH(parents.PublicKey())
	if err != nil {
		t.Fatal(err)
	}
	eq("z", protocol.EncodeB64(z), f.HKDF.Z)
	eq("salt", protocol.EncodeB64(append(dec(f.HKDF.EPK), dec(f.HKDF.ParentsPub)...)), f.HKDF.Salt)
	eq("info", protocol.InfoP, f.HKDF.Info)
	k, err := protocol.DeriveP(z, dec(f.HKDF.EPK), dec(f.HKDF.ParentsPub))
	if err != nil {
		t.Fatal(err)
	}
	eq("hkdf key", protocol.EncodeB64(k), f.HKDF.Key)

	for _, c := range append(f.Signatures, f.Auth) {
		if err := protocol.Verify(c.SignPub, c.Message, c.Sig); (err == nil) != c.Valid {
			t.Errorf("signature %q: valid should be %v, got %v", c.Name, c.Valid, err)
		}
	}

	held, err := f.Roster.Held.Parse()
	if err != nil {
		t.Fatal(err)
	}
	if err := protocol.Verify(f.Roster.SignPub, f.Roster.SignedString, f.Roster.Held.Sig); err != nil {
		t.Error("held roster:", err)
	}
	eq("roster body", string(dec(f.Roster.Held.Body)), f.Roster.HeldBody)
	for i, label := range []string{"Parent 1", "Parent 2", "Child 1", "Child 2"} {
		name, err := protocol.OpenName(familyKey, f.Keys.Family, held.Devices[i])
		if err != nil {
			t.Error(err)
		}
		eq("roster name", name, label)
	}
	for _, c := range f.Roster.Next {
		if _, err := protocol.VerifyNext(held, c.Roster); (err == nil) != c.Valid {
			t.Errorf("roster %q: valid should be %v, got %v", c.Name, c.Valid, err)
		}
	}
	for _, c := range f.Roster.Chains {
		held, err := c.Held.Parse()
		if err != nil {
			t.Fatal(err)
		}
		got, _, err := protocol.VerifyChain(held, c.Steps)
		if (err == nil) != c.Valid || got.Version != c.EndsAt {
			t.Errorf("chain %q: ended at version %d with %v", c.Name, got.Version, err)
		}
	}

	j := f.Join
	eq("join mac", first(protocol.JoinMAC(dec(j.JoinSecret), f.Keys.Family, j.JoinID, j.Device, j.SignPub)), j.MAC)
	eq("join message", first(protocol.JoinString(f.Keys.Family, j.JoinID, j.Device, j.SignPub)), j.Message)
	eq("name aad", first(protocol.NameAAD(f.Keys.Family, f.Name.Device)), f.Name.AAD)
	eq("name ct", first(protocol.SealName(familyKey, dec(f.Name.NameNonce), f.Keys.Family, f.Name.Device, f.Name.Plaintext)), f.Name.NameCt)

	m := f.Media
	meta := protocol.MediaMeta{Family: f.Keys.Family, Device: m.Device, SosID: m.SosID, Track: m.Track, Seq: m.Seq, StartedAt: m.StartedAt}
	eq("media aad", first(meta.AAD(priv(m.EphemeralPriv).PublicKey().Bytes())), m.AAD)
	if !strings.HasPrefix(m.SignedString, m.AAD+"\n"+m.Nonce+"\n") {
		t.Error("media signed string does not start with the additional data and nonce")
	}
	pt, err := protocol.OpenMedia(meta, dec(m.Frame), m.SignPub, parents)
	if err != nil {
		t.Error("media:", err)
	}
	eq("media plaintext", protocol.EncodeB64(pt), m.Plaintext)

	code, ok := strings.CutPrefix(f.Pairing.Code, "homeward:")
	if !ok {
		t.Error("pairing code prefix")
	}
	eq("pairing", string(dec(code)), f.Pairing.JSON)

	for _, c := range f.Negative.Open {
		if _, err := c.Envelope.Open(dec(c.FamilyKey), priv(c.ParentsPriv)); err == nil {
			t.Errorf("opened: %s", c.Name)
		}
	}
	for _, c := range f.Negative.Verify {
		if c.Envelope.VerifySig(c.SignPub) == nil {
			t.Errorf("verified: %s", c.Name)
		}
	}
	for _, c := range f.Negative.Header {
		if _, err := c.Envelope.Header(); err != protocol.ErrNewline {
			t.Errorf("header built: %s (%v)", c.Name, err)
		}
		if c.Envelope.Validate() == nil {
			t.Errorf("validated: %s", c.Name)
		}
	}
	for _, c := range f.Negative.Points {
		if _, err := protocol.DecodePoint(c.Value); err == nil {
			t.Errorf("point accepted: %s", c.Name)
		}
	}
	for _, c := range f.Negative.IDs {
		if protocol.ValidID(c.Value) {
			t.Errorf("id accepted: %s", c.Name)
		}
	}
	for _, c := range f.Negative.Media {
		bad := meta
		bad.Seq = c.Seq
		if _, err := protocol.OpenMedia(bad, dec(c.Frame), m.SignPub, parents); err == nil {
			t.Errorf("media opened: %s", c.Name)
		}
	}
	for _, c := range f.Negative.JoinMacs {
		if protocol.CheckJoinMAC(dec(j.JoinSecret), f.Keys.Family, j.JoinID, j.Device, j.SignPub, c.Value) == nil {
			t.Errorf("join mac accepted: %s", c.Name)
		}
	}
}

func first(s string, err error) string {
	if err != nil {
		return "error: " + err.Error()
	}
	return s
}
