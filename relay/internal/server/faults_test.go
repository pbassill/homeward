package server

import (
	"bufio"
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
	"github.com/pbassill/homeward/relay/internal/store"
)

// These tests cover what a stolen phone, a stranger, a bad connection or a failing disk could
// do to an SOS.

func (r *rig) segment(p *client.Phone, sos string, seq, started int64, content string) []byte {
	r.t.Helper()
	b, err := p.SealMedia(sos, "av", seq, started, []byte(content))
	r.check(err)
	return b
}

func (r *rig) put(p *client.Phone, sos string, seq, started int64, frame []byte) (int, string) {
	code, err := p.PutMedia(r.t.Context(), client.MediaPath(sos, "av", seq), started, bytes.NewReader(frame))
	if err != nil && client.StatusOf(err) == 0 {
		r.t.Error(err)
	}
	if err != nil {
		return code, err.Error()
	}
	return code, ""
}

// TestRecordingsCanBeFoundAndDeleted: a thief with a child's phone can upload recordings under
// sosIds that no parent has heard of.
func TestRecordingsCanBeFoundAndDeleted(t *testing.T) {
	r := newRig(t, nil)
	ctx := t.Context()
	real, junk := protocol.NewID(), []string{protocol.NewID(), protocol.NewID(), protocol.NewID()}
	for seq := range int64(2) {
		if code, msg := r.put(r.c2, real, seq, 9, r.segment(r.c2, real, seq, 9, "real")); code != 201 {
			t.Fatal(code, msg)
		}
	}
	for _, sos := range append(junk, real) { // the thief may even know the other child's sosId
		if code, msg := r.put(r.c1, sos, 0, 9, r.segment(r.c1, sos, 0, 9, "junk")); code != 201 {
			t.Fatal(code, msg)
		}
	}
	list := func() []client.Recording {
		t.Helper()
		var all []client.Recording
		for after := int64(0); ; {
			items, next, err := r.p1.ListRecordings(ctx, after)
			r.check(err)
			if len(items) == 0 {
				return all
			}
			all, after = append(all, items...), next
		}
	}
	got := list()
	if len(got) != 5 || got[0].SosID != real || got[0].Device != r.c2.ID || got[0].Segments != 2 || got[0].Bytes < 200 ||
		got[0].ReceivedAt == 0 || got[1].SosID != junk[0] || got[4].SosID != real || got[4].Device != r.c1.ID {
		t.Fatalf("%+v", got)
	}
	for _, p := range []*client.Phone{r.c1, r.c2} {
		for _, method := range []string{"GET", "DELETE"} {
			if code, _ := r.raw(method, "/v1/media?device="+r.c1.ID, p.Token, ""); code != 403 {
				t.Errorf("%s by a child: %d", method, code)
			}
		}
	}
	for _, q := range []string{"", "?device=", "?device=x"} {
		if code, _ := r.raw("DELETE", "/v1/media"+q, r.p1.Token, ""); code != 400 {
			t.Errorf("delete without a device: %d", code)
		}
	}
	// It also works, and matters most, after the phone was removed.
	ds := r.p1.Roster.Devices
	r.check(r.p1.PublishRoster(ctx, ds[0], ds[1], ds[3]))
	if code, body := r.raw("DELETE", "/v1/media?device="+r.c1.ID, r.p2.Token, ""); code != 204 {
		t.Error(code, body)
	}
	for range 2 {
		if got := list(); len(got) != 1 || got[0].Device != r.c2.ID || got[0].Segments != 2 {
			t.Errorf("%+v", got)
		}
		r.restart()
		r.check(r.p1.Login(ctx))
	}
}

func TestChildEnvelopesAreSmall(t *testing.T) {
	r := newRig(t, nil)
	big := map[string]any{"t": "x", "pad": strings.Repeat("x", 4<<10)}
	for _, retain := range []string{"queue", "live", "latest:location"} {
		_, _, err := r.c1.Send(t.Context(), "parents", retain, big)
		r.want(413, err)
	}
	r.send(r.p1, "children", "queue", big) // parents may, for policies
	r.send(r.c1, "parents", "queue", map[string]any{"t": "x", "pad": strings.Repeat("x", 3900)})
}

