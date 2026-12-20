// Command homeward-sim plays a family of two parents and two children against a running relay,
// through its real HTTP API, and exits with status 1 if anything is not as the protocol says.
//
// It creates a new family on every run, and there is no call to delete a family. Use it
// against a test relay, not the one your phones use.
//
// With -save it leaves an SOS that nobody has read and writes the phones to a file. With -resume
// it goes on as those phones. Replace the relay in between, to see that it kept its data.
package main

import (
	"bytes"
	"context"
	"errors"
	"flag"
	"fmt"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
)

func main() {
	url := flag.String("url", "http://127.0.0.1:8787", "relay origin")
	timeout := flag.Duration("timeout", time.Minute, "give up after this long")
	http1 := flag.Bool("http1", false, "use HTTP/1.1 only, as the app does")
	save := flag.String("save", "", "at the end, leave an unread SOS and write the phones to this file")
	resume := flag.String("resume", "", "instead of the usual run, go on as the phones in this file")
	flag.Parse()
	token := os.Getenv("HOMEWARD_SETUP_TOKEN")
	if token == "" && *resume == "" {
		fmt.Fprintln(os.Stderr, "homeward-sim: set HOMEWARD_SETUP_TOKEN to the relay's setup token")
		os.Exit(2)
	}
	ctx, cancel := context.WithTimeout(context.Background(), *timeout)
	defer cancel()
	s := &sim{ctx: ctx, url: strings.TrimRight(*url, "/"), token: token, hc: &http.Client{}, http1: *http1}
	if *http1 {
		tr := http.DefaultTransport.(*http.Transport).Clone()
		tr.Protocols = new(http.Protocols)
		tr.Protocols.SetHTTP1(true)
		s.hc.Transport = tr
	}
	err := error(nil)
	if *resume != "" {
		err = s.resume(*resume)
	} else if err = s.run(); err == nil && *save != "" {
		err = s.save(*save)
	}
	if err != nil {
		fmt.Printf("FAIL  %v\n", err)
		os.Exit(1)
	}
	fmt.Printf("PASS  %d checks\n", s.checks)
}

type sim struct {
	ctx        context.Context
	url, token string
	hc         *http.Client
	http1      bool
	checks     int

	parent1, parent2, child1, child2 *client.Phone
	streams                          map[*client.Phone]*client.Stream
	cursors                          map[*client.Phone]int64
}

func (s *sim) ok(format string, args ...any) {
	s.checks++
	fmt.Printf("ok    "+format+"\n", args...)
}

func (s *sim) run() error {
	for _, step := range []struct {
		name string
		fn   func() error
	}{
		{"health", s.health}, {"create family", s.create}, {"pair phones", s.pairAll}, {"open streams", s.open},
		{"broadcast", s.broadcast}, {"policy", s.policy}, {"location", s.location}, {"SOS", s.sos},
		{"forbidden calls", s.forbidden}, {"reconnect", s.reconnect}, {"missed roster", s.missedRoster}, {"remove a phone", s.removePhone},
	} {
		if err := step.fn(); err != nil {
			return fmt.Errorf("%s: %w", step.name, err)
		}
	}
	return nil
}

func (s *sim) health() error {
	res, err := s.hc.Get(s.url + "/healthz")
	if err != nil {
		return err
	}
	res.Body.Close()
	if res.StatusCode != 200 {
		return fmt.Errorf("status %d", res.StatusCode)
	}
	if s.http1 && res.ProtoMajor != 1 {
		return fmt.Errorf("the relay answered with %s", res.Proto)
	}
	s.ok("relay is healthy, over %s", res.Proto)
	return nil
}

func want(err error, status int) error {
	if got := client.StatusOf(err); got != status {
		return fmt.Errorf("want status %d, got %d (%v)", status, got, err)
	}
	return nil
}

