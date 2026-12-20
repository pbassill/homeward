package protocol

import (
	"crypto"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"errors"
)

// InfoP is the HKDF info string of section 3.2.
const InfoP = "homeward-p-v1"

// ErrBadSignature means a signature does not verify.
var ErrBadSignature = errors.New("signature does not verify")

// RandomBytes returns n random bytes.
func RandomBytes(n int) []byte {
	b := make([]byte, n)
	rand.Read(b) // never returns an error since Go 1.24
	return b
}

// NewID returns a fresh random id.
func NewID() string { return EncodeB64(RandomBytes(IDBytes)) }

// DecodePoint decodes a public key and checks that it is an uncompressed point on P-256.
func DecodePoint(s string) ([]byte, error) {
	b, err := decodeLen("public key", s, PointBytes)
	if err != nil {
		return nil, err
	}
	if b[0] != 4 {
		return nil, errors.New("public key: not an uncompressed point")
	}
	if _, err := ecdh.P256().NewPublicKey(b); err != nil {
		return nil, errors.New("public key: not a point on P-256")
	}
	return b, nil
}

// SignPub returns the encoded public half of a signing key.
func SignPub(k *ecdsa.PrivateKey) string {
	b, err := k.PublicKey.Bytes()
	if err != nil {
		panic(err) // only possible for a key that was never valid
	}
	return EncodeB64(b)
}

// NewSigningKey returns a random P-256 signing key.
func NewSigningKey() (*ecdsa.PrivateKey, error) {
	return ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
}

// Sign signs message with ECDSA P-256 and SHA-256 and returns encoded ASN.1 DER.
// Signatures are deterministic (RFC 6979), which keeps the test vectors reproducible.
func Sign(k *ecdsa.PrivateKey, message string) (string, error) {
	d := sha256.Sum256([]byte(message))
	sig, err := k.Sign(nil, d[:], crypto.SHA256)
	if err != nil {
		return "", err
	}
	return EncodeB64(sig), nil
}

// Verify checks sig over message with the encoded public key pub.
func Verify(pub, message, sig string) error {
	p, err := DecodePoint(pub)
	if err != nil {
		return err
	}
	s, err := decodeSig(sig)
	if err != nil {
		return err
	}
	key, err := ecdsa.ParseUncompressedPublicKey(elliptic.P256(), p)
	if err != nil {
		return err
	}
	d := sha256.Sum256([]byte(message))
	if !ecdsa.VerifyASN1(key, d[:], s) {
		return ErrBadSignature
	}
	return nil
}

func decodeSig(s string) ([]byte, error) {
	b, err := DecodeB64(s)
	if err != nil {
		return nil, errors.New("signature: invalid base64url value")
	}
	if len(b) < MinSigBytes || len(b) > MaxSigBytes {
		return nil, errors.New("signature: wrong length")
	}
	return b, nil
}

