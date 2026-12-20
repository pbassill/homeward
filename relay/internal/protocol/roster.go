package protocol

import (
	"crypto/ecdsa"
	"encoding/json"
	"errors"
	"fmt"
)

// Roles and roster limits.
const (
	RoleParent = "parent"
	RoleChild  = "child"

	MaxDevices     = 16
	MaxRosterBytes = 32 << 10
	maxNameCt      = 1024
)

// Errors from the roster chain.
var (
	ErrStaleRoster   = errors.New("roster version is not newer than the one held")
	ErrRosterIssuer  = errors.New("roster is not signed by a parent in the roster already held")
	ErrRosterInvalid = errors.New("invalid roster")
)

// SignedRoster is the wire form of a roster.
type SignedRoster struct {
	Body string `json:"body"`
	By   string `json:"by"`
	Sig  string `json:"sig"`
}

// Device is one phone in the roster.
type Device struct {
	ID        string `json:"id"`
	Role      string `json:"role"`
	SignPub   string `json:"signPub"`
	NameNonce string `json:"nameNonce"`
	NameCt    string `json:"nameCt"`
}

// Roster is the decoded body.
type Roster struct {
	V       int      `json:"v"`
	Family  string   `json:"family"`
	Version int64    `json:"version"`
	TS      int64    `json:"ts"`
	Devices []Device `json:"devices"`
}

// Device looks a phone up by id.
func (r *Roster) Device(id string) (Device, bool) {
	for _, d := range r.Devices {
		if d.ID == id {
			return d, true
		}
	}
	return Device{}, false
}

func invalidRoster(why string) error { return fmt.Errorf("%w: %s", ErrRosterInvalid, why) }

// Validate checks the rules a roster must meet by itself.
func (r *Roster) Validate() error {
	if r.V != Version {
		return invalidRoster("unsupported version")
	}
	if !ValidID(r.Family) {
		return invalidRoster("family id")
	}
	if r.Version < 1 || r.Version > MaxTimestamp {
		return invalidRoster("roster version")
	}
	if r.TS < 0 || r.TS > MaxTimestamp {
		return invalidRoster("ts")
	}
	if len(r.Devices) > MaxDevices {
		return invalidRoster("too many devices")
	}
	ids, keys := map[string]bool{}, map[string]bool{}
	parents := 0
	for _, d := range r.Devices {
		if !ValidID(d.ID) {
			return invalidRoster("device id")
		}
		switch d.Role {
		case RoleParent:
			parents++
		case RoleChild:
		default:
			return invalidRoster("role")
		}
		if _, err := DecodePoint(d.SignPub); err != nil {
			return invalidRoster("signPub")
		}
		if _, err := decodeLen("nameNonce", d.NameNonce, NonceBytes); err != nil {
			return invalidRoster("nameNonce")
		}
		ct, err := DecodeB64(d.NameCt)
		if err != nil || len(ct) < TagBytes || len(ct) > maxNameCt {
			return invalidRoster("nameCt")
		}
		if ids[d.ID] || keys[d.SignPub] {
			return invalidRoster("duplicate device id or key")
		}
		ids[d.ID], keys[d.SignPub] = true, true
	}
	if parents == 0 {
		return invalidRoster("no parent")
	}
	return nil
}

// Parse decodes and validates the body. It does not check the signature.
func (s SignedRoster) Parse() (*Roster, error) {
	if len(s.Body) > MaxRosterBytes*4/3+4 {
		return nil, invalidRoster("too long")
	}
	body, err := DecodeB64(s.Body)
	if err != nil {
		return nil, invalidRoster("body encoding")
	}
	var w struct {
		V       int               `json:"v"`
		Family  string            `json:"family"`
		Version int64             `json:"version"`
		TS      int64             `json:"ts"`
		Devices []json.RawMessage `json:"devices"`
	}
	if err := DecodeExact(body, &w); err != nil {
		return nil, invalidRoster(err.Error())
	}
	if len(w.Devices) > MaxDevices {
		return nil, invalidRoster("too many devices")
	}
	r := &Roster{V: w.V, Family: w.Family, Version: w.Version, TS: w.TS}
	for _, raw := range w.Devices {
		var d Device
		if err := DecodeExact(raw, &d); err != nil {
			return nil, invalidRoster(err.Error())
		}
		r.Devices = append(r.Devices, d)
	}
	if err := r.Validate(); err != nil {
		return nil, err
	}
	return r, nil
}

// SignedString is the text under the roster signature.
func (s SignedRoster) SignedString() (string, error) { return Canonical("homeward-roster-v1", s.Body) }

func (s SignedRoster) verify(pub string) error {
	m, err := s.SignedString()
	if err != nil {
		return err
	}
	return Verify(pub, m, s.Sig)
}

// SignRoster encodes and signs a roster. It does not validate it, so that tests can build
// bad ones.
func SignRoster(r *Roster, by string, k *ecdsa.PrivateKey) (SignedRoster, error) {
	b, err := json.Marshal(r)
	if err != nil {
		return SignedRoster{}, err
	}
	s := SignedRoster{Body: EncodeB64(b), By: by}
	m, err := s.SignedString()
	if err != nil {
		return SignedRoster{}, err
	}
	s.Sig, err = Sign(k, m)
	return s, err
}

// VerifyFirstOnRelay applies the rule for the first roster a relay sees: by must be a parent
// in that same roster. The caller checks the setup token.
func VerifyFirstOnRelay(s SignedRoster) (*Roster, error) {
	r, err := s.Parse()
	if err != nil {
		return nil, err
	}
	d, ok := r.Device(s.By)
	if !ok || d.Role != RoleParent {
		return nil, ErrRosterIssuer
	}
	if err := s.verify(d.SignPub); err != nil {
		return nil, ErrBadSignature
	}
	return r, nil
}

// VerifyFirstFromIssuer applies the rule for a new phone: only the issuer named in the
// pairing code may have signed the first roster.
func VerifyFirstFromIssuer(s SignedRoster, family, issuer, issuerPub string) (*Roster, error) {
	r, err := s.Parse()
	if err != nil {
		return nil, err
	}
	if s.By != issuer || r.Family != family {
		return nil, ErrRosterIssuer
	}
	if err := s.verify(issuerPub); err != nil {
		return nil, ErrBadSignature
	}
	return r, nil
}

// VerifyNext applies the rule for every later roster. The signer is looked up in held, never
// in the new roster, so a roster cannot vouch for itself.
func VerifyNext(held *Roster, s SignedRoster) (*Roster, error) {
	r, err := s.Parse()
	if err != nil {
		return nil, err
	}
	if r.Family != held.Family {
		return nil, invalidRoster("another family")
	}
	d, ok := held.Device(s.By)
	if !ok || d.Role != RoleParent {
		return nil, ErrRosterIssuer
	}
	if err := s.verify(d.SignPub); err != nil {
		return nil, ErrBadSignature
	}
	if r.Version <= held.Version {
		return nil, ErrStaleRoster
	}
	return r, nil
}

// VerifyChain applies VerifyNext to each step in turn and stops at the first that fails. It returns
// the last roster that passed, or held if none did, and how many passed. Those are as good as if
// they had come one by one, so a phone keeps them: one may be the removal of the parent who signed
// the step that failed.
func VerifyChain(held *Roster, steps []SignedRoster) (*Roster, int, error) {
	for i, s := range steps {
		r, err := VerifyNext(held, s)
		if err != nil {
			return held, i, err
		}
		held = r
	}
	return held, len(steps), nil
}