// TestQueueBytesAreLimited: ordinary SOS traffic must not notice the limit on bytes, and a
// flood of the largest envelopes must run into it.
func TestQueueBytesAreLimited(t *testing.T) {
	r := newRig(t, nil)
	l := DefaultLimits()
	r.srv.queue, r.srv.queueBytes = newLimiter(l.Queue, r.clock.now), newLimiter(l.QueueBytes, r.clock.now)
	send := func(p *client.Phone, size int, every time.Duration, span time.Duration) (sent, refused int) {
		for d := time.Duration(0); d < span; d += every {
			_, _, err := p.Send(t.Context(), "parents", "queue", map[string]any{"t": "x", "pad": strings.Repeat("x", size)})
			switch client.StatusOf(err) {
			case 0:
				r.check(err)
				sent++
			case 429:
				refused++
			default:
				t.Fatal(err)
			}
			r.clock.add(every)
		}
		return
	}
	if sent, refused := send(r.c1, 3900, 200*time.Millisecond, 3*time.Minute); sent > 500 || refused == 0 {
		t.Errorf("flood: %d accepted, %d refused", sent, refused)
	}
	// sos.location is about 250 bytes. Five a second is a backlog being sent.
	if _, refused := send(r.c2, 250, 200*time.Millisecond, 3*time.Minute); refused != 0 {
		t.Errorf("%d SOS locations refused", refused)
	}
}

// TestLiveIsNotStarved: live tracking must not wait until a long backlog has been read.
func TestLiveIsNotStarved(t *testing.T) {
	r := newRig(t, nil)
	for range 2*streamPage + 1 {
		r.send(r.c1, "parents", "queue", hello)
	}
	sub := r.srv.hub.open(r.p1.Family.ID, r.p1.ID)
	defer r.srv.hub.remove(sub)
	r.send(r.c2, "parents", "live", hello)
	roster, _ := r.st.Family(r.p1.Family.ID).Roster()
	d, _ := roster.Device(r.p1.ID)
	var after int64
	live := 0
	_, err := r.srv.pump(sub, caller{d, r.st.Family(r.p1.Family.ID)}, &after, func(b []byte) error {
		if bytes.Contains(b, []byte(`"cursor":0,`)) {
			live++
		}
		return nil
	})
	if err != nil || live != 1 {
		t.Errorf("%d live envelopes after the first page, %v", live, err)
	}
}

// from makes a request to the handler as if it came through the proxy from addr.
func (r *rig) from(addr, method, path string, body any) (int, map[string]any) {
	r.t.Helper()
	b, err := json.Marshal(body)
	r.check(err)
	req := httptest.NewRequest(method, path, bytes.NewReader(b))
	req.Header.Set("X-Forwarded-For", addr)
	w := httptest.NewRecorder()
	r.srv.Handler().ServeHTTP(w, req)
	var out map[string]any
	json.Unmarshal(w.Body.Bytes(), &out)
	return w.Code, out
}

func (r *rig) loginFrom(addr string, p *client.Phone) int {
	r.t.Helper()
	who := map[string]string{"family": p.Family.ID, "device": p.ID}
	code, out := r.from(addr, "POST", "/v1/auth/challenge", who)
	if code != 200 {
		return code
	}
	who["challenge"] = out["challenge"].(string)
	msg, err := protocol.AuthString(p.Family.ID, p.ID, who["challenge"])
	r.check(err)
	who["sig"], err = protocol.Sign(p.Sign, msg)
	r.check(err)
	code, _ = r.from(addr, "POST", "/v1/auth/session", who)
	return code
}

func defaultLimits(r *rig) { r.cfg.Limits, r.cfg.TrustProxy = DefaultLimits(), true }

// TestStrangerBehindTheSameAddress: somebody on the same Wi-Fi uses up the login limit.
func TestStrangerBehindTheSameAddress(t *testing.T) {
	r := newRig(t, defaultLimits)
	const addr = "203.0.113.7"
	junk := map[string]string{"family": protocol.NewID(), "device": protocol.NewID(), "challenge": "AAAA", "sig": "AAAA"}
	for _, path := range []string{"/v1/auth/challenge", "/v1/auth/session"} {
		refused := 0
		for range 2000 {
			if code, _ := r.from(addr, "POST", path, junk); code == 429 {
				refused++
			}
		}
		if refused == 0 {
			t.Errorf("%s is not limited", path)
		}
	}
	for range 3 {
		if code := r.loginFrom(addr, r.c2); code != 200 {
			t.Error("the child's phone cannot log in:", code)
		}
	}
	// A phone that is not in a roster has no reserve.
	stranger, err := client.NewPhone("", "child", r.p1.Family)
	r.check(err)
	if code := r.loginFrom(addr, stranger); code != 429 {
		t.Error(code)
	}
}