func gcm(key []byte) (cipher.AEAD, error) {
	if len(key) != KeyBytes {
		return nil, errors.New("sealing key must be 32 bytes")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

// SealRaw is AES-256-GCM with the tag appended to the ciphertext.
func SealRaw(key, nonce, plaintext, aad []byte) ([]byte, error) {
	a, err := gcm(key)
	if err != nil {
		return nil, err
	}
	if len(nonce) != NonceBytes {
		return nil, errors.New("nonce must be 12 bytes")
	}
	return a.Seal(nil, nonce, plaintext, aad), nil
}

// OpenRaw reverses SealRaw.
func OpenRaw(key, nonce, ct, aad []byte) ([]byte, error) {
	a, err := gcm(key)
	if err != nil {
		return nil, err
	}
	if len(nonce) != NonceBytes {
		return nil, errors.New("nonce must be 12 bytes")
	}
	pt, err := a.Open(nil, nonce, ct, aad)
	if err != nil {
		return nil, errors.New("does not open: wrong key or altered data")
	}
	return pt, nil
}

// DeriveP derives the one-time key of section 3.2 from the shared secret z.
func DeriveP(z, epk, parentsPub []byte) ([]byte, error) {
	salt := make([]byte, 0, len(epk)+len(parentsPub))
	salt = append(append(salt, epk...), parentsPub...)
	return hkdf.Key(sha256.New, z, salt, InfoP, KeyBytes)
}

// KeyToParents is the sender's side of sealing with P.
func KeyToParents(ephemeral *ecdh.PrivateKey, parentsPub string) ([]byte, error) {
	raw, err := DecodePoint(parentsPub)
	if err != nil {
		return nil, err
	}
	pub, err := ecdh.P256().NewPublicKey(raw)
	if err != nil {
		return nil, err
	}
	z, err := ephemeral.ECDH(pub)
	if err != nil {
		return nil, err
	}
	return DeriveP(z, ephemeral.PublicKey().Bytes(), raw)
}

// KeyFromEPK is a parent's side of sealing with P.
func KeyFromEPK(parentsPriv *ecdh.PrivateKey, epk string) ([]byte, error) {
	raw, err := DecodePoint(epk)
	if err != nil {
		return nil, err
	}
	pub, err := ecdh.P256().NewPublicKey(raw)
	if err != nil {
		return nil, err
	}
	z, err := parentsPriv.ECDH(pub)
	if err != nil {
		return nil, err
	}
	return DeriveP(z, raw, parentsPriv.PublicKey().Bytes())
}

// NewECDH returns a random P-256 key agreement key.
func NewECDH() (*ecdh.PrivateKey, error) { return ecdh.P256().GenerateKey(rand.Reader) }

// NameAAD is the additional data for a sealed display name.
func NameAAD(family, device string) (string, error) {
	return Canonical("homeward-name-v1", family, device)
}

// SealName seals a display name under the family key.
func SealName(familyKey, nonce []byte, family, device, name string) (nameCt string, err error) {
	aad, err := NameAAD(family, device)
	if err != nil {
		return "", err
	}
	ct, err := SealRaw(familyKey, nonce, []byte(name), []byte(aad))
	if err != nil {
		return "", err
	}
	return EncodeB64(ct), nil
}

// OpenName opens the sealed display name of d.
func OpenName(familyKey []byte, family string, d Device) (string, error) {
	aad, err := NameAAD(family, d.ID)
	if err != nil {
		return "", err
	}
	nonce, err := DecodeB64(d.NameNonce)
	if err != nil {
		return "", err
	}
	ct, err := DecodeB64(d.NameCt)
	if err != nil {
		return "", err
	}
	pt, err := OpenRaw(familyKey, nonce, ct, []byte(aad))
	return string(pt), err
}

// AuthString is what a phone signs to open a session.
func AuthString(family, device, challenge string) (string, error) {
	return Canonical("homeward-auth-v1", family, device, challenge)
}

// JoinString is the message under the join MAC.
func JoinString(family, joinID, device, signPub string) (string, error) {
	return Canonical("homeward-join-v1", family, joinID, device, signPub)
}

// JoinMAC returns the encoded MAC a joining phone sends.
func JoinMAC(secret []byte, family, joinID, device, signPub string) (string, error) {
	s, err := JoinString(family, joinID, device, signPub)
	if err != nil {
		return "", err
	}
	m := hmac.New(sha256.New, secret)
	m.Write([]byte(s))
	return EncodeB64(m.Sum(nil)), nil
}

// CheckJoinMAC verifies a join MAC in constant time.
func CheckJoinMAC(secret []byte, family, joinID, device, signPub, mac string) error {
	want, err := JoinMAC(secret, family, joinID, device, signPub)
	if err != nil {
		return err
	}
	if !hmac.Equal([]byte(want), []byte(mac)) {
		return errors.New("join MAC does not match")
	}
	return nil
}

// JoinRequest is the body of POST /joins/{joinId}/request.
type JoinRequest struct {
	Device  string `json:"device"`
	SignPub string `json:"signPub"`
	MAC     string `json:"mac"`
}

// Validate checks the form of the request. The relay cannot check the MAC itself.
func (j *JoinRequest) Validate() error {
	if !ValidID(j.Device) {
		return errors.New("device: invalid id")
	}
	if _, err := DecodePoint(j.SignPub); err != nil {
		return err
	}
	_, err := decodeLen("mac", j.MAC, sha256.Size)
	return err
}
