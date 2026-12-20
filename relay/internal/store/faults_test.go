package store

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
)

// These tests cover what a stolen phone, a wrong clock or a failing disk could do to an SOS.

const day = 24 * time.Hour

func (r *rig) putRoster(version int64, devices ...protocol.Device) {
	r.t.Helper()
	sr, err := protocol.SignRoster(&protocol.Roster{V: 1, Family: r.p1.Family.ID, Version: version, Devices: devices},
		r.p1.ID, r.p1.Sign)
	must(r.t, sr, err)
	if _, err := r.f.PutRoster(sr); err != nil {
		r.t.Fatal(err)
	}
}

func (r *rig) newChild() (*client.Phone, protocol.Device) {
	r.t.Helper()
	p, err := client.NewPhone("", "child", r.p1.Family)
	must(r.t, p, err)
	d, err := p.Device("New phone")
	return p, must(r.t, d, err)
}

// fillMedia uploads segments, each under a new sosId, until the relay refuses.
func (r *rig) fillMedia(p *client.Phone, size int) (n int) {
	r.t.Helper()
	for ; ; n++ {
		_, err := r.putMedia(p, protocol.NewID(), 0, make([]byte, size))
		if errors.Is(err, ErrFull) {
			return n
		}
		if err != nil {
			r.t.Fatal(err)
		}
		if n > 10_000 {
			r.t.Fatal("never full")
		}
	}
}

func (r *rig) mediaFiles() []string {
	files, _ := filepath.Glob(filepath.Join(filepath.Dir(r.logPath()), "media", "*"))
	return files
}

func TestMediaIsShared(t *testing.T) {
	r := newRig(t, 16_000_000) // 14,000,000 for media
	if n := r.fillMedia(r.c1, 50_000); n < 100 {
		t.Errorf("one child got room for only %d segments", n)
	}
	// The other child can still record, right away and after the first phone was replaced.
	if _, err := r.putMedia(r.c2, protocol.NewID(), 0, make([]byte, 1000)); err != nil {
		t.Error("the other child's recording was refused:", err)
	}
	p, d := r.newChild()
	r.putRoster(2, r.devices[0], r.devices[1], r.devices[3], d)
	r.fillMedia(p, 50_000)
	if n := r.fillMedia(r.c2, 50_000); n < 60 {
		t.Errorf("after two phones filled up, the remaining child got room for %d segments", n)
	}
	if n := r.f.mediaBytes; n > 14_000_000 {
		t.Errorf("%d bytes used", n)
	}
}

// TestVideoLeavesRoomForSound: sound is far smaller than video, and may be all that tells a parent
// what is happening. It must still be stored when video has used up its room.
func TestVideoLeavesRoomForSound(t *testing.T) {
	r := newRig(t, 16_000_000)
	sound := func(p *client.Phone) (n int64) {
		t.Helper()
		for sos := protocol.NewID(); ; n++ {
			if _, err := r.putTrack(p, sos, "audio", n, make([]byte, 5_000)); errors.Is(err, ErrFull) {
				return n
			} else if err != nil {
				t.Fatal(err)
			}
		}
	}
	// Both children record until their video is refused, and neither has sent any sound yet.
	first, second := r.fillMedia(r.c1, 50_000), r.fillMedia(r.c2, 50_000)
	if first < 100 || second < 100 {
		t.Errorf("room for only %d and %d video segments", first, second)
	}
	for _, p := range []*client.Phone{r.c1, r.c2} {
		if _, err := r.putTrack(p, protocol.NewID(), "photo", 0, make([]byte, 5_000)); err != nil {
			t.Error("a photo was refused after the video:", err)
		}
		if n := sound(p); n < 60 {
			t.Errorf("after the video, room for only %d sound segments", n)
		}
	}

	// The same goes for a disk that is smaller than the cap.
	r = newRig(t, 16_000_000)
	free := int64(4_000_000)
	r.opt.Free = func(string) (int64, error) { return free, nil }
	r.reopen()
	segments := 0
	for ; ; segments++ {
		if _, err := r.putMedia(r.c1, protocol.NewID(), 0, make([]byte, 50_000)); err != nil {
			break
		}
		free -= 54_096
	}
	if segments == 0 {
		t.Error("video was refused although there is room")
	}
	if _, err := r.putTrack(r.c1, protocol.NewID(), "audio", 0, make([]byte, 50_000)); err != nil {
		t.Error("video took the last disk space that sound could have used:", err)
	}
}

func TestUploadsInProgressCount(t *testing.T) {
	r := newRig(t, 16_000_000)
	for {
		m := protocol.MediaMeta{Family: r.p1.Family.ID, Device: r.c1.ID, SosID: protocol.NewID(), Track: "av"}
		up, _, err := r.f.BeginMedia(m, 500_000)
		if errors.Is(err, ErrFull) {
			break
		}
		must(t, up, err)
		defer up.Abort()
	}
	if _, err := r.putMedia(r.c2, protocol.NewID(), 0, make([]byte, 500_000)); err != nil {
		t.Error("reservations of one phone kept the other from recording:", err)
	}
}