func (s *sim) create() error {
	fam, err := client.NewFamily()
	if err != nil {
		return err
	}
	if s.parent1, err = client.NewPhone(s.url, protocol.RoleParent, fam); err != nil {
		return err
	}
	s.parent1.HTTP = s.hc
	if err := want(s.parent1.CreateFamily(s.ctx, "wrong-token-wrong-token-wrong", "Parent 1"), 401); err != nil {
		return err
	}
	s.ok("a wrong setup token is refused")
	if err := s.parent1.CreateFamily(s.ctx, s.token, "Parent 1"); err != nil {
		return err
	}
	s.ok("family created")
	if err := want(s.parent1.CreateFamily(s.ctx, s.token, "Parent 1"), 409); err != nil {
		return err
	}
	return s.parent1.Login(s.ctx)
}

func (s *sim) pair(role, name string) (*client.Phone, error) {
	code, err := s.parent1.StartPairing(s.ctx, role)
	if err != nil {
		return nil, err
	}
	p, err := client.Scan(s.ctx, s.hc, code)
	if err != nil {
		return nil, err
	}
	if err := p.FinishJoin(s.ctx, code); !errors.Is(err, client.ErrWaiting) {
		return nil, fmt.Errorf("joining before the parent agreed: %v", err)
	}
	if _, err := client.Scan(s.ctx, s.hc, code); client.StatusOf(err) != 409 {
		return nil, fmt.Errorf("a second phone used the same code: %v", err)
	}
	if err := s.parent1.AcceptJoin(s.ctx, code, name); err != nil {
		return nil, err
	}
	if err := p.FinishJoin(s.ctx, code); err != nil {
		return nil, err
	}
	s.ok("%s paired, and the code cannot be used twice", name)
	return p, nil
}

func (s *sim) pairAll() (err error) {
	if s.parent2, err = s.pair(protocol.RoleParent, "Parent 2"); err != nil {
		return err
	}
	if s.child1, err = s.pair(protocol.RoleChild, "Child 1"); err != nil {
		return err
	}
	if s.child2, err = s.pair(protocol.RoleChild, "Child 2"); err != nil {
		return err
	}
	for _, p := range s.phones() {
		if err := p.FetchRoster(s.ctx); err != nil {
			return err
		}
		if len(p.Roster.Devices) != 4 {
			return fmt.Errorf("roster has %d phones", len(p.Roster.Devices))
		}
	}
	s.ok("all four phones hold the same verified roster")
	return nil
}

func (s *sim) phones() []*client.Phone {
	return []*client.Phone{s.parent1, s.parent2, s.child1, s.child2}
}

func (s *sim) open() error {
	s.streams, s.cursors = map[*client.Phone]*client.Stream{}, map[*client.Phone]int64{}
	for _, p := range s.phones() {
		if err := s.openOne(p); err != nil {
			return err
		}
	}
	s.ok("four streams open")
	return nil
}

func (s *sim) openOne(p *client.Phone) error {
	st, err := p.Stream(s.ctx, s.cursors[p])
	if err != nil {
		return err
	}
	it, err := st.Next()
	if err != nil || it.Type != "roster" {
		return fmt.Errorf("first line is %q (%v), not roster", it.Type, err)
	}
	s.streams[p] = st
	return nil
}

// expect waits for the next envelope on p's stream and checks sender, type and retention.
func (s *sim) expect(p, from *client.Phone, kind string, live bool) (client.Payload, error) {
	it, err := s.streams[p].NextEnvelope()
	if err != nil {
		return nil, fmt.Errorf("waiting for %s: %w", kind, err)
	}
	m, err := p.Open(it.Envelope)
	if err != nil {
		return nil, fmt.Errorf("opening %s: %w", kind, err)
	}
	if m.Type() != kind || it.Envelope.From != from.ID {
		return nil, fmt.Errorf("got %q, want %q", m.Type(), kind)
	}
	if live != (it.Cursor == 0) {
		return nil, fmt.Errorf("%s: cursor %d", kind, it.Cursor)
	}
	if !live {
		if it.Cursor <= s.cursors[p] {
			return nil, fmt.Errorf("%s: cursor went from %d to %d", kind, s.cursors[p], it.Cursor)
		}
		s.cursors[p] = it.Cursor
	}
	return m, nil
}

