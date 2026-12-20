package server

import (
	"errors"
	"net/http"
	"os"
	"testing"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
)

// These tests cover phones that meet a roster signed by a parent they have never heard of.

// TestPhoneThatMissedAParent is off while one parent adds a second, who then changes the roster.
func TestPhoneThatMissedAParent(t *testing.T) {
	r := newRig(t, nil)
	ctx := t.Context()
	ds := r.p1.Roster.Devices
	r.check(r.p1.PublishRoster(ctx, ds[0], ds[2])) // parent 1 and child 1
	r.check(r.c1.FetchRoster(ctx))

	r.check(r.p1.PublishRoster(ctx, ds[:3]...)) // parent 1 adds parent 2
	r.p2.Roster, r.p2.Signed = r.p1.Roster, r.p1.Signed
	r.check(r.p2.Login(ctx))
	r.check(r.p2.PublishRoster(ctx, ds...)) // parent 2 adds child 2
	r.restart()
	r.check(r.c1.Login(ctx))
	if err := r.c1.FetchRoster(ctx); err != nil {
		t.Fatal("the phone is cut off from the family:", err)
	}
	if r.c1.Roster.Version != r.p2.Roster.Version {
		t.Errorf("holds version %d, want %d", r.c1.Roster.Version, r.p2.Roster.Version)
	}
	r.check(r.p2.Login(ctx))
	e, _ := r.send(r.p2, r.c1.ID, "queue", map[string]any{"t": "sos.end"})
	if _, err := r.c1.Open(e); err != nil {
		t.Error("refuses what the second parent sends:", err)
	}
}

// TestJoinWhileTheOtherParentChangesTheRoster loses the race between two parents.
func TestJoinWhileTheOtherParentChangesTheRoster(t *testing.T) {
	r := newRig(t, nil)
	ctx := t.Context()
	join := func() (client.Pairing, *client.Phone) {
		t.Helper()
		code, err := r.p1.StartPairing(ctx, "child")
		r.check(err)
		phone, err := client.Scan(ctx, http.DefaultClient, code)
		r.check(err)
		r.check(r.p1.AcceptJoin(ctx, code, "New phone"))
		r.check(r.p2.FetchRoster(ctx))
		return code, phone
	}
	code, phone := join()
	r.check(r.p2.PublishRoster(ctx, r.p2.Roster.Devices...))
	if err := phone.FinishJoin(ctx, code); err != nil {
		t.Fatal("pairing failed because the other parent was quick:", err)
	}
	r.check(phone.FetchRoster(ctx))
	if phone.Roster.Version != r.p2.Roster.Version {
		t.Errorf("holds version %d, want %d", phone.Roster.Version, r.p2.Roster.Version)
	}

	// If the other parent removed the phone again, it is not in the family.
	r.check(r.p1.FetchRoster(ctx))
	code, phone = join()
	r.check(r.p2.PublishRoster(ctx, r.p2.Roster.Devices[:4]...))
	if err := phone.FinishJoin(ctx, code); !errors.Is(err, client.ErrWaiting) {
		t.Error("a phone that was removed again got a roster:", err)
	}
}

// TestBusyFamilyStillPings watches the stream of a phone that only sends. During an SOS it sends
// all the time, and nothing it sends comes back on its own stream.
func TestBusyFamilyStillPings(t *testing.T) {
	const interval = 60 * time.Millisecond
	r := newRig(t, func(r *rig) { r.cfg.PingInterval = interval })
	st := r.stream(r.c1, 0)
	lines := make(chan client.Item)
	go func() {
		defer close(lines)
		for {
			it, err := st.Next()
			if err != nil {
				return
			}
			lines <- it
		}
	}()
	pings, start := 0, time.Now()
	for time.Since(start) < 10*interval {
		r.send(r.c1, "parents", "queue", map[string]any{"t": "sos.location"})
		select {
		case it, ok := <-lines:
			if !ok || it.Type != "ping" {
				t.Fatalf("%+v %v", it, ok)
			}
			pings++
		case <-time.After(interval / 6):
		}
	}
	if pings < 4 {
		t.Errorf("%d pings in ten intervals while the phone was sending", pings)
	}
}