func TestRemovedPhoneLeavesNoBacklog(t *testing.T) {
	r := newRig(t, 0)
	for range 40 {
		r.post(r.c1, "parents", "queue", 2000)
	}
	r.putRoster(2, r.devices[0], r.devices[1], r.devices[3])
	sos := r.post(r.c2, "parents", "queue", 10)
	for range 2 {
		if got := r.after(r.p2, 0); len(got) != 1 || got[0].Cursor != sos.Cursor {
			t.Errorf("%d envelopes, want only the SOS", len(got))
		}
		if n := r.f.queueBytes[r.c1.ID]; n != 0 {
			t.Errorf("%d bytes still counted for the removed phone", n)
		}
		r.reopen()
	}
	// A new key under the old id is a removal too: the old signatures no longer verify.
	p, d := r.newChild()
	d.ID = r.c2.ID
	p.ID = d.ID
	r.putRoster(3, r.devices[0], r.devices[1], d)
	if got := r.after(r.p2, 0); len(got) != 0 {
		t.Errorf("%d envelopes of the old key left", len(got))
	}
}

// TestSlowClock is a host that starts with a clock behind the real time and corrects it while
// the relay is running.
func TestSlowClock(t *testing.T) {
	r := newRig(t, 0)
	r.post(r.p1, "all", "queue", 1)
	r.clock.set(-40 * day)
	r.reopen()
	r.clock.add(time.Minute)
	sos := r.post(r.c1, "parents", "queue", 1)
	id := protocol.NewID()
	_, err := r.putMedia(r.c1, id, 0, []byte("segment"))
	must(t, 0, err)
	r.clock.set(40 * day)
	for range 4 { // 5 hours apart, so beyond the time after which the relay believes the clock
		r.clock.add(5 * time.Hour)
		r.st.Sweep()
		if got := r.after(r.p1, 0); len(got) != 1 || got[0].Cursor != sos.Cursor {
			t.Errorf("SOS lost when the clock was corrected: %d envelopes", len(got))
		}
		if items, _ := r.f.ListMedia(id, 0, 10); len(items) != 1 {
			t.Errorf("recording lost when the clock was corrected: %d segments", len(items))
		}
	}
	r.reopen()
	if got := r.after(r.p1, 0); len(got) != 1 {
		t.Errorf("after a restart: %d envelopes", len(got))
	}
	r.clock.add(31 * day)
	r.st.Sweep()
	if len(r.after(r.p1, 0)) != 0 || len(r.mediaFiles()) != 0 {
		t.Error("expiry does not work any more")
	}
}

// TestFastClock is a host that starts once with a clock far ahead.
func TestFastClock(t *testing.T) {
	r := newRig(t, 0)
	sos := r.post(r.c1, "parents", "queue", 1)
	id := protocol.NewID()
	_, err := r.putMedia(r.c1, id, 0, []byte("segment"))
	must(t, 0, err)
	r.clock.set(31 * day)
	r.st.Sweep()
	r.reopen()
	r.post(r.c2, "parents", "latest:location", 1)
	r.reopen()
	r.clock.set(-31 * day)
	r.reopen()
	if got := r.after(r.p1, 0); len(got) != 2 || got[0].Cursor != sos.Cursor {
		t.Errorf("%d envelopes left", len(got))
	}
	if items, _ := r.f.ListMedia(id, 0, 10); len(items) != 1 {
		t.Errorf("%d segments left", len(items))
	}
}

// TestClockIsBelievedInTheEnd: a relay that really was off for a month must still expire.
func TestClockIsBelievedInTheEnd(t *testing.T) {
	r := newRig(t, 0)
	r.post(r.c1, "parents", "queue", 1)
	_, err := r.putMedia(r.c1, protocol.NewID(), 0, []byte("segment"))
	must(t, 0, err)
	r.clock.set(31 * day)
	r.reopen()
	for range 23 { // less than a day, so that a nightly backup does not start it over for ever
		r.clock.add(time.Hour)
		r.st.Sweep()
	}
	if got := r.after(r.p1, 0); len(got) != 0 {
		t.Errorf("%d expired envelopes", len(got))
	}
	if n := len(r.mediaFiles()); n != 0 {
		t.Errorf("%d expired files", n)
	}
}

