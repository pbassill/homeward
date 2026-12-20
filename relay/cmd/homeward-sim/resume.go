package main

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
)

// saved is a simulated family on disk. Its keys protect nothing but test messages.
type saved struct {
	Family, SosID                      string
	FamilyKey, ParentsPriv             []byte
	ParentsPub                         string
	Segment                            []byte
	SosCursor                          int64
	Parent1, Parent2, Child1, Outsider savedPhone
}

type savedPhone struct {
	ID, Role string
	Sign     []byte
	Roster   protocol.SignedRoster
	Cursor   int64
}

func pack(p *client.Phone, cursor int64) (savedPhone, error) {
	k, err := p.Sign.Bytes()
	return savedPhone{p.ID, p.Role, k, p.Signed, cursor}, err
}

func (s *sim) unpack(w savedPhone, fam client.Family) (*client.Phone, error) {
	p, err := client.NewPhone(s.url, w.Role, fam)
	if err != nil {
		return nil, err
	}
	if p.Sign, err = ecdsa.ParseRawPrivateKey(elliptic.P256(), w.Sign); err != nil {
		return nil, err
	}
	p.HTTP, p.ID, p.Signed = s.hc, w.ID, w.Roster
	p.Roster, err = w.Roster.Parse()
	return p, err
}

// save leaves an SOS and a recording on the relay, unread, and writes down who the phones are.
func (s *sim) save(path string) error {
	w := saved{Family: s.parent1.Family.ID, SosID: protocol.NewID(), FamilyKey: s.parent1.Family.Key,
		ParentsPriv: s.parent1.Family.ParentsPriv.Bytes(), ParentsPub: s.parent1.Family.ParentsPub,
		Segment: protocol.RandomBytes(50_000)}
	for _, x := range []struct {
		p  *client.Phone
		to *savedPhone
	}{{s.parent1, &w.Parent1}, {s.parent2, &w.Parent2}, {s.child1, &w.Child1}, {s.child2, &w.Outsider}} {
		cursor := int64(0)
		if x.p != s.child2 { // which was removed
			if err := x.p.FetchRoster(s.ctx); err != nil {
				return err
			}
			for {
				items, next, err := x.p.Page(s.ctx, cursor, 200)
				if err != nil {
					return err
				}
				if cursor = next; len(items) == 0 {
					break
				}
			}
		}
		var err error
		if *x.to, err = pack(x.p, cursor); err != nil {
			return err
		}
	}
	now := time.Now().UnixMilli()
	_, r, err := s.child1.Send(s.ctx, "parents", "queue",
		map[string]any{"t": "sos.start", "sosId": w.SosID, "startedAt": now, "loc": nil, "drill": true})
	if err != nil {
		return err
	}
	w.SosCursor = r.Cursor
	frame, err := s.child1.SealMedia(w.SosID, "audio", 0, now, w.Segment)
	if err != nil {
		return err
	}
	if _, err := s.child1.PutMedia(s.ctx, client.MediaPath(w.SosID, "audio", 0), now, bytes.NewReader(frame)); err != nil {
		return err
	}
	b, err := json.Marshal(w)
	if err != nil {
		return err
	}
	if err := os.WriteFile(path, b, 0o600); err != nil {
		return err
	}
	s.ok("left an unread SOS with a recording")
	return nil
}

// resume expects the relay to know the same phones and to hold the SOS they have not read.
func (s *sim) resume(path string) error {
	b, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	var w saved
	if err := json.Unmarshal(b, &w); err != nil {
		return err
	}
	priv, err := ecdh.P256().NewPrivateKey(w.ParentsPriv)
	if err != nil {
		return err
	}
	if err := s.health(); err != nil {
		return err
	}
	fam := client.Family{ID: w.Family, Key: w.FamilyKey, ParentsPub: w.ParentsPub, ParentsPriv: priv}
	s.streams, s.cursors = map[*client.Phone]*client.Stream{}, map[*client.Phone]int64{}
	for _, x := range []struct {
		w savedPhone
		p **client.Phone
	}{{w.Parent1, &s.parent1}, {w.Parent2, &s.parent2}, {w.Child1, &s.child1}, {w.Outsider, &s.child2}} {
		p, err := s.unpack(x.w, fam)
		if err != nil {
			return err
		}
		*x.p, s.cursors[p] = p, x.w.Cursor
	}
	if err := s.child2.Login(s.ctx); want(err, 401) != nil {
		return fmt.Errorf("the removed phone is back: %v", err)
	}
	for _, p := range []*client.Phone{s.parent1, s.parent2, s.child1} {
		version := p.Roster.Version
		if err := p.Login(s.ctx); err != nil {
			return fmt.Errorf("a phone of the old family is locked out: %w", err)
		}
		if err := p.FetchRoster(s.ctx); err != nil {
			return err
		}
		if p.Roster.Version != version {
			return fmt.Errorf("the roster went from version %d to %d", version, p.Roster.Version)
		}
		if steps, _, err := p.Rosters(s.ctx, 0); err != nil || len(steps) < 2 {
			return fmt.Errorf("the roster chain has %d steps (%v)", len(steps), err)
		}
		if err := s.openOne(p); err != nil {
			return err
		}
	}
	s.ok("the same phones log in again and find the same roster; the removed one does not")
	for _, p := range []*client.Phone{s.parent1, s.parent2} {
		m, err := s.expect(p, s.child1, "sos.start", false)
		if err != nil {
			return err
		}
		if m["sosId"] != w.SosID || s.cursors[p] != w.SosCursor {
			return errors.New("not the SOS that was left")
		}
	}
	items, _, err := s.parent2.ListMedia(s.ctx, w.SosID, 0)
	if err != nil || len(items) != 1 {
		return fmt.Errorf("%d segments left, %v", len(items), err)
	}
	if got, err := s.parent2.FetchMedia(s.ctx, w.SosID, items[0]); err != nil || !bytes.Equal(got, w.Segment) {
		return fmt.Errorf("the recording is not what was left (%v)", err)
	}
	s.ok("the SOS from before reached both parents, with its recording")
	if _, _, err := s.parent1.Send(s.ctx, s.child1.ID, "queue",
		map[string]any{"t": "sos.end", "sosId": w.SosID, "endedAt": time.Now().UnixMilli()}); err != nil {
		return err
	}
	if _, err := s.expect(s.child1, s.parent1, "sos.end", false); err != nil {
		return err
	}
	s.ok("a parent ended it")
	return nil
}