func (s *sim) broadcast() error {
	if _, _, err := s.parent1.Send(s.ctx, "all", "queue",
		map[string]any{"t": "broadcast", "text": "Dinner's ready", "urgent": false}); err != nil {
		return err
	}
	for _, p := range []*client.Phone{s.parent2, s.child1, s.child2} {
		m, err := s.expect(p, s.parent1, "broadcast", false)
		if err != nil {
			return err
		}
		if m["text"] != "Dinner's ready" {
			return fmt.Errorf("text is %q", m["text"])
		}
	}
	s.ok("broadcast to all reached the three other phones")
	e, _, err := s.parent2.Send(s.ctx, "children", "queue",
		map[string]any{"t": "broadcast", "text": "Time to come in", "urgent": true})
	if err != nil {
		return err
	}
	for _, p := range []*client.Phone{s.child1, s.child2} {
		if _, err := s.expect(p, s.parent2, "broadcast", false); err != nil {
			return err
		}
	}
	if _, _, err := s.child1.Send(s.ctx, "parents", "queue", map[string]any{"t": "broadcast.ack", "ref": e.ID}); err != nil {
		return err
	}
	for _, p := range []*client.Phone{s.parent1, s.parent2} {
		// The parent who did not send it must see the ack next, not the broadcast.
		if _, err := s.expect(p, s.child1, "broadcast.ack", false); err != nil {
			return err
		}
	}
	s.ok("broadcast to the children reached only them, and the ack came back")
	return nil
}

func (s *sim) policy() error {
	for v := 1; v <= 2; v++ {
		if _, _, err := s.parent1.Send(s.ctx, s.child2.ID, "latest:policy",
			map[string]any{"t": "policy", "policy": map[string]any{"version": v, "tz": "Europe/London"}}); err != nil {
			return err
		}
		if _, err := s.expect(s.child2, s.parent1, "policy", false); err != nil {
			return err
		}
	}
	items, _, err := s.child2.Page(s.ctx, 0, 200)
	if err != nil {
		return err
	}
	n := 0
	for _, it := range items {
		if it.Envelope.Retain == "latest:policy" {
			n++
		}
	}
	if n != 1 {
		return fmt.Errorf("%d policies stored, want only the latest", n)
	}
	s.ok("policy reached one child, and only the latest is kept")
	return nil
}

func loc(lat float64) map[string]any {
	return map[string]any{"lat": lat, "lon": -0.12, "acc": 10, "at": time.Now().UnixMilli(), "src": "gps", "battery": 70}
}

func (s *sim) location() error {
	if _, _, err := s.parent1.Send(s.ctx, s.child1.ID, "live",
		map[string]any{"t": "watch", "until": time.Now().Add(5 * time.Minute).UnixMilli()}); err != nil {
		return err
	}
	if _, err := s.expect(s.child1, s.parent1, "watch", true); err != nil {
		return err
	}
	if _, _, err := s.child1.Send(s.ctx, "parents", "latest:location", map[string]any{"t": "location", "loc": loc(51.5)}); err != nil {
		return err
	}
	for _, p := range []*client.Phone{s.parent1, s.parent2} {
		if _, err := s.expect(p, s.child1, "location", false); err != nil {
			return err
		}
	}
	if _, r, err := s.child1.Send(s.ctx, "parents", "live", map[string]any{"t": "location.track", "loc": loc(51.501)}); err != nil {
		return err
	} else if r.Cursor != 0 {
		return fmt.Errorf("live envelope got cursor %d", r.Cursor)
	}
	for _, p := range []*client.Phone{s.parent1, s.parent2} {
		if _, err := s.expect(p, s.child1, "location.track", true); err != nil {
			return err
		}
	}
	s.ok("location and live tracking reached both parents")
	return nil
}

