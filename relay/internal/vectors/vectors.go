// Package vectors builds testdata/vectors.json, the file that the Go and Kotlin
// implementations both test against.
//
// Every key below is fixed, published, and worthless. They exist only to make the vectors
// reproducible.
package vectors

import (
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"encoding/json"
	"strings"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

// File is the whole document.
type File struct {
	Note       string          `json:"note"`
	Version    int             `json:"version"`
	Keys       Keys            `json:"keys"`
	Envelopes  []EnvelopeCase  `json:"envelopes"`
	HKDF       HKDFCase        `json:"hkdf"`
	Signatures []SignatureCase `json:"signatures"`
	Auth       SignatureCase   `json:"auth"`
	Roster     RosterCase      `json:"roster"`
	Join       JoinCase        `json:"join"`
	Name       NameCase        `json:"name"`
	Media      MediaCase       `json:"media"`
	Pairing    PairingCase     `json:"pairing"`
	Negative   Negative        `json:"negative"`
}

// Keys holds the test-only keys. Private keys are 32-byte scalars.
type Keys struct {
	Note        string      `json:"note"`
	Family      string      `json:"family"`
	FamilyKey   string      `json:"familyKey"`
	ParentsPriv string      `json:"parentsPriv"`
	ParentsPub  string      `json:"parentsPub"`
	Devices     []DeviceKey `json:"devices"`
}

// DeviceKey is one phone's identity.
type DeviceKey struct {
	Label    string `json:"label"`
	ID       string `json:"id"`
	Role     string `json:"role"`
	SignPriv string `json:"signPriv"`
	SignPub  string `json:"signPub"`
}

// EnvelopeCase seals plaintext with fixed inputs. Ciphertext must match exactly. Signatures
// need only verify, because Android signs with a random nonce.
type EnvelopeCase struct {
	Name          string            `json:"name"`
	EphemeralPriv string            `json:"ephemeralPriv"`
	Plaintext     string            `json:"plaintext"`
	Header        string            `json:"header"`
	SignedString  string            `json:"signedString"`
	SignPub       string            `json:"signPub"`
	Envelope      protocol.Envelope `json:"envelope"`
}

// HKDFCase shows every step of section 3.2 for the first envelope sealed with P.
type HKDFCase struct {
	EphemeralPriv string `json:"ephemeralPriv"`
	EPK           string `json:"epk"`
	ParentsPub    string `json:"parentsPub"`
	Z             string `json:"z"`
	Salt          string `json:"salt"`
	Info          string `json:"info"`
	Key           string `json:"key"`
}

// SignatureCase is a message and whether sig verifies for it.
type SignatureCase struct {
	Name    string `json:"name"`
	SignPub string `json:"signPub"`
	Message string `json:"message"`
	Sig     string `json:"sig"`
	Valid   bool   `json:"valid"`
}

// RosterCase is a held roster and candidates to follow it.
type RosterCase struct {
	Held         protocol.SignedRoster `json:"held"`
	HeldBody     string                `json:"heldBody"`
	SignedString string                `json:"signedString"`
	SignPub      string                `json:"signPub"`
	Next         []RosterNext          `json:"next"`
	Chains       []RosterChain         `json:"chains"`
}

// RosterNext is a candidate successor to the held roster.
type RosterNext struct {
	Name   string                `json:"name"`
	Roster protocol.SignedRoster `json:"roster"`
	Valid  bool                  `json:"valid"`
}

// RosterChain is a held roster and the steps a relay offers to follow it. The phone takes them in
// order and stops at the first one it must refuse. It then holds version endsAt.
type RosterChain struct {
	Name   string                  `json:"name"`
	Held   protocol.SignedRoster   `json:"held"`
	Steps  []protocol.SignedRoster `json:"steps"`
	Valid  bool                    `json:"valid"` // whether every step passes
	EndsAt int64                   `json:"endsAt"`
}

// JoinCase is the join MAC.
type JoinCase struct {
	JoinSecret string `json:"joinSecret"`
	JoinID     string `json:"joinId"`
	Device     string `json:"device"`
	SignPub    string `json:"signPub"`
	Message    string `json:"message"`
	MAC        string `json:"mac"`
}

// NameCase is a sealed display name.
type NameCase struct {
	Device    string `json:"device"`
	Plaintext string `json:"plaintext"`
	AAD       string `json:"aad"`
	NameNonce string `json:"nameNonce"`
	NameCt    string `json:"nameCt"`
}

// MediaCase is a complete media segment.
type MediaCase struct {
	Device        string `json:"device"`
	SosID         string `json:"sosId"`
	Track         string `json:"track"`
	Seq           int64  `json:"seq"`
	StartedAt     int64  `json:"startedAt"`
	EphemeralPriv string `json:"ephemeralPriv"`
	Nonce         string `json:"nonce"`
	Plaintext     string `json:"plaintext"`
	AAD           string `json:"aad"`
	SignedString  string `json:"signedString"`
	SignPub       string `json:"signPub"`
	Frame         string `json:"frame"`
}

// PairingCase is a pairing code and the JSON inside it.
type PairingCase struct {
	Code string `json:"code"`
	JSON string `json:"json"`
}

// Negative holds inputs that must be refused.
type Negative struct {
	// Open: the envelope must not open with familyKey and parentsPriv given here.
	Open []NegativeOpen `json:"open"`
	// Verify: the envelope's signature must not verify with signPub.
	Verify []NegativeVerify `json:"verify"`
	// Header: building the header string must fail because a field contains a newline.
	Header []NegativeHeader `json:"header"`
	// Points: not acceptable as epk, signPub or parentsPub.
	Points []NegativeText `json:"points"`
	// IDs: not acceptable as an id.
	IDs []NegativeText `json:"ids"`
	// Media: the frame must not open as the segment described by the media case, except for
	// the sequence number, which is given here.
	Media []NegativeMedia `json:"media"`
	// JoinMacs: must not match the join case.
	JoinMacs []NegativeText `json:"joinMacs"`
}

// NegativeOpen is an envelope that must not decrypt.
type NegativeOpen struct {
	Name        string            `json:"name"`
	FamilyKey   string            `json:"familyKey"`
	ParentsPriv string            `json:"parentsPriv"`
	Envelope    protocol.Envelope `json:"envelope"`
}

// NegativeVerify is an envelope whose signature must not verify.
type NegativeVerify struct {
	Name     string            `json:"name"`
	SignPub  string            `json:"signPub"`
	Envelope protocol.Envelope `json:"envelope"`
}

// NegativeHeader is an envelope with a newline in a header field.
type NegativeHeader struct {
	Name     string            `json:"name"`
	Envelope protocol.Envelope `json:"envelope"`
}

// NegativeText is a single bad value.
type NegativeText struct {
	Name  string `json:"name"`
	Value string `json:"value"`
}

// NegativeMedia is a frame that must not open.
type NegativeMedia struct {
	Name  string `json:"name"`
	Seq   int64  `json:"seq"`
	Frame string `json:"frame"`
}

// seed derives 32 fixed bytes from a label. Anyone can compute them, which is the point.
func seed(label string) []byte {
	h := sha256.Sum256([]byte("homeward TEST ONLY " + label))
	return h[:]
}

func id(label string) string    { return protocol.EncodeB64(seed("id " + label)[:protocol.IDBytes]) }
func nonce(label string) []byte { return seed("nonce " + label)[:protocol.NonceBytes] }

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

func check(err error) {
	if err != nil {
		panic(err)
	}
}

func signKey(label string) *ecdsa.PrivateKey {
	return must(ecdsa.ParseRawPrivateKey(elliptic.P256(), seed("signing key "+label)))
}

func ecdhKey(label string) *ecdh.PrivateKey {
	return must(ecdh.P256().NewPrivateKey(seed("ecdh key " + label)))
}

type phone struct {
	DeviceKey
	key *ecdsa.PrivateKey
}

func newPhone(label, role string) phone {
	k := signKey(label)
	return phone{DeviceKey{Label: label, ID: id(label), Role: role,
		SignPriv: protocol.EncodeB64(must(k.Bytes())), SignPub: protocol.SignPub(k)}, k}
}

const baseTime = 1760000000000

// Build makes the document. It always returns the same one.
func Build() File {
	enc := protocol.EncodeB64
	family, familyKey := id("family"), seed("family key")
	parents, otherParents := ecdhKey("parents"), ecdhKey("other parents")
	parentsPub := enc(parents.PublicKey().Bytes())
	p1, p2 := newPhone("Parent 1", protocol.RoleParent), newPhone("Parent 2", protocol.RoleParent)
	c1, c2 := newPhone("Child 1", protocol.RoleChild), newPhone("Child 2", protocol.RoleChild)
	stranger := newPhone("Stranger", protocol.RoleParent)

	f := File{
		Note: "TEST ONLY. Generated by relay/cmd/vectors; do not edit. Every key in this file is public " +
			"and must never be used for anything else. Strings are UTF-8. Ciphertexts, keys, headers and " +
			"MACs must match exactly. Signatures here are deterministic, but implementations need only verify them.",
		Version: 1,
		Keys: Keys{Note: "TEST ONLY private keys", Family: family, FamilyKey: enc(familyKey),
			ParentsPriv: enc(parents.Bytes()), ParentsPub: parentsPub,
			Devices: []DeviceKey{p1.DeviceKey, p2.DeviceKey, c1.DeviceKey, c2.DeviceKey}},
	}

	seal := func(name string, from phone, to, retain string, ts int64, key, plaintext string) EnvelopeCase {
		e := protocol.Envelope{V: 1, ID: id("envelope " + name), Family: family, From: from.ID, To: to, Retain: retain, TS: ts}
		c := EnvelopeCase{Name: name, Plaintext: plaintext, SignPub: from.SignPub}
		if key == protocol.KeyF {
			check(e.SealF(familyKey, nonce(name), []byte(plaintext)))
		} else {
			eph := ecdhKey("ephemeral " + name)
			c.EphemeralPriv = enc(eph.Bytes())
			check(e.SealP(parentsPub, eph, nonce(name), []byte(plaintext)))
		}
		check(e.SignWith(from.key))
		c.Header, c.SignedString, c.Envelope = must(e.Header()), must(e.SignedString()), e
		return c
	}
	sosID := id("sos")
	broadcast := seal("broadcast to all", p1, "all", "queue", baseTime, "F",
		`{"t":"broadcast","text":"Dinner’s ready 🍝","urgent":false}`)
	policy := seal("policy to one child", p2, c1.ID, "latest:policy", baseTime+1, "F",
		`{"t":"policy","policy":{"version":1,"updatedAt":1760000000000,"tz":"Europe/London","schedules":[],"blockUntil":null,"allowUntil":null,"categories":["education"],"allowDomains":["example.org"],"blockDomains":[]}}`)
	sos := seal("sos.start from a child", c1, "parents", "queue", baseTime+2, "P",
		`{"t":"sos.start","sosId":"`+sosID+`","startedAt":1760000000002,"loc":null,"drill":true}`)
	location := seal("location from a child", c2, "parents", "latest:location", baseTime+3, "P",
		`{"t":"location","loc":{"lat":51.5,"lon":-0.12,"acc":8.5,"at":1760000000003,"src":"gps","battery":80}}`)
	seen := seal("parent to parents with P", p1, "parents", "queue", baseTime+4, "P",
		`{"t":"sos.seen","sosId":"`+sosID+`"}`)
	empty := seal("empty plaintext", p1, "children", "live", 0, "F", "")
	f.Envelopes = []EnvelopeCase{broadcast, policy, sos, location, seen, empty}

	eph := ecdhKey("ephemeral " + sos.Name)
	z := must(eph.ECDH(parents.PublicKey()))
	epk := eph.PublicKey().Bytes()
	f.HKDF = HKDFCase{EphemeralPriv: enc(eph.Bytes()), EPK: enc(epk), ParentsPub: parentsPub, Z: enc(z),
		Salt: enc(append(append([]byte{}, epk...), parents.PublicKey().Bytes()...)), Info: protocol.InfoP,
		Key: enc(must(protocol.DeriveP(z, epk, parents.PublicKey().Bytes())))}

	sign := func(p phone, msg string) string { return must(protocol.Sign(p.key, msg)) }
	abc := sign(p1, "abc")
	flipped := must(protocol.DecodeB64(abc))
	flipped[len(flipped)-1] ^= 1
	f.Signatures = []SignatureCase{
		{"plain text", p1.SignPub, "abc", abc, true},
		{"UTF-8 and newlines", c1.SignPub, "é\n🍝\n", sign(c1, "é\n🍝\n"), true},
		{"other message", p1.SignPub, "abd", abc, false},
		{"other key", p2.SignPub, "abc", abc, false},
		{"altered signature", p1.SignPub, "abc", enc(flipped), false},
		{"trailing byte after the DER", p1.SignPub, "abc", enc(append(must(protocol.DecodeB64(abc)), 0)), false},
	}
	authMsg := must(protocol.AuthString(family, c1.ID, enc(seed("challenge"))))
	f.Auth = SignatureCase{"session", c1.SignPub, authMsg, sign(c1, authMsg), true}

	device := func(p phone) protocol.Device {
		n := nonce("name " + p.Label)
		return protocol.Device{ID: p.ID, Role: p.Role, SignPub: p.SignPub, NameNonce: enc(n),
			NameCt: must(protocol.SealName(familyKey, n, family, p.ID, p.Label))}
	}
	roster := func(version int64, by phone, devices ...protocol.Device) protocol.SignedRoster {
		r := &protocol.Roster{V: 1, Family: family, Version: version, TS: baseTime, Devices: devices}
		return must(protocol.SignRoster(r, by.ID, by.key))
	}
	all := []protocol.Device{device(p1), device(p2), device(c1), device(c2)}
	held := roster(3, p1, all...)
	renamed := func(sr protocol.SignedRoster, by string) protocol.SignedRoster { sr.By = by; return sr }
	withRole := func(d protocol.Device, role string) protocol.Device { d.Role = role; return d }
	otherFamily := must(protocol.SignRoster(&protocol.Roster{V: 1, Family: id("other family"), Version: 4,
		TS: baseTime, Devices: all}, p1.ID, p1.key))
	f.Roster = RosterCase{Held: held, HeldBody: string(must(protocol.DecodeB64(held.Body))),
		SignedString: must(held.SignedString()), SignPub: p1.SignPub,
		Next: []RosterNext{
			{"other parent removes a child", roster(4, p2, all[:3]...), true},
			{"version may skip", roster(9, p1, all...), true},
			{"same version", roster(3, p2, all[:3]...), false},
			{"older version", roster(2, p1, all...), false},
			{"signed by a child", roster(4, c1, all...), false},
			{"child promotes itself", roster(4, c1, all[0], all[1], withRole(all[2], "parent")), false},
			{"stranger vouches for itself", roster(4, stranger, append([]protocol.Device{device(stranger)}, all...)...), false},
			{"signed by one parent, names the other", renamed(roster(4, p1, all...), p2.ID), false},
			{"no parent", roster(4, p1, all[2:]...), false},
			{"duplicate id", roster(4, p1, append([]protocol.Device{all[2]}, all...)...), false},
			{"another family", otherFamily, false},
		}}
	one, three := roster(1, p1, all[0], all[2]), roster(1, p1, all[:3]...)
	addParent, byNewParent := roster(2, p1, all[:3]...), roster(3, p2, all...)
	type steps = []protocol.SignedRoster
	f.Roster.Chains = []RosterChain{
		{"a parent added on the way signs the last step", one, steps{addParent, byNewParent}, true, 3},
		{"the step that adds the signer is missing", one, steps{byNewParent}, false, 1},
		{"signed by a parent removed on the way", three,
			steps{roster(2, p1, all[0], all[2]), roster(3, p2, all...)}, false, 2},
		{"a step goes back", one, steps{addParent, byNewParent, roster(2, p1, all...)}, false, 3},
		{"no steps", one, steps{}, true, 1},
	}

	secret, joinID := seed("join secret"), id("join")
	f.Join = JoinCase{JoinSecret: enc(secret), JoinID: joinID, Device: c2.ID, SignPub: c2.SignPub,
		Message: must(protocol.JoinString(family, joinID, c2.ID, c2.SignPub)),
		MAC:     must(protocol.JoinMAC(secret, family, joinID, c2.ID, c2.SignPub))}

	n := nonce("name case")
	f.Name = NameCase{Device: c1.ID, Plaintext: "Child 1 ☀", AAD: must(protocol.NameAAD(family, c1.ID)),
		NameNonce: enc(n), NameCt: must(protocol.SealName(familyKey, n, family, c1.ID, "Child 1 ☀"))}

	meta := protocol.MediaMeta{Family: family, Device: c1.ID, SosID: sosID, Track: "av", Seq: 7, StartedAt: baseTime + 70000}
	mediaPlain := []byte("not really an MP4 file, only test bytes")
	mediaEph := ecdhKey("ephemeral media")
	frame := must(protocol.SealMedia(meta, c1.key, parentsPub, mediaEph, nonce("media"), mediaPlain))
	mediaHead := must(protocol.ReadMediaHead(strings.NewReader(string(frame))))
	mediaCt := frame[len(mediaHead.Bytes()):]
	f.Media = MediaCase{Device: c1.ID, SosID: sosID, Track: "av", Seq: 7, StartedAt: meta.StartedAt,
		EphemeralPriv: enc(mediaEph.Bytes()), Nonce: enc(nonce("media")), Plaintext: enc(mediaPlain),
		AAD:          must(meta.AAD(mediaHead.EPK)),
		SignedString: must(mediaHead.SignedString(meta, sha256.Sum256(mediaCt))),
		SignPub:      c1.SignPub, Frame: enc(frame)}

	pairing := string(must(json.Marshal(map[string]any{"v": 1, "relay": "https://relay.example.org",
		"family": family, "joinId": joinID, "joinSecret": enc(secret), "issuer": p1.ID, "issuerPub": p1.SignPub,
		"role": "child", "familyKey": enc(familyKey), "parentsPub": parentsPub, "expiresAt": baseTime + 600000})))
	f.Pairing = PairingCase{Code: "homeward:" + enc([]byte(pairing)), JSON: pairing}

	f.Negative = negatives(f, sos.Envelope, broadcast.Envelope, location.Envelope, frame, enc(otherParents.Bytes()))
	return f
}

func negatives(f File, sos, broadcast, location protocol.Envelope, frame []byte, otherPriv string) Negative {
	enc := protocol.EncodeB64
	flip := func(s string, at int) string {
		b := must(protocol.DecodeB64(s))
		b[(at+len(b))%len(b)] ^= 1
		return enc(b)
	}
	edit := func(e protocol.Envelope, fn func(*protocol.Envelope)) protocol.Envelope { fn(&e); return e }
	offCurve := flip(f.Keys.ParentsPub, -1)

	var n Negative
	open := func(name, fk, pk string, e protocol.Envelope) {
		n.Open = append(n.Open, NegativeOpen{name, fk, pk, e})
	}
	fk, pk := f.Keys.FamilyKey, f.Keys.ParentsPriv
	open("F: altered ciphertext", fk, pk, edit(broadcast, func(e *protocol.Envelope) { e.CT = flip(e.CT, 0) }))
	open("F: altered tag", fk, pk, edit(broadcast, func(e *protocol.Envelope) { e.CT = flip(e.CT, -1) }))
	open("F: altered nonce", fk, pk, edit(broadcast, func(e *protocol.Envelope) { e.Nonce = flip(e.Nonce, 0) }))
	open("F: wrong family key", enc(seed("wrong family key")), pk, broadcast)
	open("F: addressee changed", fk, pk, edit(broadcast, func(e *protocol.Envelope) { e.To = "children" }))
	open("F: time changed", fk, pk, edit(broadcast, func(e *protocol.Envelope) { e.TS++ }))
	open("F: retention changed", fk, pk, edit(broadcast, func(e *protocol.Envelope) { e.Retain = "live" }))
	open("P: altered ciphertext", fk, pk, edit(sos, func(e *protocol.Envelope) { e.CT = flip(e.CT, 0) }))
	open("P: wrong parents key", fk, otherPriv, sos)
	open("P: epk of another envelope", fk, pk, edit(sos, func(e *protocol.Envelope) { e.EPK = location.EPK }))
	open("P: epk off the curve", fk, pk, edit(sos, func(e *protocol.Envelope) { e.EPK = offCurve }))
	open("P: relabelled as F", fk, pk, edit(sos, func(e *protocol.Envelope) { e.Key, e.EPK = "F", "" }))

	verify := func(name, pub string, e protocol.Envelope) {
		n.Verify = append(n.Verify, NegativeVerify{name, pub, e})
	}
	p1, p2, c1 := f.Keys.Devices[0], f.Keys.Devices[1], f.Keys.Devices[2]
	verify("another phone's key", p2.SignPub, broadcast)
	verify("sender changed", p2.SignPub, edit(broadcast, func(e *protocol.Envelope) { e.From = p2.ID }))
	verify("altered ciphertext", p1.SignPub, edit(broadcast, func(e *protocol.Envelope) { e.CT = flip(e.CT, 3) }))
	verify("altered nonce", p1.SignPub, edit(broadcast, func(e *protocol.Envelope) { e.Nonce = flip(e.Nonce, 3) }))
	verify("new id", p1.SignPub, edit(broadcast, func(e *protocol.Envelope) { e.ID = sos.ID }))
	verify("epk replaced", c1.SignPub, edit(sos, func(e *protocol.Envelope) { e.EPK = location.EPK }))
	verify("signature of another envelope", c1.SignPub, edit(sos, func(e *protocol.Envelope) { e.Sig = broadcast.Sig }))

	header := func(name string, fn func(*protocol.Envelope)) {
		n.Header = append(n.Header, NegativeHeader{name, edit(broadcast, fn)})
	}
	header("newline in id", func(e *protocol.Envelope) { e.ID += "\n" })
	header("newline in from", func(e *protocol.Envelope) { e.From = e.From[:10] + "\n" + e.From[10:] })
	header("newline in to", func(e *protocol.Envelope) { e.To = "all\nqueue" })
	header("newline in retain", func(e *protocol.Envelope) { e.Retain = "queue\n" })
	header("newline in epk", func(e *protocol.Envelope) { e.EPK = "\n" })

	compressed := must(protocol.DecodeB64(f.Keys.ParentsPub))[:33]
	compressed[0] = 2
	infinity := make([]byte, protocol.PointBytes)
	infinity[0] = 4
	n.Points = []NegativeText{
		{"off the curve", offCurve},
		{"all zero coordinates", enc(infinity)},
		{"compressed form", enc(compressed)},
		{"one byte short", enc(must(protocol.DecodeB64(f.Keys.ParentsPub))[:64])},
		{"empty", ""},
	}
	good := f.Keys.Family
	n.IDs = []NegativeText{
		{"empty", ""},
		{"too short", good[:21]},
		{"too long", good + "A"},
		{"padded", good[:20] + "=="},
		{"standard base64 alphabet", "+" + good[1:]},
		{"slash", "/" + good[1:]},
		{"dots", "../../../../../../../."},
		{"newline inside", good[:10] + "\n" + good[11:]},
		{"trailing newline", good + "\n"},
		{"unused bits set", good[:21] + "B"},
	}
	tampered := append([]byte{}, frame...)
	tampered[len(tampered)-1] ^= 1
	magic := append([]byte{}, frame...)
	magic[3] = '2'
	n.Media = []NegativeMedia{
		{"altered ciphertext", f.Media.Seq, enc(tampered)},
		{"moved to another sequence number", f.Media.Seq + 1, enc(frame)},
		{"unknown magic", f.Media.Seq, enc(magic)},
		{"cut short inside the head", f.Media.Seq, enc(frame[:90])},
		{"no ciphertext", f.Media.Seq, enc(frame[:len(must(protocol.ReadMediaHead(strings.NewReader(string(frame)))).Bytes())])},
	}
	other := must(protocol.JoinMAC(seed("other secret"), f.Keys.Family, f.Join.JoinID, f.Join.Device, f.Join.SignPub))
	n.JoinMacs = []NegativeText{{"wrong secret", other}, {"altered", flip(f.Join.MAC, 0)}, {"empty", ""}}
	return n
}

// JSON returns the document as it is stored.
func JSON() []byte {
	var b strings.Builder
	e := json.NewEncoder(&b)
	e.SetEscapeHTML(false)
	e.SetIndent("", "  ")
	check(e.Encode(Build()))
	return []byte(b.String())
}
