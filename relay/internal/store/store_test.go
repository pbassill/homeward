package store

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
)

type clock struct {
	mu sync.Mutex
	t  time.Time
	up time.Duration
}

func (c *clock) now() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return c.t }
func (c *clock) add(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
	c.up += d
}

// set changes the host's clock without any time passing.
func (c *clock) set(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}
func (c *clock) uptime() time.Duration { c.mu.Lock(); defer c.mu.Unlock(); return c.up }

type rig struct {
	t              *testing.T
	dir            string
	opt            Options
	clock          *clock
	st             *Store
	f              *Family
	p1, p2, c1, c2 *client.Phone
	devices        []protocol.Device
	signed         protocol.SignedRoster
}

func must[T any](t *testing.T, v T, err error) T {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func newRig(t *testing.T, maxBytes int64) *rig {
	t.Helper()
	ck := &clock{t: time.UnixMilli(1_760_000_000_000)}
	r := &rig{t: t, dir: t.TempDir(), clock: ck, opt: Options{Now: ck.now, Uptime: ck.uptime, MaxBytes: maxBytes}}
	fam, err := client.NewFamily()
	if err != nil {
		t.Fatal(err)
	}
	for _, x := range []struct {
		p    **client.Phone
		role string
	}{{&r.p1, "parent"}, {&r.p2, "parent"}, {&r.c1, "child"}, {&r.c2, "child"}} {
		p, err := client.NewPhone("", x.role, fam)
		*x.p = must(t, p, err)
		d, err := p.Device("Test phone")
		r.devices = append(r.devices, must(t, d, err))
	}
	r.p1.Roster = r.p1.NextRoster(r.devices...)
	sr, err := protocol.SignRoster(r.p1.Roster, r.p1.ID, r.p1.Sign)
	r.signed = must(t, sr, err)
	r.open()
	f, err := r.st.Create(r.signed)
	r.f = must(t, f, err)
	return r
}

func (r *rig) open() {
	r.t.Helper()
	st, err := Open(r.dir, r.opt)
	r.st = must(r.t, st, err)
	r.t.Cleanup(func() { st.Close() })
}

func (r *rig) reopen() {
	r.t.Helper()
	r.st.Close()
	r.open()
	if r.f = r.st.Family(r.p1.Family.ID); r.f == nil {
		r.t.Fatal("family is gone after a restart")
	}
}

func (r *rig) seal(p *client.Phone, to, retain string, size int) *protocol.Envelope {
	r.t.Helper()
	e, err := p.Seal(to, retain, map[string]any{"t": "test", "pad": strings.Repeat("x", size)})
	return must(r.t, e, err)
}

func (r *rig) post(p *client.Phone, to, retain string, size int) Receipt {
	r.t.Helper()
	rc, err := r.f.Post(r.seal(p, to, retain, size))
	return must(r.t, rc, err)
}

func (r *rig) after(p *client.Phone, after int64) []Item {
	r.t.Helper()
	var all []Item
	for {
		items, next, err := r.f.After(p.ID, protocol.SignPub(p.Sign), after, 7)
		if err != nil {
			r.t.Fatal(err)
		}
		if len(items) == 0 {
			return all
		}
		all, after = append(all, items...), next
	}
}

func (r *rig) logPath() string {
	hex, _ := protocol.IDHex(r.p1.Family.ID)
	return filepath.Join(r.dir, "families", hex, "log")
}

func (r *rig) putMedia(p *client.Phone, sos string, seq int64, data []byte) (bool, error) {
	return r.putTrack(p, sos, "av", seq, data)
}

func (r *rig) putTrack(p *client.Phone, sos, track string, seq int64, data []byte) (bool, error) {
	m := protocol.MediaMeta{Family: r.p1.Family.ID, Device: p.ID, SosID: sos, Track: track, Seq: seq, StartedAt: 5}
	hash := sha256.Sum256(data)
	up, stored, err := r.f.BeginMedia(m, int64(len(data)))
	if err != nil {
		return false, err
	}
	if stored != nil {
		if stored.Same(m.StartedAt, hash) {
			return true, nil
		}
		return false, ErrSegmentConflict
	}
	defer up.Abort()
	if _, err := up.Write(data); err != nil {
		return false, err
	}
	return up.Commit(hash)
}

func TestDeliveryAndRestart(t *testing.T) {
	r := newRig(t, 0)
	all := r.post(r.p1, "all", "queue", 10)
	kids := r.post(r.p2, "children", "queue", 10)
	one := r.post(r.p1, r.c1.ID, "queue", 10)
	up := r.post(r.c1, "parents", "queue", 10)
	if !(all.Cursor < kids.Cursor && kids.Cursor < one.Cursor && one.Cursor < up.Cursor) {
		t.Fatal("cursors do not rise")
	}
	check := func() {
		t.Helper()
		for _, c := range []struct {
			p    *client.Phone
			want []int64
		}{{r.p1, []int64{up.Cursor}}, {r.p2, []int64{all.Cursor, up.Cursor}},
			{r.c1, []int64{all.Cursor, kids.Cursor, one.Cursor}}, {r.c2, []int64{all.Cursor, kids.Cursor}}} {
			var got []int64
			for _, it := range r.after(c.p, 0) {
				got = append(got, it.Cursor)
			}
			if !slices.Equal(got, c.want) {
				t.Errorf("got %v, want %v", got, c.want)
			}
		}
	}
	check()
	r.reopen()
	check()
	if next := r.post(r.p1, "all", "queue", 10); next.Cursor <= up.Cursor {
		t.Errorf("cursor fell from %d to %d after a restart", up.Cursor, next.Cursor)
	}
	if _, _, err := r.f.After(protocol.NewID(), "", 0, 1); !errors.Is(err, ErrNotMember) {
		t.Error(err)
	}
}

func TestCursorNeverFallsWhenEverythingExpires(t *testing.T) {
	r := newRig(t, 0)
	// Several in one millisecond push the cursor ahead of the clock.
	var last Receipt
	for range 50 {
		last = r.post(r.p1, "all", "queue", 1)
	}
	r.clock.add(8 * 24 * time.Hour)
	r.st.Sweep()
	r.clock.set(-8 * 24 * time.Hour) // and now the clock is set back
	r.reopen()
	if got := r.after(r.c1, 0); len(got) != 0 {
		t.Fatalf("%d expired envelopes are back", len(got))
	}
	if next := r.post(r.p1, "all", "queue", 1); next.Cursor <= last.Cursor {
		t.Errorf("cursor fell from %d to %d", last.Cursor, next.Cursor)
	}
}

func TestCursorAheadOfStore(t *testing.T) {
	r := newRig(t, 0)
	rc := r.post(r.p1, "all", "queue", 1)
	items, next, err := r.f.After(r.c1.ID, protocol.SignPub(r.c1.Sign), rc.Cursor+1000, 10)
	if err != nil || len(items) != 1 || next != rc.Cursor {
		t.Errorf("a phone ahead of the relay must get everything again: %d items, next %d, %v", len(items), next, err)
	}
}

func TestIdempotent(t *testing.T) {
	r := newRig(t, 0)
	old := r.seal(r.c1, "parents", "latest:location", 1)
	first := must1(t)(r.f.Post(old))
	r.clock.add(time.Minute)
	newer := must1(t)(r.f.Post(r.seal(r.c1, "parents", "latest:location", 2)))
	check := func() {
		t.Helper()
		// The retry of a replaced envelope must not bring the older location back.
		again := must1(t)(r.f.Post(old))
		if !again.Duplicate || again.Cursor != first.Cursor || again.ReceivedAt != first.ReceivedAt {
			t.Errorf("%+v, want %+v", again, first)
		}
		got := r.after(r.p1, 0)
		if len(got) != 1 || got[0].Cursor != newer.Cursor {
			t.Errorf("got %+v", got)
		}
	}
	check()
	r.reopen()
	check()
	r.f.mu.Lock()
	err := r.f.compact()
	r.f.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	check()
	r.reopen()
	check()

	// The same id from another phone is not a retry.
	stolen := r.seal(r.c2, "parents", "queue", 1)
	stolen.ID = old.ID
	eph, _ := protocol.NewECDH()
	if err := stolen.SealP(r.c2.Family.ParentsPub, eph, protocol.RandomBytes(12), []byte("{}")); err != nil {
		t.Fatal(err)
	}
	if err := stolen.SignWith(r.c2.Sign); err != nil {
		t.Fatal(err)
	}
	if _, err := r.f.Post(stolen); !errors.Is(err, ErrIDConflict) {
		t.Error(err)
	}
}

func must1(t *testing.T) func(Receipt, error) Receipt {
	return func(r Receipt, err error) Receipt { t.Helper(); return must(t, r, err) }
}

func TestLatestSlots(t *testing.T) {
	r := newRig(t, 0)
	r.post(r.p1, r.c1.ID, "latest:policy", 1)
	a := r.post(r.p1, r.c1.ID, "latest:policy", 1)
	b := r.post(r.p1, r.c2.ID, "latest:policy", 1) // another addressee is another slot
	c := r.post(r.p2, r.c1.ID, "latest:policy", 1) // and so is another sender
	d := r.post(r.p1, r.c1.ID, "latest:other", 1)
	for range 2 {
		got := r.after(r.c1, 0)
		if len(got) != 3 || got[0].Cursor != a.Cursor || got[1].Cursor != c.Cursor || got[2].Cursor != d.Cursor {
			t.Errorf("%+v", got)
		}
		if got := r.after(r.c2, 0); len(got) != 1 || got[0].Cursor != b.Cursor {
			t.Errorf("%+v", got)
		}
		r.reopen()
	}
	r.clock.add(365 * 24 * time.Hour)
	r.st.Sweep()
	if got := r.after(r.c2, 0); len(got) != 1 {
		t.Error("the latest policy expired")
	}
	for i := range maxSlotsPerDevice - 1 {
		r.post(r.c1, "parents", "latest:s"+strings.Repeat("a", i+1), 1)
	}
	r.post(r.c1, "parents", "latest:last", 1)
	if _, err := r.f.Post(r.seal(r.c1, "parents", "latest:toomany", 1)); !errors.Is(err, ErrTooManySlots) {
		t.Error(err)
	}
	r.post(r.c1, "parents", "latest:last", 1) // replacing still works
}

func TestExpiry(t *testing.T) {
	r := newRig(t, 0)
	r.post(r.p1, "all", "queue", 1)
	sos := protocol.NewID()
	if _, err := r.putMedia(r.c1, sos, 0, []byte("segment")); err != nil {
		t.Fatal(err)
	}
	r.clock.add(7*24*time.Hour - time.Second)
	if len(r.after(r.c1, 0)) != 1 {
		t.Error("expired too early")
	}
	r.clock.add(time.Second)
	if len(r.after(r.c1, 0)) != 0 {
		t.Error("expired envelope delivered before the sweep")
	}
	if items, _ := r.f.ListMedia(sos, 0, 10); len(items) != 1 {
		t.Error("media expired with the queue")
	}
	r.clock.add(23 * 24 * time.Hour)
	if items, _ := r.f.ListMedia(sos, 0, 10); len(items) != 0 {
		t.Error("expired media listed before the sweep")
	}
	r.st.Sweep()
	if files, _ := os.ReadDir(filepath.Join(filepath.Dir(r.logPath()), "media")); len(files) != 0 {
		t.Error("expired media still on disk")
	}
	if info, _ := os.Stat(r.logPath()); info.Size() > 300 {
		t.Errorf("expired envelope still in the log: %d bytes", info.Size())
	}
}

func TestDamagedLog(t *testing.T) {
	setup := func(t *testing.T) (*rig, []Receipt, []byte) {
		r := newRig(t, 0)
		var rs []Receipt
		for range 3 {
			rs = append(rs, r.post(r.p1, "all", "queue", 100))
			r.clock.add(time.Second)
		}
		r.st.Close()
		b, err := os.ReadFile(r.logPath())
		return r, rs, must(t, b, err)
	}
	verify := func(t *testing.T, r *rig, last Receipt, want ...Receipt) {
		t.Helper()
		for range 2 { // the second time shows the repair lasted
			r.reopen()
			got := r.after(r.c1, 0)
			if len(got) != len(want) {
				t.Fatalf("%d envelopes, want %d", len(got), len(want))
			}
			for i := range want {
				if got[i].Cursor != want[i].Cursor {
					t.Errorf("envelope %d: cursor %d, want %d", i, got[i].Cursor, want[i].Cursor)
				}
			}
			next := r.post(r.p1, "all", "queue", 1)
			if next.Cursor <= last.Cursor {
				t.Errorf("cursor %d reused", next.Cursor)
			}
			want = append(want, next)
		}
	}
	t.Run("every truncation of the last record", func(t *testing.T) {
		r, rs, b := setup(t)
		lastLine := bytes.LastIndexByte(b[:len(b)-1], '\n') + 1
		for _, n := range []int{lastLine, lastLine + 1, lastLine + 9, lastLine + 200, len(b) - 2, len(b) - 1} {
			if err := os.WriteFile(r.logPath(), b[:n], 0o600); err != nil {
				t.Fatal(err)
			}
			r.reopen()
			if got := r.after(r.c1, 0); len(got) != 2 || got[1].Cursor != rs[1].Cursor {
				t.Errorf("cut at %d: %d envelopes", n, len(got))
			}
			r.st.Close()
		}
		if err := os.WriteFile(r.logPath(), b[:len(b)-5], 0o600); err != nil {
			t.Fatal(err)
		}
		verify(t, r, rs[2], rs[0], rs[1])
	})
	t.Run("zeros at the end", func(t *testing.T) {
		r, rs, b := setup(t)
		os.WriteFile(r.logPath(), append(b, make([]byte, 5000)...), 0o600)
		verify(t, r, rs[2], rs...)
	})
	t.Run("flipped byte in the last record", func(t *testing.T) {
		r, rs, b := setup(t)
		b[len(b)-40] ^= 1
		os.WriteFile(r.logPath(), b, 0o600)
		verify(t, r, rs[2], rs[0], rs[1])
	})
	t.Run("flipped byte in the middle", func(t *testing.T) {
		r, rs, b := setup(t)
		b[bytes.IndexByte(b, '\n')+50] ^= 1
		os.WriteFile(r.logPath(), b, 0o600)
		verify(t, r, rs[2], rs[0], rs[2])
	})
	t.Run("log missing", func(t *testing.T) {
		r, rs, _ := setup(t)
		os.Remove(r.logPath())
		verify(t, r, rs[2])
	})
	t.Run("roster unreadable", func(t *testing.T) {
		r, _, _ := setup(t)
		os.WriteFile(filepath.Join(filepath.Dir(r.logPath()), "roster.json"), []byte("{"), 0o600)
		if st, err := Open(r.dir, r.opt); err == nil {
			st.Close()
			t.Error("started without the family")
		}
	})
	t.Run("creation interrupted", func(t *testing.T) {
		r, _, _ := setup(t)
		os.Remove(filepath.Join(filepath.Dir(r.logPath()), "roster.json"))
		r.open()
		if r.st.Family(r.p1.Family.ID) != nil {
			t.Error("family without a roster")
		}
		f, err := r.st.Create(r.signed)
		must(t, f, err)
	})
}

func TestCompaction(t *testing.T) {
	r := newRig(t, 0)
	keep := r.post(r.p1, "all", "queue", 10)
	sos := protocol.NewID()
	if _, err := r.putMedia(r.c1, sos, 3, []byte("segment")); err != nil {
		t.Fatal(err)
	}
	var last Receipt
	for range 60 { // about 80 kB each, so the log would reach 5 MB without compaction
		last = r.post(r.p1, "parents", "latest:x", 60_000)
	}
	if info, _ := os.Stat(r.logPath()); info.Size() > 3<<20 {
		t.Errorf("log has grown to %d bytes", info.Size())
	}
	for range 2 {
		if got := r.after(r.p2, 0); len(got) != 2 || got[0].Cursor != keep.Cursor || got[1].Cursor != last.Cursor {
			t.Fatalf("%d envelopes", len(got))
		}
		items, _ := r.f.ListMedia(sos, 0, 10)
		if len(items) != 1 || items[0].Seq != 3 || items[0].Device != r.c1.ID || items[0].StartedAt != 5 {
			t.Errorf("%+v", items)
		}
		r.reopen()
	}
}

func TestRosterChange(t *testing.T) {
	r := newRig(t, 0)
	r.post(r.c2, "parents", "latest:location", 1)
	r.post(r.p1, r.c2.ID, "latest:policy", 1)
	r.post(r.c2, "parents", "queue", 1)
	kept := r.post(r.c1, "parents", "queue", 1)
	next := func(by *client.Phone, version int64, ds ...protocol.Device) protocol.SignedRoster {
		sr, err := protocol.SignRoster(&protocol.Roster{V: 1, Family: r.p1.Family.ID, Version: version, Devices: ds}, by.ID, by.Sign)
		return must(t, sr, err)
	}
	if _, err := r.f.PutRoster(next(r.c1, 2, r.devices...)); !errors.Is(err, protocol.ErrRosterIssuer) {
		t.Error("signed by a child:", err)
	}
	sr := next(r.p2, 2, r.devices[:3]...)
	for i, want := range []bool{true, false} {
		if changed, err := r.f.PutRoster(sr); err != nil || changed != want {
			t.Errorf("call %d: changed %v, %v", i, changed, err)
		}
	}
	if _, err := r.f.PutRoster(r.signed); !errors.Is(err, protocol.ErrStaleRoster) {
		t.Error("rollback:", err)
	}
	for range 2 {
		if _, err := r.f.Post(r.seal(r.c2, "parents", "queue", 1)); !errors.Is(err, ErrNotMember) {
			t.Error("removed phone can post:", err)
		}
		if _, _, err := r.f.After(r.c2.ID, protocol.SignPub(r.c2.Sign), 0, 1); !errors.Is(err, ErrNotMember) {
			t.Error("removed phone can read:", err)
		}
		if _, err := r.f.Post(r.seal(r.p1, r.c2.ID, "queue", 1)); !errors.Is(err, ErrUnknownRecipient) {
			t.Error("posted to a removed phone:", err)
		}
		if got := r.after(r.p1, 0); len(got) != 1 || got[0].Cursor != kept.Cursor {
			t.Errorf("want only the other child's envelope: %+v", got)
		}
		r.reopen()
	}
	if _, err := r.putMedia(r.c2, protocol.NewID(), 0, []byte("x")); !errors.Is(err, ErrNotMember) {
		t.Error(err)
	}
	if _, err := r.putMedia(r.p1, protocol.NewID(), 0, []byte("x")); !errors.Is(err, protocol.ErrForbidden) {
		t.Error(err)
	}
}

func TestMedia(t *testing.T) {
	r := newRig(t, 0)
	sos := protocol.NewID()
	for i := range int64(5) {
		if exists, err := r.putMedia(r.c1, sos, i, []byte{byte(i), 1, 2}); err != nil || exists {
			t.Fatal(exists, err)
		}
	}
	if exists, err := r.putMedia(r.c1, sos, 0, []byte{0, 1, 2}); err != nil || !exists {
		t.Error("second upload of the same segment:", exists, err)
	}
	if _, err := r.putMedia(r.c1, sos, 0, []byte("other")); !errors.Is(err, ErrSegmentConflict) {
		t.Error("another segment under the same number:", err)
	}
	for range 2 {
		items, next := r.f.ListMedia(sos, 0, 3)
		rest, _ := r.f.ListMedia(sos, next, 3)
		if len(items) != 3 || len(rest) != 2 || rest[1].Seq != 4 {
			t.Errorf("%+v %+v", items, rest)
		}
		f, size, err := r.f.OpenMedia(sos, r.c1.ID, "av", 2)
		if err != nil {
			t.Fatal(err)
		}
		b := make([]byte, 10)
		n, _ := f.Read(b)
		f.Close()
		if size != 3 || !bytes.Equal(b[:n], []byte{2, 1, 2}) {
			t.Errorf("%d %v", size, b[:n])
		}
		r.reopen()
	}

	// A deleted segment's file that could not be removed.
	stray := r.f.mediaPath(12345)
	os.WriteFile(stray, []byte("x"), 0o600)
	// A missing file must not be listed, so that the phone can send it again.
	items, _ := r.f.ListMedia(sos, 0, 10)
	os.Remove(r.f.mediaPath(items[1].Index))
	r.reopen()
	if _, err := os.Stat(stray); err == nil {
		t.Error("stray file kept")
	}
	if items, _ := r.f.ListMedia(sos, 0, 10); len(items) != 4 {
		t.Errorf("%d segments listed", len(items))
	}
	if exists, err := r.putMedia(r.c1, sos, 1, []byte("again")); err != nil || exists {
		t.Error(exists, err)
	}

	// Deleting while somebody downloads must work on Windows too.
	open, _, err := r.f.OpenMedia(sos, r.c1.ID, "av", 2)
	if err != nil {
		t.Fatal(err)
	}
	if err := r.f.DeleteMedia(sos); err != nil {
		t.Fatal(err)
	}
	open.Close()
	r.st.Sweep()
	if files, _ := os.ReadDir(filepath.Dir(stray)); len(files) != 0 {
		t.Errorf("%d files left", len(files))
	}
	r.reopen()
	if items, _ := r.f.ListMedia(sos, 0, 10); len(items) != 0 {
		t.Error("deleted media is back")
	}
	if r.f.mediaBytes != 0 {
		t.Errorf("%d bytes still counted", r.f.mediaBytes)
	}
}

func TestUploadBounds(t *testing.T) {
	r := newRig(t, 0)
	m := protocol.MediaMeta{Family: r.p1.Family.ID, Device: r.c1.ID, SosID: protocol.NewID(), Track: "av"}
	up, _, err := r.f.BeginMedia(m, 4)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := up.Write([]byte("12345")); !errors.Is(err, ErrFull) {
		t.Error("wrote more than was reserved:", err)
	}
	up.Abort()
	up.Abort()
	if r.f.mediaBytes != 0 {
		t.Errorf("reservation leaked: %d", r.f.mediaBytes)
	}
	if files, _ := os.ReadDir(filepath.Join(r.f.dir, "tmp")); len(files) != 0 {
		t.Error("temporary file left")
	}
}

// TestByteCap walks through the promises in the comment on budgets.
func TestByteCap(t *testing.T) {
	const limit = 1_600_000
	r := newRig(t, limit)
	mediaMax, queueMax, latestMax := r.opt.budgets()
	if mediaMax != 1_400_000 || queueMax != 150_000 || latestMax != 50_000 {
		t.Fatal(mediaMax, queueMax, latestMax)
	}
	fill := func(p *client.Phone, to string) (n int) {
		t.Helper()
		for ; ; n++ {
			if _, err := r.f.Post(r.seal(p, to, "queue", 600)); errors.Is(err, ErrFull) {
				return n
			} else if err != nil {
				t.Fatal(err)
			}
			if n > 1000 {
				t.Fatal("never full")
			}
		}
	}

	// Media fills its budget and no more.
	sos := protocol.NewID()
	var seq int64
	for ; ; seq++ {
		_, err := r.putMedia(r.c1, sos, seq, make([]byte, 50_000))
		if errors.Is(err, ErrFull) {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
	}
	if seq != 11 { // half of the budget less what is left for sound, and each counts 4,096 bytes more
		t.Errorf("stored %d segments of 50,000, want 11", seq)
	}

	// Every phone except one fills whatever it can.
	policy := r.post(r.p1, r.c1.ID, "latest:policy", 600)
	if n := fill(r.c1, "parents"); n < 20 {
		t.Errorf("child stored only %d", n)
	}
	if n := fill(r.p1, r.c1.ID); n < 20 { // might be sos.end, so it is never given up
		t.Errorf("parent stored only %d", n)
	}
	fill(r.p2, "parents")
	for i := range maxSlotsPerDevice {
		r.f.Post(r.seal(r.c1, "parents", "latest:s"+strings.Repeat("a", i+1), 2000))
	}
	if r.f.latestBytes > latestMax {
		t.Errorf("latest envelopes use %d", r.f.latestBytes)
	}
	// The last one still has room for a whole SOS.
	if n := fill(r.c2, "parents"); n < 20 {
		t.Errorf("the other child's SOS got room for only %d envelopes", n)
	}
	if used := r.f.envBytes + r.f.mediaBytes; used > limit {
		t.Errorf("used %d of %d", used, limit)
	}

	for range 2 {
		if items, _ := r.f.ListMedia(sos, 0, 100); len(items) != 11 {
			t.Errorf("%d recordings left", len(items))
		}
		if got := r.after(r.c1, 0); got[0].Cursor != policy.Cursor {
			t.Error("the policy was given up")
		}
		env, media := r.f.envBytes, r.f.mediaBytes
		r.reopen() // the counters must agree after a restart
		if env != r.f.envBytes || media != r.f.mediaBytes {
			t.Errorf("after a restart: envelopes %d then %d, media %d then %d", env, r.f.envBytes, media, r.f.mediaBytes)
		}
	}
}

func TestBroadcastsGiveWay(t *testing.T) {
	r := newRig(t, 1_600_000) // queue 150,000, share 37,500
	end := r.post(r.p1, r.c1.ID, "queue", 600)
	other := r.post(r.p2, "children", "queue", 600)
	first := r.post(r.p1, "all", "queue", 600)
	var last Receipt
	for range 100 {
		last = r.post(r.p1, "all", "queue", 600)
	}
	for range 2 {
		// Parent 1 used up its share, so its own oldest broadcasts went, and nothing else.
		got := r.after(r.c1, 0)
		if got[0].Cursor != end.Cursor || got[1].Cursor != other.Cursor || got[2].Cursor == first.Cursor ||
			got[len(got)-1].Cursor != last.Cursor || len(got) < 20 || len(got) > 60 {
			t.Errorf("%d envelopes left, first broadcast %d", len(got), first.Cursor)
		}
		if n := r.f.queueBytes[r.p1.ID]; n > r.f.share() {
			t.Errorf("parent 1 holds %d", n)
		}
		r.reopen()
	}

	// With a smaller cap the whole budget is short, and then anybody's broadcasts may go.
	for range 30 {
		r.post(r.p2, "children", "queue", 600)
	}
	r.opt.MaxBytes = 400_000 // queue 37,500, share 9,375
	r.reopen()
	before := len(r.after(r.c1, 0))
	sos := r.post(r.c2, "parents", "queue", 600)
	got := r.after(r.c1, 0)
	if len(got) >= before || got[0].Cursor != end.Cursor {
		t.Errorf("%d then %d envelopes", before, len(got))
	}
	if mine := r.after(r.p1, 0); mine[len(mine)-1].Cursor != sos.Cursor {
		t.Error("SOS lost")
	}
	// When giving everything up would still not be enough, nothing is given up.
	if _, err := r.f.Post(r.seal(r.p1, "all", "queue", 20_000)); !errors.Is(err, ErrFull) {
		t.Error(err)
	}
	if len(r.after(r.c1, 0)) != len(got) {
		t.Error("gave up broadcasts for nothing")
	}
}

func TestDirectoryMustMatchRoster(t *testing.T) {
	r := newRig(t, 0)
	r.st.Close()
	dir := filepath.Dir(r.logPath())
	if err := os.Rename(dir, filepath.Join(filepath.Dir(dir), strings.Repeat("0", 32))); err != nil {
		t.Fatal(err)
	}
	if st, err := Open(r.dir, r.opt); err == nil {
		st.Close()
		t.Error("opened a family under another name")
	}
}

func TestStoredEnvelopeIsUnchanged(t *testing.T) {
	r := newRig(t, 0)
	e := r.seal(r.c1, "parents", "queue", 5)
	must1(t)(r.f.Post(e))
	r.reopen()
	var got protocol.Envelope
	if err := json.Unmarshal(r.after(r.p2, 0)[0].Envelope, &got); err != nil || got != *e {
		t.Errorf("%+v, want %+v (%v)", got, *e, err)
	}
}

func TestConcurrentPosts(t *testing.T) {
	r := newRig(t, 0)
	var wg sync.WaitGroup
	for _, p := range []*client.Phone{r.p1, r.p2} {
		var envs []*protocol.Envelope
		for range 25 {
			envs = append(envs, r.seal(p, "children", "queue", 10))
		}
		wg.Go(func() {
			for _, e := range envs {
				if _, err := r.f.Post(e); err != nil {
					t.Error(err)
				}
			}
		})
	}
	wg.Wait()
	got := r.after(r.c1, 0)
	if len(got) != 50 {
		t.Fatalf("%d envelopes", len(got))
	}
	for i := 1; i < len(got); i++ {
		if got[i].Cursor <= got[i-1].Cursor {
			t.Fatal("cursors are not unique and rising")
		}
	}
}

// TestRestoredBackup checks that phones which are ahead of a restored relay still get what
// arrives after the restore.
func TestRestoredBackup(t *testing.T) {
	r := newRig(t, 0)
	r.post(r.p1, "all", "queue", 1)
	r.st.Close()
	backup, err := os.ReadFile(r.logPath())
	must(t, backup, err)
	r.reopen()
	var seen Receipt
	for range 20 {
		r.clock.add(time.Minute)
		seen = r.post(r.p1, "all", "queue", 1)
	}
	r.st.Close()
	if err := os.WriteFile(r.logPath(), backup, 0o600); err != nil {
		t.Fatal(err)
	}
	r.reopen()
	r.clock.add(time.Minute)
	sos := r.post(r.c2, "parents", "queue", 1)
	if got := r.after(r.p2, seen.Cursor); len(got) != 1 || got[0].Cursor != sos.Cursor {
		t.Errorf("phone at cursor %d missed the envelope at %d", seen.Cursor, sos.Cursor)
	}
}
