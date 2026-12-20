package protocol

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"io"
	"strconv"
)

// Media limits.
const (
	MaxMediaBytes = 16 << 20
	MaxSeq        = 1<<31 - 1
	mediaMagic    = "HWM1"
)

// TrackVideo is the only track whose segments are large.
const TrackVideo = "av"

// ValidTrack reports whether s names a media track.
func ValidTrack(s string) bool { return s == TrackVideo || s == "audio" || s == "photo" }

// MediaMeta identifies one segment. Every field is bound into its additional data.
type MediaMeta struct {
	Family    string
	Device    string
	SosID     string
	Track     string
	Seq       int64
	StartedAt int64
}

// Validate checks the form of every field.
func (m MediaMeta) Validate() error {
	if !ValidID(m.Family) || !ValidID(m.Device) || !ValidID(m.SosID) {
		return errors.New("media: invalid id")
	}
	if !ValidTrack(m.Track) {
		return errors.New("media: unknown track")
	}
	if m.Seq < 0 || m.Seq > MaxSeq || m.StartedAt < 0 || m.StartedAt > MaxTimestamp {
		return errors.New("media: number out of range")
	}
	return nil
}

// AAD returns the additional data for the segment.
func (m MediaMeta) AAD(epk []byte) (string, error) {
	if err := m.Validate(); err != nil {
		return "", err
	}
	return Canonical("homeward-media-v1", m.Family, m.Device, m.SosID, m.Track,
		strconv.FormatInt(m.Seq, 10), strconv.FormatInt(m.StartedAt, 10), EncodeB64(epk))
}

// MediaHead is everything before the ciphertext.
type MediaHead struct {
	EPK   []byte
	Nonce []byte
	Sig   []byte
}

// Bytes returns the head in wire form.
func (h *MediaHead) Bytes() []byte {
	b := append([]byte(mediaMagic), h.EPK...)
	b = append(b, h.Nonce...)
	b = binary.BigEndian.AppendUint16(b, uint16(len(h.Sig)))
	return append(b, h.Sig...)
}

// SignedString returns the text under the segment's signature.
func (h *MediaHead) SignedString(m MediaMeta, ctHash [sha256.Size]byte) (string, error) {
	aad, err := m.AAD(h.EPK)
	if err != nil {
		return "", err
	}
	return aad + "\n" + EncodeB64(h.Nonce) + "\n" + EncodeB64(ctHash[:]), nil
}

// VerifySig checks the signature over a ciphertext that hashes to ctHash.
func (h *MediaHead) VerifySig(m MediaMeta, ctHash [sha256.Size]byte, pub string) error {
	s, err := h.SignedString(m, ctHash)
	if err != nil {
		return err
	}
	return Verify(pub, s, EncodeB64(h.Sig))
}

// ErrMediaFormat means the bytes are not a media segment.
var ErrMediaFormat = errors.New("media: malformed segment")

// ReadMediaHead reads and validates the head, leaving r at the first ciphertext byte.
// Errors from r itself are returned as they are.
func ReadMediaHead(r io.Reader) (*MediaHead, error) {
	fixed := make([]byte, len(mediaMagic)+PointBytes+NonceBytes+2)
	if _, err := io.ReadFull(r, fixed); err != nil {
		return nil, shortRead(err)
	}
	if string(fixed[:4]) != mediaMagic {
		return nil, ErrMediaFormat
	}
	h := &MediaHead{EPK: fixed[4 : 4+PointBytes], Nonce: fixed[4+PointBytes : 4+PointBytes+NonceBytes]}
	if _, err := DecodePoint(EncodeB64(h.EPK)); err != nil {
		return nil, ErrMediaFormat
	}
	n := int(binary.BigEndian.Uint16(fixed[len(fixed)-2:]))
	if n < MinSigBytes || n > MaxSigBytes {
		return nil, ErrMediaFormat
	}
	h.Sig = make([]byte, n)
	if _, err := io.ReadFull(r, h.Sig); err != nil {
		return nil, shortRead(err)
	}
	return h, nil
}

func shortRead(err error) error {
	if err == io.EOF || err == io.ErrUnexpectedEOF {
		return ErrMediaFormat
	}
	return err
}

// SealMedia builds a complete segment. The ephemeral key and nonce must never be reused.
func SealMedia(m MediaMeta, k *ecdsa.PrivateKey, parentsPub string, ephemeral *ecdh.PrivateKey, nonce, plaintext []byte) ([]byte, error) {
	key, err := KeyToParents(ephemeral, parentsPub)
	if err != nil {
		return nil, err
	}
	h := &MediaHead{EPK: ephemeral.PublicKey().Bytes(), Nonce: nonce}
	aad, err := m.AAD(h.EPK)
	if err != nil {
		return nil, err
	}
	ct, err := SealRaw(key, nonce, plaintext, []byte(aad))
	if err != nil {
		return nil, err
	}
	s, err := h.SignedString(m, sha256.Sum256(ct))
	if err != nil {
		return nil, err
	}
	sig, err := Sign(k, s)
	if err != nil {
		return nil, err
	}
	if h.Sig, err = DecodeB64(sig); err != nil {
		return nil, err
	}
	frame := append(h.Bytes(), ct...)
	if len(frame) > MaxMediaBytes {
		return nil, errors.New("media: segment too long")
	}
	return frame, nil
}

// OpenMedia verifies and decrypts a segment, as a parent's phone does.
func OpenMedia(m MediaMeta, frame []byte, signPub string, parentsPriv *ecdh.PrivateKey) ([]byte, error) {
	r := bytes.NewReader(frame)
	h, err := ReadMediaHead(r)
	if err != nil {
		return nil, err
	}
	ct := frame[len(frame)-r.Len():]
	if len(ct) < TagBytes {
		return nil, ErrMediaFormat
	}
	if err := h.VerifySig(m, sha256.Sum256(ct), signPub); err != nil {
		return nil, err
	}
	key, err := KeyFromEPK(parentsPriv, EncodeB64(h.EPK))
	if err != nil {
		return nil, err
	}
	aad, err := m.AAD(h.EPK)
	if err != nil {
		return nil, err
	}
	return OpenRaw(key, h.Nonce, ct, []byte(aad))
}
