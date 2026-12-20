package server

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"sync"
	"time"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

const (
	challengeTTL  = 60 * time.Second
	sessionTTL    = time.Hour
	maxPerDevice  = 8
	challengeSize = 32
)

type session struct {
	family, device string
	signPub        string // the key the session was opened with
	expires        time.Time
}

// sessions hands out challenges and tokens. Both live in memory only, so a restart makes
// every phone authenticate again, which it does by itself.
type sessions struct {
	now func() time.Time
	key []byte // authenticates challenges

	mu     sync.Mutex
	tokens map[[sha256.Size]byte]*session // keyed by hash, so a memory dump holds no tokens
	used   map[string]time.Time           // challenges that opened a session, until they expire
}

func newSessions(now func() time.Time) *sessions {
	return &sessions{
		now:    now,
		key:    protocol.RandomBytes(32),
		tokens: map[[sha256.Size]byte]*session{},
		used:   map[string]time.Time{},
	}
}

// A challenge is 8 random bytes, its expiry, and a MAC over both and the names it was issued
// for. The relay therefore stores nothing for callers it does not know, so nobody can fill
// its memory or push out another phone's challenge.
func (s *sessions) mac(head []byte, family, device string) []byte {
	m := hmac.New(sha256.New, s.key)
	m.Write(head)
	m.Write([]byte(family + "\n" + device))
	return m.Sum(nil)[:challengeSize-len(head)]
}

func (s *sessions) challenge(family, device string) (string, time.Time) {
	exp := s.now().Add(challengeTTL)
	head := binary.BigEndian.AppendUint64(protocol.RandomBytes(8), uint64(exp.UnixMilli()))
	return protocol.EncodeB64(append(head, s.mac(head, family, device)...)), exp
}

func (s *sessions) challengeValid(c, family, device string) bool {
	b, err := protocol.DecodeB64(c)
	if err != nil || len(b) != challengeSize {
		return false
	}
	if !hmac.Equal(b[16:], s.mac(b[:16:16], family, device)) {
		return false
	}
	return s.now().UnixMilli() < int64(binary.BigEndian.Uint64(b[8:16]))
}

// open trades a challenge, whose signature the caller has verified, for a token. It returns
// false if the challenge was used before.
func (s *sessions) open(challenge string, ses session) (string, time.Time, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	if _, dup := s.used[challenge]; dup {
		return "", time.Time{}, false
	}
	s.used[challenge] = now.Add(challengeTTL + time.Second)
	ses.expires = now.Add(sessionTTL)
	token := protocol.EncodeB64(protocol.RandomBytes(32))

	// Keep a device to a few tokens, dropping the oldest.
	var oldestKey [sha256.Size]byte
	var oldest *session
	n := 0
	for k, t := range s.tokens {
		if t.family != ses.family || t.device != ses.device {
			continue
		}
		n++
		if oldest == nil || t.expires.Before(oldest.expires) {
			oldestKey, oldest = k, t
		}
	}
	if n >= maxPerDevice {
		delete(s.tokens, oldestKey)
	}
	s.tokens[sha256.Sum256([]byte(token))] = &ses
	return token, ses.expires, true
}

func (s *sessions) lookup(token string) (session, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	ses := s.tokens[sha256.Sum256([]byte(token))]
	if ses == nil || !s.now().Before(ses.expires) {
		return session{}, false
	}
	return *ses, true
}

// rosterChanged drops the sessions of devices that were removed or changed.
func (s *sessions) rosterChanged(old, new *protocol.Roster) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for k, t := range s.tokens {
		if t.family == new.Family && !sameDevice(old, new, t.device) {
			delete(s.tokens, k)
		}
	}
}

func (s *sessions) sweep() {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	for k, t := range s.tokens {
		if !now.Before(t.expires) {
			delete(s.tokens, k)
		}
	}
	for c, exp := range s.used {
		if !now.Before(exp) {
			delete(s.used, c)
		}
	}
}