func (s *sim) sos() error {
	sosID, started := protocol.NewID(), time.Now().UnixMilli()
	parents := []*client.Phone{s.parent1, s.parent2}
	e, err := s.child1.Seal("parents", "queue",
		map[string]any{"t": "sos.start", "sosId": sosID, "startedAt": started, "loc": loc(51.502), "drill": true})
	if err != nil {
		return err
	}
	first, err := s.child1.Post(s.ctx, e)
	if err != nil {
		return err
	}
	again, err := s.child1.Post(s.ctx, e)
	if err != nil {
		return err
	}
	if first != again {
		return fmt.Errorf("retry gave %+v, first try %+v", again, first)
	}
	for _, p := range parents {
		if m, err := s.expect(p, s.child1, "sos.start", false); err != nil {
			return err
		} else if m["sosId"] != sosID {
			return errors.New("wrong sosId")
		}
	}
	s.ok("SOS reached both parents; a retry is harmless")

	for i := range 3 {
		if _, _, err := s.child1.Send(s.ctx, "parents", "queue",
			map[string]any{"t": "sos.location", "sosId": sosID, "loc": loc(51.503 + float64(i)/1000)}); err != nil {
			return err
		}
		for _, p := range parents {
			if _, err := s.expect(p, s.child1, "sos.location", false); err != nil {
				return err
			}
		}
	}
	s.ok("three SOS locations followed, in order and without repeats")

	segments := map[string][]byte{}
	for _, seg := range []struct {
		track string
		seq   int64
		size  int
	}{{"photo", 0, 40_000}, {"av", 0, 900_000}, {"av", 1, 900_000}, {"audio", 0, 30_000}} {
		plain := protocol.RandomBytes(seg.size)
		frame, err := s.child1.SealMedia(sosID, seg.track, seg.seq, started, plain)
		if err != nil {
			return err
		}
		path := client.MediaPath(sosID, seg.track, seg.seq)
		for _, wantStatus := range []int{201, 200} {
			got, err := s.child1.PutMedia(s.ctx, path, started, bytes.NewReader(frame))
			if err != nil {
				return err
			}
			if got != wantStatus {
				return fmt.Errorf("upload of %s answered %d, want %d", path, got, wantStatus)
			}
		}
		segments[fmt.Sprint(seg.track, seg.seq)] = plain
	}
	other, err := s.child1.SealMedia(sosID, "audio", 0, started+1, []byte("another recording"))
	if err != nil {
		return err
	}
	if _, err := s.child1.PutMedia(s.ctx, client.MediaPath(sosID, "audio", 0), started+1, bytes.NewReader(other)); want(err, 409) != nil {
		return fmt.Errorf("another segment under a used number: %v", err)
	}
	s.ok("a used segment number is refused, so nothing is lost silently")
	recordings, _, err := s.parent1.ListRecordings(s.ctx, 0)
	if err != nil {
		return err
	}
	if len(recordings) != 1 || recordings[0].SosID != sosID || recordings[0].Device != s.child1.ID || recordings[0].Segments != len(segments) {
		return fmt.Errorf("list of recordings: %+v", recordings)
	}
	s.ok("the recording is in the list of everything stored")
	items, next, err := s.parent2.ListMedia(s.ctx, sosID, 0)
	if err != nil {
		return err
	}
	if len(items) != len(segments) {
		return fmt.Errorf("%d segments listed, want %d", len(items), len(segments))
	}
	for _, it := range items {
		got, err := s.parent2.FetchMedia(s.ctx, sosID, it)
		if err != nil {
			return err
		}
		if !bytes.Equal(got, segments[fmt.Sprint(it.Track, it.Seq)]) {
			return errors.New("media differs from what was recorded")
		}
	}
	if more, _, err := s.parent2.ListMedia(s.ctx, sosID, next); err != nil || len(more) != 0 {
		return fmt.Errorf("list after the last index: %d items, %v", len(more), err)
	}
	s.ok("four media segments uploaded, listed, fetched and opened by a parent")

	if _, _, err := s.parent1.Send(s.ctx, "parents", "queue", map[string]any{"t": "sos.seen", "sosId": sosID}); err != nil {
		return err
	}
	if _, err := s.expect(s.parent2, s.parent1, "sos.seen", false); err != nil {
		return err
	}
	for _, to := range []string{s.child1.ID, "parents"} {
		if _, _, err := s.parent2.Send(s.ctx, to, "queue",
			map[string]any{"t": "sos.end", "sosId": sosID, "endedAt": time.Now().UnixMilli()}); err != nil {
			return err
		}
	}
	for _, p := range []*client.Phone{s.child1, s.parent1} {
		if _, err := s.expect(p, s.parent2, "sos.end", false); err != nil {
			return err
		}
	}
	s.ok("a parent ended the SOS; the child and the other parent were told")

	if code, err := s.parent1.Call(s.ctx, "DELETE", "/v1/media/"+sosID, nil, nil); code != 204 {
		return fmt.Errorf("delete answered %d (%v)", code, err)
	}
	if items, _, err := s.parent1.ListMedia(s.ctx, sosID, 0); err != nil || len(items) != 0 {
		return fmt.Errorf("after delete: %d items, %v", len(items), err)
	}
	s.ok("a parent deleted the recording")
	return nil
}