func TestUnreadableRecord(t *testing.T) {
	r := newRig(t, 0)
	var bad int64
	r.opt.Fault = func(op string, at int64) error {
		if op == OpLogRead && at == bad {
			return syscall.EIO
		}
		return nil
	}
	r.reopen()
	a := r.post(r.p2, "all", "queue", 1)
	b := r.post(r.c1, "parents", "queue", 1)
	bad = r.post(r.c2, "parents", "queue", 1).Cursor
	c := r.post(r.c1, "parents", "queue", 1)
	r.f.mu.Lock()
	r.f.dead = 100 << 20 // due for compaction
	r.f.mu.Unlock()
	read := func() []Item {
		t.Helper()
		items, next, err := r.f.After(r.p1.ID, protocol.SignPub(r.p1.Sign), 0, 50)
		if err != nil {
			t.Fatal(err)
		}
		if len(items) > 0 && next != items[len(items)-1].Cursor && next < c.Cursor {
			t.Errorf("next is %d", next)
		}
		return items
	}
	if got := read(); len(got) != 3 || got[0].Cursor != a.Cursor || got[1].Cursor != b.Cursor || got[2].Cursor != c.Cursor {
		t.Fatalf("%d envelopes, want the 3 good ones", len(got))
	}
	// The bad spot must not block the next compaction for ever either.
	for range 5 {
		r.st.Sweep()
	}
	if r.f.dead != 0 {
		t.Error("the log was never compacted")
	}
	r.reopen()
	if got := read(); len(got) != 3 {
		t.Errorf("%d envelopes after compaction", len(got))
	}
}

// TestDiskGoneForAMoment: if nothing can be read, no phone may be told to move on.
func TestDiskGoneForAMoment(t *testing.T) {
	r := newRig(t, 0)
	gone := false
	r.opt.Fault = func(op string, at int64) error {
		if op == OpLogRead && gone {
			return syscall.EIO
		}
		return nil
	}
	r.reopen()
	sos := r.post(r.c1, "parents", "queue", 1)
	gone = true
	if items, next, err := r.f.After(r.p1.ID, protocol.SignPub(r.p1.Sign), 0, 50); err == nil {
		t.Errorf("%d items, next %d", len(items), next)
	}
	gone = false
	if got := r.after(r.p1, 0); len(got) != 1 || got[0].Cursor != sos.Cursor {
		t.Errorf("%d envelopes", len(got))
	}
}

func TestLogCannotBeReopened(t *testing.T) {
	r := newRig(t, 0)
	busy := false
	r.opt.Fault = func(op string, _ int64) error {
		if op == OpLogOpen && busy {
			return errors.New("used by another process")
		}
		return nil
	}
	r.reopen()
	first := r.post(r.c1, "parents", "queue", 1)
	busy = true
	r.f.mu.Lock()
	r.f.compact() // fails on Windows only
	r.f.mu.Unlock()
	busy = false
	e := r.seal(r.c1, "parents", "queue", 1)
	if _, err := r.f.Post(e); err != nil {
		t.Error("the relay did not recover:", err)
	}
	for range 2 {
		if got := r.after(r.p1, 0); len(got) != 2 || got[0].Cursor != first.Cursor {
			t.Errorf("%d envelopes", len(got))
		}
		r.reopen()
	}
}