// TestManyAddresses: a stranger with a lot of IPv6 space, in one /48 or in many.
func TestManyAddresses(t *testing.T) {
	for name, format := range map[string]string{"one /48": "2001:db8:1:%x::1", "many /48s": "2001:db8:%x::1"} {
		t.Run(name, func(t *testing.T) {
			r := newRig(t, defaultLimits)
			junk := map[string]string{"family": protocol.NewID(), "device": protocol.NewID()}
			start := time.Now()
			for i := range maxBuckets + 100 {
				r.from(fmt.Sprintf(format, i+1), "POST", "/v1/auth/challenge", junk)
				r.from(fmt.Sprintf(format, i+1), "GET", "/v1/joins/"+protocol.NewID()+"/roster", nil)
			}
			t.Log(time.Since(start))
			refused := 0
			for i := range 100 {
				if r.loginFrom(fmt.Sprintf("198.51.100.%d", i), r.c2) != 200 {
					refused++
				}
				if code, _ := r.from(fmt.Sprintf("198.51.100.%d", i), "GET", "/v1/joins/"+protocol.NewID()+"/roster", nil); code != 404 {
					refused++
				}
			}
			if refused != 0 {
				t.Errorf("%d calls from unrelated addresses refused", refused)
			}
		})
	}
}

// TestUsedSequenceNumber: a recording must not vanish because its number was used before.
func TestUsedSequenceNumber(t *testing.T) {
	r := newRig(t, nil)
	sos := protocol.NewID()
	first := r.segment(r.c1, sos, 0, 1000, "first")
	if code, msg := r.put(r.c1, sos, 0, 1000, first); code != 201 {
		t.Fatal(code, msg)
	}
	for range 2 {
		for name, c := range map[string]struct {
			started int64
			frame   []byte
			want    int
		}{
			"the same again":           {1000, first, 200},
			"other content, same time": {1000, r.segment(r.c1, sos, 0, 1000, "other"), 409},
			"other content and time":   {2000, r.segment(r.c1, sos, 0, 2000, "other"), 409},
			"rubbish":                  {1000, []byte("garbage"), 400},
			"damaged on the way":       {1000, append(bytes.Clone(first[:len(first)-1]), first[len(first)-1]^1), 400},
		} {
			if code, msg := r.put(r.c1, sos, 0, c.started, c.frame); code != c.want {
				t.Errorf("%s: %d %s, want %d", name, code, msg, c.want)
			}
		}
		r.restart() // the relay must remember what it has
		r.check(r.c1.Login(t.Context()))
		r.check(r.p1.Login(t.Context()))
	}
	items, _, err := r.p1.ListMedia(t.Context(), sos, 0)
	r.check(err)
	if len(items) != 1 {
		t.Fatalf("%+v", items)
	}
	if got, err := r.p1.FetchMedia(t.Context(), sos, items[0]); err != nil || string(got) != "first" {
		t.Errorf("%q %v", got, err)
	}
}

func TestDiskErrors(t *testing.T) {
	var failing atomic.Value
	failing.Store("")
	var errno atomic.Int64
	r := newRig(t, func(r *rig) {
		r.opt.Fault = func(op string, _ int64) error {
			if op == failing.Load() {
				return syscall.Errno(errno.Load())
			}
			return nil
		}
	})
	sos := protocol.NewID()
	frame := r.segment(r.c1, sos, 0, 9, "x")
	health := func() int { code, _ := r.raw("GET", "/healthz", "", ""); return code }
	for _, c := range []struct {
		err  syscall.Errno
		want int
	}{{syscall.ENOSPC, 507}, {syscall.EDQUOT, 507}, {syscall.EIO, 500}} {
		errno.Store(int64(c.err))
		failing.Store(store.OpSegmentWrite)
		if code, msg := r.put(r.c1, sos, 0, 9, frame); code != c.want {
			t.Errorf("segment, %v: %d %s, want %d", c.err, code, msg, c.want)
		}
		failing.Store(store.OpLogWrite)
		if code, msg := r.put(r.c1, sos, 0, 9, frame); code != c.want {
			t.Errorf("segment's record, %v: %d %s, want %d", c.err, code, msg, c.want)
		}
		_, _, err := r.c1.Send(t.Context(), "parents", "queue", hello)
		r.want(c.want, err)
		// Nobody is warned unless the health check notices.
		if got := health(); got != 503 {
			t.Errorf("%v: health is %d while alerts are refused", c.err, got)
		}
		failing.Store("")
		r.send(r.c1, "parents", "queue", hello)
		if got := health(); got != 200 {
			t.Errorf("health is %d after recovery", got)
		}
	}
	if code, msg := r.put(r.c1, sos, 0, 9, frame); code != 201 {
		t.Error("the phone's next try:", code, msg)
	}
}