func (s *sim) forbidden() error {
	payload := map[string]any{"t": "sos.end", "sosId": protocol.NewID(), "endedAt": 0}
	for _, to := range []string{"all", "children", s.child2.ID, s.parent1.ID} {
		if _, _, err := s.child1.Send(s.ctx, to, "queue", payload); want(err, 403) != nil {
			return fmt.Errorf("child sent to %s: %v", to, err)
		}
	}
	if _, err := s.child1.Call(s.ctx, "POST", "/v1/joins", map[string]string{"joinId": protocol.NewID()}, nil); want(err, 403) != nil {
		return fmt.Errorf("child started a join: %v", err)
	}
	if err := s.child1.PublishRoster(s.ctx, s.child1.Roster.Devices...); want(err, 403) != nil {
		return fmt.Errorf("child replaced the roster: %v", err)
	}
	if _, _, err := s.child1.ListMedia(s.ctx, protocol.NewID(), 0); want(err, 403) != nil {
		return fmt.Errorf("child listed media: %v", err)
	}
	if _, _, err := s.child1.ListRecordings(s.ctx, 0); want(err, 403) != nil {
		return fmt.Errorf("child listed recordings: %v", err)
	}
	s.ok("a child's phone cannot message others, pair, change the roster or see recordings")
	if _, _, err := s.child1.Send(s.ctx, "parents", "queue", map[string]any{"t": "x", "pad": strings.Repeat("x", 5000)}); want(err, 413) != nil {
		return fmt.Errorf("child sent a long envelope: %v", err)
	}
	s.ok("a child's phone cannot send long envelopes")
	return nil
}

func (s *sim) reconnect() error {
	s.streams[s.child2].Close()
	for i := range 3 {
		if _, _, err := s.parent1.Send(s.ctx, "children", "queue",
			map[string]any{"t": "broadcast", "text": fmt.Sprint("while away ", i), "urgent": false}); err != nil {
			return err
		}
	}
	if err := s.openOne(s.child2); err != nil {
		return err
	}
	for i := range 3 {
		m, err := s.expect(s.child2, s.parent1, "broadcast", false)
		if err != nil {
			return err
		}
		if m["text"] != fmt.Sprint("while away ", i) {
			return fmt.Errorf("out of order: %q", m["text"])
		}
	}
	s.ok("a phone that was offline got everything it missed, in order")
	return nil
}

