package protocol

import (
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/sha256"
	"errors"
	"fmt"
	"strconv"
	"strings"
)

// Addressees, sealing keys and retention values.
const (
	ToAll      = "all"
	ToParents  = "parents"
	ToChildren = "children"

	KeyF = "F"
	KeyP = "P"

	RetainQueue  = "queue"
	RetainLive   = "live"
	latestPrefix = "latest:"
)

// Envelope is the unit of messaging. Its JSON form is fixed by section 4.
type Envelope struct {
	V      int    `json:"v"`
	ID     string `json:"id"`
	Family string `json:"family"`
	From   string `json:"from"`
	To     string `json:"to"`
	Retain string `json:"retain"`
	TS     int64  `json:"ts"`
	Key    string `json:"key"`
	EPK    string `json:"epk"`
	Nonce  string `json:"nonce"`
	CT     string `json:"ct"`
	Sig    string `json:"sig"`
}

// LatestSlot returns the slot of a latest:<slot> envelope.
func (e *Envelope) LatestSlot() (string, bool) { return strings.CutPrefix(e.Retain, latestPrefix) }

// Header returns the header string, which is also the AES-GCM additional data.
func (e *Envelope) Header() (string, error) {
	return Canonical("homeward-env-v1", e.ID, e.Family, e.From, e.To, e.Retain,
		strconv.FormatInt(e.TS, 10), e.Key, e.EPK)
}

// SignedString returns the text the sender signs.
func (e *Envelope) SignedString() (string, error) {
	h, err := e.Header()
	if err != nil {
		return "", err
	}
	ct, err := DecodeB64(e.CT)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(ct)
	tail, err := Canonical(e.Nonce, EncodeB64(sum[:]))
	if err != nil {
		return "", err
	}
	return h + "\n" + tail, nil
}

// Validate checks every field except the signature's correctness and the sender's rights.
func (e *Envelope) Validate() error {
	if e.V != Version {
		return errors.New("v: unsupported version")
	}
	for _, f := range [...]struct{ name, v string }{{"id", e.ID}, {"family", e.Family}, {"from", e.From}} {
		if !ValidID(f.v) {
			return fmt.Errorf("%s: invalid id", f.name)
		}
	}
	switch e.To {
	case ToAll, ToParents, ToChildren:
	default:
		if !ValidID(e.To) {
			return errors.New("to: invalid addressee")
		}
	}
	switch e.Retain {
	case RetainQueue, RetainLive:
	default:
		slot, ok := e.LatestSlot()
		if !ok || !ValidSlot(slot) {
			return errors.New("retain: invalid value")
		}
	}
	if e.TS < 0 || e.TS > MaxTimestamp {
		return errors.New("ts: out of range")
	}
	switch e.Key {
	case KeyF:
		if e.EPK != "" {
			return errors.New("epk: must be empty for key F")
		}
	case KeyP:
		if _, err := DecodePoint(e.EPK); err != nil {
			return fmt.Errorf("epk: %w", err)
		}
	default:
		return errors.New("key: must be F or P")
	}
	if _, err := decodeLen("nonce", e.Nonce, NonceBytes); err != nil {
		return err
	}
	ct, err := DecodeB64(e.CT)
	if err != nil {
		return fmt.Errorf("ct: %w", err)
	}
	if len(ct) < TagBytes || len(ct) > MaxCTBytes {
		return errors.New("ct: wrong length")
	}
	_, err = decodeSig(e.Sig)
	return err
}

// SignWith sets Sig.
func (e *Envelope) SignWith(k *ecdsa.PrivateKey) error {
	s, err := e.SignedString()
	if err != nil {
		return err
	}
	e.Sig, err = Sign(k, s)
	return err
}

// VerifySig checks Sig against the sender's public key.
func (e *Envelope) VerifySig(pub string) error {
	s, err := e.SignedString()
	if err != nil {
		return err
	}
	return Verify(pub, s, e.Sig)
}

// SealF seals plaintext under the family key. The caller has filled in the header fields.
func (e *Envelope) SealF(familyKey, nonce, plaintext []byte) error {
	e.Key, e.EPK = KeyF, ""
	return e.seal(familyKey, nonce, plaintext)
}

// SealP seals plaintext to the parents' public key with the given ephemeral key, which must
// never be used twice.
func (e *Envelope) SealP(parentsPub string, ephemeral *ecdh.PrivateKey, nonce, plaintext []byte) error {
	k, err := KeyToParents(ephemeral, parentsPub)
	if err != nil {
		return err
	}
	e.Key, e.EPK = KeyP, EncodeB64(ephemeral.PublicKey().Bytes())
	return e.seal(k, nonce, plaintext)
}

func (e *Envelope) seal(key, nonce, plaintext []byte) error {
	h, err := e.Header()
	if err != nil {
		return err
	}
	ct, err := SealRaw(key, nonce, plaintext, []byte(h))
	if err != nil {
		return err
	}
	if len(ct) > MaxCTBytes {
		return errors.New("ct: too long")
	}
	e.Nonce, e.CT = EncodeB64(nonce), EncodeB64(ct)
	return nil
}

// Open decrypts the envelope. parentsPriv may be nil on a child's phone, which can then
// open only what is sealed with F.
func (e *Envelope) Open(familyKey []byte, parentsPriv *ecdh.PrivateKey) ([]byte, error) {
	if err := e.Validate(); err != nil {
		return nil, err
	}
	key := familyKey
	if e.Key == KeyP {
		if parentsPriv == nil {
			return nil, errors.New("sealed to the parents")
		}
		var err error
		if key, err = KeyFromEPK(parentsPriv, e.EPK); err != nil {
			return nil, err
		}
	}
	h, err := e.Header()
	if err != nil {
		return nil, err
	}
	nonce, err := DecodeB64(e.Nonce)
	if err != nil {
		return nil, err
	}
	ct, err := DecodeB64(e.CT)
	if err != nil {
		return nil, err
	}
	return OpenRaw(key, nonce, ct, []byte(h))
}

// ErrForbidden means the sender's role does not allow what it tried to do.
var ErrForbidden = errors.New("not allowed for this role")

// CheckSend enforces the table in section 4.2.
func CheckSend(role string, e *Envelope) error {
	switch role {
	case RoleParent:
		if e.Key == KeyF || (e.Key == KeyP && e.To == ToParents) {
			return nil
		}
	case RoleChild:
		if e.Key == KeyP && e.To == ToParents {
			return nil
		}
	}
	return ErrForbidden
}

// Receives reports whether d is an addressee of something that from sent to to.
// A sender never receives its own envelopes.
func Receives(d Device, from, to string) bool {
	if d.ID == from {
		return false
	}
	switch to {
	case ToAll:
		return true
	case ToParents:
		return d.Role == RoleParent
	case ToChildren:
		return d.Role == RoleChild
	}
	return d.ID == to
}