// partial sends the start of a request over a plain connection and then stops.
func (r *rig) partial(method, path, token, header string, length int, body string) (net.Conn, *bufio.Reader) {
	r.t.Helper()
	conn, err := net.Dial("tcp", r.ts.Listener.Addr().String())
	r.check(err)
	r.t.Cleanup(func() { conn.Close() })
	fmt.Fprintf(conn, "%s %s HTTP/1.1\r\nHost: relay\r\nAuthorization: Bearer %s\r\n%sContent-Length: %d\r\n\r\n%s",
		method, path, token, header, length, body)
	return conn, bufio.NewReader(conn)
}

// TestStalledRequests: a child in a lift sends half of an alert. Whatever the relay answers
// must not read like "this request is wrong, give up".
func TestStalledRequests(t *testing.T) {
	r := newRig(t, func(r *rig) { r.cfg.StallTimeout = 300 * time.Millisecond })
	r.stop()
	st, err := store.Open(r.dir, r.opt)
	r.check(err)
	r.st, r.srv = st, New(st, r.cfg)
	r.ts = httptest.NewUnstartedServer(r.srv.Handler())
	r.ts.Config.ReadTimeout = 300 * time.Millisecond
	r.ts.Start()
	r.c1.Base = r.ts.URL
	r.check(r.c1.Login(t.Context()))

	sos := protocol.NewID()
	frame := r.segment(r.c1, sos, 0, 9, strings.Repeat("x", 5000))
	for name, start := range map[string]func() (net.Conn, *bufio.Reader){
		"envelope": func() (net.Conn, *bufio.Reader) {
			return r.partial("POST", "/v1/envelopes", r.c1.Token, "", 900, `{"v":1,`)
		},
		"segment": func() (net.Conn, *bufio.Reader) {
			return r.partial("PUT", client.MediaPath(sos, "av", 0), r.c1.Token, "X-Homeward-Started-At: 9\r\n", len(frame), string(frame[:2000]))
		},
		"segment head": func() (net.Conn, *bufio.Reader) {
			return r.partial("PUT", client.MediaPath(sos, "av", 0), r.c1.Token, "X-Homeward-Started-At: 9\r\n", len(frame), string(frame[:20]))
		},
	} {
		for _, hangUp := range []bool{false, true} {
			conn, br := start()
			if hangUp { // the sending half only, so that the answer can still be read
				conn.(*net.TCPConn).CloseWrite()
			}
			conn.SetReadDeadline(time.Now().Add(10 * time.Second))
			res, err := http.ReadResponse(br, nil)
			if err != nil {
				t.Errorf("%s: %v", name, err)
				continue
			}
			body, _ := io.ReadAll(res.Body)
			if res.StatusCode != 408 {
				t.Errorf("%s, hung up %v: %d %s", name, hangUp, res.StatusCode, body)
			}
		}
	}
}

// TestStalledUploadsGiveWay: the phone changes from Wi-Fi to mobile with every slot in use.
func TestStalledUploadsGiveWay(t *testing.T) {
	r := newRig(t, func(r *rig) { r.cfg.StallTimeout = 20 * time.Second })
	sos := protocol.NewID()
	frame := r.segment(r.c1, sos, 0, 9, strings.Repeat("x", 5000))
	for seq := range int64(4) {
		r.partial("PUT", client.MediaPath(sos, "av", seq), r.c1.Token, "X-Homeward-Started-At: 9\r\n", len(frame), string(frame[:100]))
	}
	inFlight := func() int {
		r.srv.uploadMu.Lock()
		defer r.srv.uploadMu.Unlock()
		n := 0
		for _, list := range r.srv.uploads {
			n += len(list)
		}
		return n
	}
	for deadline := time.Now().Add(5 * time.Second); inFlight() < 4; time.Sleep(time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("uploads did not start")
		}
	}
	start := time.Now()
	// A retry of a segment in flight replaces it at once: the phone has given the old one up.
	if code, msg := r.put(r.c1, sos, 0, 9, frame); code != 201 {
		t.Error("retry:", code, msg)
	}
	if d := time.Since(start); d > time.Second {
		t.Errorf("the retry waited %v", d)
	}
	r.partial("PUT", client.MediaPath(sos, "av", 0), r.c1.Token, "X-Homeward-Started-At: 9\r\n", len(frame), string(frame[:100]))
	for {
		code, msg := r.put(r.c1, sos, 9, 9, r.segment(r.c1, sos, 9, 9, "new"))
		if code == 201 {
			break
		}
		if code != 429 || time.Since(start) > 10*time.Second {
			t.Fatal("new segment:", code, msg, time.Since(start))
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Logf("a new segment got through after %v", time.Since(start))
}