func TestRosterChain(t *testing.T) {
	r := newRig(t, nil)
	ctx := t.Context()
	r.check(r.p2.PublishRoster(ctx, r.devices()...)) // version 3
	for _, p := range r.phones() {
		steps, next, err := p.Rosters(ctx, 0)
		r.check(err)
		if len(steps) != 3 || next != 3 {
			t.Fatalf("%d steps, next %d", len(steps), next)
		}
		if steps, next, err = p.Rosters(ctx, next); err != nil || len(steps) != 0 || next != 3 {
			t.Errorf("after the newest: %d steps, next %d, %v", len(steps), next, err)
		}
	}
	if code, body := r.raw("GET", "/v1/rosters?after=3", r.c1.Token, ""); code != 200 || body != `{"items":[],"next":3}`+"\n" {
		t.Error(code, body)
	}
	for _, bad := range []string{"-1", "x", "1.5"} {
		if code, _ := r.raw("GET", "/v1/rosters?after="+bad, r.c1.Token, ""); code != 400 {
			t.Error(bad, code)
		}
	}
	if code, _ := r.raw("GET", "/v1/rosters", "", ""); code != 401 {
		t.Error("without a session:", code)
	}
	r.check(r.p2.PublishRoster(ctx, r.p2.Roster.Devices[:3]...))
	_, _, err := r.c2.Rosters(ctx, 0)
	r.want(401, err)
}

// TestRemovedParentCannotComeBack lets the relay's own history be used against it: the removed
// parent signs a step after its removal.
func TestRemovedParentCannotComeBack(t *testing.T) {
	r := newRig(t, nil)
	ds := r.p1.Roster.Devices
	sign := func(by *client.Phone, version int64, ds ...protocol.Device) protocol.SignedRoster {
		sr, err := protocol.SignRoster(&protocol.Roster{V: 1, Family: r.p1.Family.ID, Version: version, Devices: ds}, by.ID, by.Sign)
		r.check(err)
		return sr
	}
	steps := []protocol.SignedRoster{sign(r.p1, 3, ds[0], ds[2]), sign(r.p2, 4, ds...)}
	got, n, err := protocol.VerifyChain(r.c1.Roster, steps)
	if !errors.Is(err, protocol.ErrRosterIssuer) || n != 1 || got.Version != 3 {
		t.Errorf("ended at version %d after %d steps: %v", got.Version, n, err)
	}
}

// TestRestoreBeforeTheSecondParent restores a backup from before the other parent joined, while
// the newest roster carries that parent's signature.
func TestRestoreBeforeTheSecondParent(t *testing.T) {
	r := newRig(t, nil)
	ctx := t.Context()
	ds := r.p1.Roster.Devices
	r.check(r.p1.PublishRoster(ctx, ds[0], ds[2]))
	r.check(r.c1.FetchRoster(ctx))
	r.stop()
	backup := t.TempDir()
	r.check(os.CopyFS(backup, os.DirFS(r.dir)))
	r.start()
	for _, p := range r.phones() {
		p.Base = r.ts.URL
	}
	r.check(r.p1.Login(ctx))
	r.check(r.p1.PublishRoster(ctx, ds[:3]...))
	r.p2.Roster, r.p2.Signed = r.p1.Roster, r.p1.Signed
	r.check(r.p2.Login(ctx))
	r.check(r.p2.PublishRoster(ctx, ds...)) // version 5
	r.check(r.p1.FetchRoster(ctx))
	r.check(r.c1.Login(ctx))
	r.check(r.c1.FetchRoster(ctx))

	r.dir = backup
	r.restart()
	r.want(401, r.p2.Login(ctx))
	r.want(401, r.c2.Login(ctx))
	r.check(r.c1.Login(ctx))
	r.check(r.c1.FetchRoster(ctx)) // a child cannot repair the relay, and keeps what it has
	if r.c1.Roster.Version != 5 {
		t.Errorf("the child's phone went back to version %d", r.c1.Roster.Version)
	}
	r.check(r.p1.Login(ctx))
	_, err := r.p1.Call(ctx, "PUT", "/v1/roster", r.p1.Signed, nil)
	r.want(403, err)
	r.check(r.p1.FetchRoster(ctx))
	for _, p := range r.phones()[1:] {
		r.check(p.Login(ctx))
		r.check(p.FetchRoster(ctx))
		if p.Roster.Version != 6 || len(p.Roster.Devices) != 4 {
			t.Errorf("version %d with %d phones", p.Roster.Version, len(p.Roster.Devices))
		}
	}
}