// TestDamagedLogKeepsRecordings: the phone has deleted its copy, so the file may be all there is.
func TestDamagedLogKeepsRecordings(t *testing.T) {
	setup := func(t *testing.T) (r *rig, sos string, deleted string, log []byte) {
		r = newRig(t, 0)
		sos, deleted = protocol.NewID(), protocol.NewID()
		for _, id := range []string{deleted, sos} {
			for i := range int64(3) {
				r.clock.add(time.Second)
				_, err := r.putMedia(r.c1, id, i, []byte{byte(i), 1, 2})
				must(t, 0, err)
			}
		}
		if err := r.f.DeleteMedia(deleted); err != nil {
			t.Fatal(err)
		}
		r.st.Close()
		log, err := os.ReadFile(r.logPath())
		return r, sos, deleted, must(t, log, err)
	}
	verify := func(t *testing.T, r *rig, sos, deleted string) {
		t.Helper()
		for range 2 {
			r.reopen()
			items, _ := r.f.ListMedia(sos, 0, 10)
			if len(items) != 3 {
				t.Fatalf("%d of 3 recordings left, %d files", len(items), len(r.mediaFiles()))
			}
			for i, it := range items {
				if it.Device != r.c1.ID || it.Seq != int64(i) || it.Track != "av" || it.StartedAt != 5 || it.Size != 3 {
					t.Errorf("%+v", it)
				}
			}
			if items, _ := r.f.ListMedia(deleted, 0, 10); len(items) != 0 {
				t.Error("a deleted recording is back")
			}
			r.st.Sweep()
		}
		// It can be deleted for good.
		if err := r.f.DeleteMedia(sos); err != nil {
			t.Error(err)
		}
		r.reopen()
		if items, _ := r.f.ListMedia(sos, 0, 10); len(items) != 0 || len(r.mediaFiles()) != 0 {
			t.Errorf("%d segments and %d files after deletion", len(items), len(r.mediaFiles()))
		}
	}
	lines := func(b []byte) [][]byte { return bytes.SplitAfter(b, []byte("\n")) }
	for name, change := range map[string]func(path string, log []byte){
		"one record damaged": func(path string, log []byte) {
			log[len(lines(log)[0])*3+200] ^= 1
			os.WriteFile(path, log, 0o600)
		},
		"log missing": func(path string, _ []byte) { os.Remove(path) },
		"older copy of the log": func(path string, log []byte) {
			os.WriteFile(path, bytes.Join(lines(log)[:4], nil), 0o600)
		},
	} {
		t.Run(name, func(t *testing.T) {
			r, sos, deleted, log := setup(t)
			change(r.logPath(), log)
			verify(t, r, sos, deleted)
		})
	}
	t.Run("cut short", func(t *testing.T) {
		r, sos, _, _ := setup(t)
		file := r.mediaFiles()[0]
		b, _ := os.ReadFile(file)
		os.WriteFile(file, b[:2], 0o600)
		for range 2 {
			r.reopen()
			if items, _ := r.f.ListMedia(sos, 0, 10); len(items) != 2 {
				t.Errorf("%d segments listed", len(items))
			}
		}
		lost, _ := filepath.Glob(filepath.Join(filepath.Dir(r.logPath()), "lost", "*"))
		if len(lost) != 1 {
			t.Errorf("%d files set aside, want 1", len(lost))
		}
		r.clock.add(31 * day)
		r.st.Sweep()
		if lost, _ := filepath.Glob(filepath.Join(filepath.Dir(r.logPath()), "lost", "*")); len(lost) != 0 {
			t.Error("a damaged recording outlives its retention")
		}
	})
}

// TestLargeDeletesReplayQuickly: the relay takes no SOS while it starts.
func TestLargeDeletesReplayQuickly(t *testing.T) {
	r := newRig(t, 0)
	const n = 20_000
	sos := protocol.NewID()
	drop := &record{K: recDrop}
	for i := range int64(n) {
		r.f.replay(&record{K: recMedia, Cursor: i + 1, At: 1, Sos: sos, From: r.c1.ID, Track: "av", Seq: i, Size: 1}, 0, 1)
		drop.Cursors = append(drop.Cursors, i+1)
	}
	start := time.Now()
	r.f.replay(drop, 0, 1)
	if d := time.Since(start); d > time.Second {
		t.Errorf("dropping %d segments took %v", n, d)
	}
	if len(r.f.media) != 0 {
		t.Error("not dropped")
	}
	drop = &record{K: recDrop}
	for i := range int64(5 * n) {
		r.f.insert(&envRec{cursor: i + 1, at: 1, id: protocol.NewID(), from: r.c1.ID, to: "parents", retain: "queue", n: 1})
		drop.Cursors = append(drop.Cursors, i+1)
	}
	start = time.Now()
	r.f.replay(drop, 0, 1)
	if d := time.Since(start); d > time.Second {
		t.Errorf("dropping %d envelopes took %v", 5*n, d)
	}
	if len(r.f.envs) != 0 || r.f.envBytes != 0 || len(r.f.queueBytes) != 0 {
		t.Error("not dropped")
	}
}

// TestProbe: a probe that keeps its file would go on succeeding on a full disk.
func TestProbe(t *testing.T) {
	r := newRig(t, 0)
	var err error
	r.opt.Fault = func(op string, _ int64) error {
		if op == OpProbe {
			return err
		}
		return nil
	}
	r.reopen()
	for _, err = range []error{nil, syscall.ENOSPC, nil} {
		r.st.Probe()
		if r.st.Healthy() != (err == nil) {
			t.Errorf("healthy: %v, although the probe gave %v", r.st.Healthy(), err)
		}
		if _, serr := os.Stat(filepath.Join(r.dir, "probe")); serr == nil {
			t.Error("the probe left its file behind")
		}
	}
}

func TestLowDiskKeepsRoomForAlerts(t *testing.T) {
	r := newRig(t, 0) // the cap is 5 GiB, of which 640 MiB for envelopes
	free := int64(700 << 20)
	r.opt.Free = func(string) (int64, error) { return free, nil }
	r.reopen()
	if _, err := r.putTrack(r.c1, protocol.NewID(), "audio", 0, []byte("x")); err != nil {
		t.Error("refused although there is room:", err)
	}
	free = 600 << 20
	if _, err := r.putTrack(r.c1, protocol.NewID(), "audio", 0, []byte("x")); !errors.Is(err, ErrFull) {
		t.Error("a recording took the space that alerts need:", err)
	}
	r.post(r.c1, "parents", "queue", 1)
}