// missedRoster changes the roster through a parent that the other phones have not heard of.
func (s *sim) missedRoster() error {
	// The other parent is quicker than the new phone, so the newest roster has the wrong signature
	// for pairing.
	code, err := s.parent1.StartPairing(s.ctx, protocol.RoleParent)
	if err != nil {
		return err
	}
	parent3, err := client.Scan(s.ctx, s.hc, code)
	if err != nil {
		return err
	}
	if err := s.parent1.AcceptJoin(s.ctx, code, "Parent 3"); err != nil {
		return err
	}
	if err := s.parent2.FetchRoster(s.ctx); err != nil {
		return err
	}
	if err := s.parent2.PublishRoster(s.ctx, s.parent2.Roster.Devices...); err != nil {
		return err
	}
	if err := parent3.FinishJoin(s.ctx, code); err != nil {
		return fmt.Errorf("pairing while the other parent changes the roster: %w", err)
	}
	if err := parent3.FetchRoster(s.ctx); err != nil {
		return err
	}
	s.ok("a phone paired while the other parent changed the roster")
	if err := parent3.PublishRoster(s.ctx, parent3.Roster.Devices...); err != nil {
		return err
	}
	for _, p := range s.phones() {
		if err := p.FetchRoster(s.ctx); err != nil {
			return err
		}
		if p.Roster.Version != parent3.Roster.Version {
			return fmt.Errorf("holds roster %d, not %d", p.Roster.Version, parent3.Roster.Version)
		}
	}
	s.ok("phones that missed a new parent caught up step by step")
	if err := s.parent1.PublishRoster(s.ctx, s.parent1.Roster.Devices[:4]...); err != nil {
		return err
	}
	return s.parent2.FetchRoster(s.ctx)
}

func (s *sim) removePhone() error {
	// What a thief might leave behind: a recording nobody was told of, and queued envelopes.
	sosID := protocol.NewID()
	frame, err := s.child2.SealMedia(sosID, "av", 0, 1, []byte("rubbish"))
	if err != nil {
		return err
	}
	if _, err := s.child2.PutMedia(s.ctx, client.MediaPath(sosID, "av", 0), 1, bytes.NewReader(frame)); err != nil {
		return err
	}
	if _, _, err := s.child2.Send(s.ctx, "parents", "queue", map[string]any{"t": "rubbish"}); err != nil {
		return err
	}
	if err := s.parent1.PublishRoster(s.ctx, s.parent1.Roster.Devices[:3]...); err != nil {
		return err
	}
	for {
		if _, err := s.streams[s.child2].Next(); err != nil {
			break
		}
	}
	if _, _, err := s.child2.Page(s.ctx, 0, 10); want(err, 401) != nil {
		return fmt.Errorf("removed phone can still read: %v", err)
	}
	if err := s.child2.Login(s.ctx); want(err, 401) != nil {
		return fmt.Errorf("removed phone can still log in: %v", err)
	}
	s.ok("a removed phone is cut off at once")
	items, _, err := s.parent2.Page(s.ctx, 0, 200)
	if err != nil {
		return err
	}
	for _, it := range items {
		if it.Envelope.From == s.child2.ID {
			return errors.New("an envelope of the removed phone is still delivered")
		}
	}
	if code, err := s.parent2.Call(s.ctx, "DELETE", "/v1/media?device="+s.child2.ID, nil, nil); code != 204 {
		return fmt.Errorf("deleting its recordings answered %d (%v)", code, err)
	}
	if left, _, err := s.parent2.ListRecordings(s.ctx, 0); err != nil || len(left) != 0 {
		return fmt.Errorf("recordings left: %+v, %v", left, err)
	}
	s.ok("its queued envelopes are gone, and a parent deleted its recordings")
	return nil
}
