package server

import (
	"bytes"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
	"github.com/pbassill/homeward/relay/internal/store"
)

const setupToken = "test-setup-token-0123456789"

type clock struct {
	mu  sync.Mutex
	off time.Duration
}

func (c *clock) now() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return time.Now().Add(c.off) }
func (c *clock) add(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.off += d
}

type rig struct {
	t              *testing.T
	dir            string
	cfg            Config
	opt            store.Options
	readTimeout    time.Duration // 0 means 30 s; net/http reads it while serving, so set it before start
	clock          *clock
	st             *store.Store
	srv            *Server
	ts             *httptest.Server
	p1, p2, c1, c2 *client.Phone
}

// generous keeps rate limits out of tests that are not about them.
func generous() Limits {
	r := Rate{1e6, 1e6}
	return Limits{r, r, r, r, r, r, r, Rate{1e9, 1e9}, r, 4}
}

func newRig(t *testing.T, change func(*rig)) *rig {
	t.Helper()
	r := &rig{t: t, dir: t.TempDir(), clock: &clock{}}
	r.cfg = Config{SetupToken: setupToken, Limits: generous(), Now: r.clock.now}
	r.opt = store.Options{Now: r.clock.now}
	if change != nil {
		change(r)
	}
	r.start()
	t.Cleanup(func() { r.stop() })

	fam, err := client.NewFamily()
	r.check(err)
	for _, x := range []struct {
		p    **client.Phone
		role string
	}{{&r.p1, "parent"}, {&r.p2, "parent"}, {&r.c1, "child"}, {&r.c2, "child"}} {
		*x.p, err = client.NewPhone(r.ts.URL, x.role, fam)
		r.check(err)
	}
	r.check(r.p1.CreateFamily(t.Context(), setupToken, "Parent 1"))
	r.check(r.p1.Login(t.Context()))
	r.check(r.p1.PublishRoster(t.Context(), r.devices()...))
	for _, p := range r.phones()[1:] {
		p.Roster, p.Signed = r.p1.Roster, r.p1.Signed
		r.check(p.Login(t.Context()))
	}
	return r
}

func (r *rig) phones() []*client.Phone { return []*client.Phone{r.p1, r.p2, r.c1, r.c2} }

func (r *rig) devices() []protocol.Device {
	r.t.Helper()
	var ds []protocol.Device
	for _, p := range r.phones() {
		d, err := p.Device("Phone")
		r.check(err)
		ds = append(ds, d)
	}
	return ds
}

func (r *rig) start() {
	r.t.Helper()
	st, err := store.Open(r.dir, r.opt)
	r.check(err)
	r.st = st
	r.srv = New(st, r.cfg)
	r.ts = httptest.NewUnstartedServer(r.srv.Handler())
	r.ts.Config.ReadTimeout = cmp.Or(r.readTimeout, 30*time.Second)
	r.ts.Config.WriteTimeout = 30 * time.Second
	r.ts.Start()
}

func (r *rig) stop() {
	r.srv.Close()
	r.ts.CloseClientConnections()
	r.ts.Close()
	r.st.Close()
}

func (r *rig) restart() {
	r.t.Helper()
	r.stop()
	r.start()
	for _, p := range r.phones() {
		p.Base = r.ts.URL
	}
}

func (r *rig) check(err error) {
	r.t.Helper()
	if err != nil {
		r.t.Fatal(err)
	}
}

func (r *rig) want(status int, err error) {
	r.t.Helper()
	if got := client.StatusOf(err); got != status {
		r.t.Errorf("want status %d, got %v", status, err)
	}
}

func (r *rig) send(p *client.Phone, to, retain string, payload map[string]any) (*protocol.Envelope, client.Receipt) {
	r.t.Helper()
	e, rc, err := p.Send(r.t.Context(), to, retain, payload)
	r.check(err)
	return e, rc
}

func (r *rig) stream(p *client.Phone, after int64) *client.Stream {
	r.t.Helper()
	st, err := p.Stream(r.t.Context(), after)
	r.check(err)
	r.t.Cleanup(st.Close)
	it, err := st.Next()
	if err != nil || it.Type != "roster" {
		r.t.Fatalf("a stream must start with roster, got %+v %v", it, err)
	}
	return st
}

// raw makes a request without the client's help and returns status and body.
func (r *rig) raw(method, path, token, body string, header ...string) (int, string) {
	r.t.Helper()
	req, err := http.NewRequestWithContext(r.t.Context(), method, r.ts.URL+path, strings.NewReader(body))
	r.check(err)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	for i := 0; i < len(header); i += 2 {
		req.Header.Set(header[i], header[i+1])
	}
	res, err := http.DefaultTransport.RoundTrip(req) // follows no redirects
	r.check(err)
	defer res.Body.Close()
	b, err := io.ReadAll(res.Body)
	r.check(err)
	return res.StatusCode, string(b)
}

var hello = map[string]any{"t": "broadcast", "text": "hello", "urgent": false}

func TestHealthAndUnknownRoutes(t *testing.T) {
	r := newRig(t, nil)
	if code, body := r.raw("GET", "/healthz", "", ""); code != 200 || body != "ok" {
		t.Error(code, body)
	}
	for _, path := range []string{"/", "/v1", "/v1/nothing", "/v2/roster"} {
		if code, body := r.raw("GET", path, "", ""); code != 404 || !strings.Contains(body, `{"error":"not_found"}`) {
			t.Error(path, code, body)
		}
	}
}

func TestEverythingNeedsASession(t *testing.T) {
	r := newRig(t, nil)
	id := protocol.NewID()
	for _, c := range [][2]string{{"GET", "/v1/roster"}, {"PUT", "/v1/roster"}, {"POST", "/v1/joins"}, {"GET", "/v1/joins/" + id},
		{"POST", "/v1/envelopes"}, {"GET", "/v1/envelopes"}, {"GET", "/v1/stream"}, {"PUT", "/v1/media/" + id + "/av/0"},
		{"GET", "/v1/media/" + id}, {"GET", "/v1/media/" + id + "/" + id + "/av/0"}, {"DELETE", "/v1/media/" + id}} {
		for _, token := range []string{"", "nonsense", setupToken} {
			if code, _ := r.raw(c[0], c[1], token, "{}"); code != 401 {
				t.Errorf("%s %s with token %q: %d", c[0], c[1], token, code)
			}
		}
	}
}

func TestRoles(t *testing.T) {
	r := newRig(t, nil)
	id := protocol.NewID()
	for _, c := range []struct {
		method, path string
		p            *client.Phone
	}{
		{"PUT", "/v1/roster", r.c1}, {"POST", "/v1/joins", r.c1}, {"GET", "/v1/joins/" + id, r.c1},
		{"GET", "/v1/media/" + id, r.c1}, {"GET", "/v1/media/" + id + "/" + r.c1.ID + "/av/0", r.c1},
		{"DELETE", "/v1/media/" + id, r.c1}, {"PUT", "/v1/media/" + id + "/av/0", r.p1},
	} {
		if code, _ := r.raw(c.method, c.path, c.p.Token, "{}"); code != 403 {
			t.Errorf("%s %s as %s: %d", c.method, c.path, c.p.Role, code)
		}
	}
	for _, to := range []string{"all", "children", r.p1.ID, r.c2.ID} {
		_, _, err := r.c1.Send(t.Context(), to, "queue", hello)
		r.want(403, err)
	}
	// A child who uses the family key, which it has.
	e := &protocol.Envelope{V: 1, ID: protocol.NewID(), Family: r.c1.Family.ID, From: r.c1.ID, To: "parents", Retain: "queue", TS: 1}
	r.check(e.SealF(r.c1.Family.Key, protocol.RandomBytes(12), []byte("{}")))
	r.check(e.SignWith(r.c1.Sign))
	_, err := r.c1.Post(t.Context(), e)
	r.want(403, err)
	// A child who sends as a parent, signed with its own key, and with a genuine parent's envelope.
	e.From, e.To = r.p1.ID, "all"
	r.check(e.SignWith(r.c1.Sign))
	_, err = r.c1.Post(t.Context(), e)
	r.want(403, err)
	genuine, err := r.p1.Seal("all", "queue", hello)
	r.check(err)
	_, err = r.c1.Post(t.Context(), genuine)
	r.want(403, err)
	// Parents may use P only towards parents.
	for to, want := range map[string]int{"all": 403, r.c1.ID: 403} {
		eph, err := protocol.NewECDH()
		r.check(err)
		e := &protocol.Envelope{V: 1, ID: protocol.NewID(), Family: r.p1.Family.ID, From: r.p1.ID, To: to, Retain: "queue", TS: 1}
		r.check(e.SealP(r.p1.Family.ParentsPub, eph, protocol.RandomBytes(12), []byte("{}")))
		r.check(e.SignWith(r.p1.Sign))
		_, err = r.p1.Post(t.Context(), e)
		r.want(want, err)
	}
}

func TestBadEnvelopes(t *testing.T) {
	r := newRig(t, nil)
	good, err := r.p1.Seal("all", "queue", hello)
	r.check(err)
	for name, c := range map[string]struct {
		status int
		change func(*protocol.Envelope)
	}{
		"altered ct":        {400, func(e *protocol.Envelope) { e.CT = "AAAA" + e.CT[4:] }},
		"altered retain":    {400, func(e *protocol.Envelope) { e.Retain = "live" }},
		"newline in retain": {400, func(e *protocol.Envelope) { e.Retain = "queue\n" }},
		"bad id":            {400, func(e *protocol.Envelope) { e.ID = "../../../../../../etc/" }},
		"other family":      {403, func(e *protocol.Envelope) { e.Family = protocol.NewID() }},
		"too long": {413, func(e *protocol.Envelope) {
			e.CT = strings.Repeat("A", maxEnvelopeBody)
		}},
		"ct over 64 KiB":   {400, func(e *protocol.Envelope) { e.CT = protocol.EncodeB64(make([]byte, protocol.MaxCTBytes+1)) }},
		"unknown receiver": {400, func(e *protocol.Envelope) { e.To = protocol.NewID() }},
	} {
		e := *good
		c.change(&e)
		if _, err := r.p1.Post(t.Context(), &e); client.StatusOf(err) != c.status {
			t.Errorf("%s: want %d, got %v", name, c.status, err)
		}
	}
	for _, body := range []string{"", "null", "[]", "{", `{"v":1,"v":1}`, `{"v":"1"}`} {
		if code, _ := r.raw("POST", "/v1/envelopes", r.p1.Token, body); code != 400 {
			t.Errorf("%q: %d", body, code)
		}
	}
	// Unknown members are ignored, and not passed on.
	b, err := json.Marshal(good)
	r.check(err)
	if code, body := r.raw("POST", "/v1/envelopes", r.p1.Token, `{"from2":[1],"From":"x",`+string(b[1:])); code != 202 {
		t.Error(code, body)
	}
	if _, body := r.raw("GET", "/v1/envelopes", r.c1.Token, ""); strings.Contains(body, "from2") || !strings.Contains(body, good.Sig) {
		t.Error(body)
	}
}

func TestReplay(t *testing.T) {
	r := newRig(t, nil)
	st := r.stream(r.p1, 0)
	e, first := r.send(r.c1, "parents", "queue", map[string]any{"t": "sos.start"})
	for range 3 {
		again, err := r.c1.Post(t.Context(), e)
		r.check(err)
		if again != first {
			t.Errorf("%+v, want %+v", again, first)
		}
	}
	r.restart()
	r.check(r.c1.Login(t.Context()))
	again, err := r.c1.Post(t.Context(), e)
	r.check(err)
	if again != first {
		t.Errorf("after a restart: %+v, want %+v", again, first)
	}
	_, _ = st.Next()
	r.check(r.p1.Login(t.Context()))
	items, _, err := r.p1.Page(t.Context(), 0, 200)
	r.check(err)
	if len(items) != 1 {
		t.Errorf("stored %d times", len(items))
	}
	// Another phone that repeats the envelope it received.
	_, err = r.c2.Post(t.Context(), e)
	if client.StatusOf(err) != 401 { // its token died with the restart
		t.Error(err)
	}
	r.check(r.c2.Login(t.Context()))
	_, err = r.c2.Post(t.Context(), e)
	r.want(403, err)
}

func TestSessions(t *testing.T) {
	r := newRig(t, nil)
	challenge := func(family, device string) map[string]any {
		var out map[string]any
		code, err := r.p1.CallAs(t.Context(), "", "POST", "/v1/auth/challenge", map[string]string{"family": family, "device": device}, &out)
		if code != 200 {
			t.Fatal(code, err)
		}
		return out
	}
	session := func(family, device, c string, signer *client.Phone) int {
		msg, err := protocol.AuthString(family, device, c)
		r.check(err)
		sig, err := protocol.Sign(signer.Sign, msg)
		r.check(err)
		code, _ := r.p1.CallAs(t.Context(), "", "POST", "/v1/auth/session",
			map[string]string{"family": family, "device": device, "challenge": c, "sig": sig}, nil)
		return code
	}
	fam := r.p1.Family.ID
	known, unknown := challenge(fam, r.c1.ID), challenge(protocol.NewID(), protocol.NewID())
	for _, c := range []map[string]any{known, unknown} {
		b, err := protocol.DecodeB64(c["challenge"].(string))
		if err != nil || len(b) != 32 || len(c) != 2 {
			t.Errorf("%v", c)
		}
	}
	c := known["challenge"].(string)
	if got := session(fam, r.c1.ID, c, r.c2); got != 401 {
		t.Error("wrong key:", got)
	}
	if got := session(fam, r.c2.ID, c, r.c2); got != 401 {
		t.Error("challenge of another phone:", got)
	}
	if got := session(fam, r.c1.ID, c, r.c1); got != 200 {
		t.Error("right key:", got)
	}
	if got := session(fam, r.c1.ID, c, r.c1); got != 401 {
		t.Error("challenge used twice:", got)
	}
	if got := session(fam, r.c1.ID, protocol.EncodeB64(make([]byte, 32)), r.c1); got != 401 {
		t.Error("made-up challenge:", got)
	}
	stranger, err := client.NewPhone("", "parent", r.p1.Family)
	r.check(err)
	if got := session(fam, stranger.ID, challenge(fam, stranger.ID)["challenge"].(string), stranger); got != 401 {
		t.Error("stranger:", got)
	}
	late := challenge(fam, r.c1.ID)["challenge"].(string)
	r.clock.add(61 * time.Second)
	if got := session(fam, r.c1.ID, late, r.c1); got != 401 {
		t.Error("expired challenge:", got)
	}
	r.clock.add(time.Hour)
	if code, _ := r.raw("GET", "/v1/roster", r.c1.Token, ""); code != 401 {
		t.Error("expired token:", code)
	}
}

func TestSetupToken(t *testing.T) {
	r := newRig(t, nil)
	fam, err := client.NewFamily()
	r.check(err)
	p, err := client.NewPhone(r.ts.URL, "parent", fam)
	r.check(err)
	for _, token := range []string{"", "x", setupToken + "x", setupToken[1:], r.p1.Token} {
		r.want(401, p.CreateFamily(t.Context(), token, "P"))
	}
	r.want(409, r.p1.CreateFamily(t.Context(), setupToken, "P"))

	// The first roster must be signed by a parent inside it.
	d, err := p.Device("P")
	r.check(err)
	other, err := protocol.NewSigningKey()
	r.check(err)
	forged, err := protocol.SignRoster(p.NextRoster(d), p.ID, other)
	r.check(err)
	code, _ := p.CallAs(t.Context(), setupToken, "POST", "/v1/families", forged, nil)
	if code != 400 {
		t.Error("forged first roster:", code)
	}
	r.check(p.CreateFamily(t.Context(), setupToken, "P"))
	r.check(p.Login(t.Context()))

	// Families cannot reach each other.
	_, rc := r.send(r.p1, "all", "queue", hello)
	items, _, err := p.Page(t.Context(), 0, 200)
	if err != nil || len(items) != 0 {
		t.Error(items, err, rc)
	}

	r.srv.cfg.SetupToken = ""
	if code, body := r.raw("POST", "/v1/families", "", "{}"); code != 403 || !strings.Contains(body, "setup_disabled") {
		t.Error(code, body)
	}
}

func TestRosterRules(t *testing.T) {
	r := newRig(t, nil)
	var original protocol.SignedRoster
	_, err := r.p1.Call(t.Context(), "GET", "/v1/roster", nil, &original)
	r.check(err)
	put := func(p *client.Phone, sr protocol.SignedRoster) int {
		code, _ := p.Call(t.Context(), "PUT", "/v1/roster", sr, nil)
		return code
	}
	roster := func(version int64, by string, signer *client.Phone, ds []protocol.Device) protocol.SignedRoster {
		sr, err := protocol.SignRoster(&protocol.Roster{V: 1, Family: r.p1.Family.ID, Version: version, Devices: ds}, by, signer.Sign)
		r.check(err)
		return sr
	}
	ds := r.devices()
	if code := put(r.p1, original); code != 204 {
		t.Error("sending the current roster again:", code)
	}
	r.check(r.p2.PublishRoster(t.Context(), ds...)) // version 3
	for name, c := range map[string]struct {
		sr   protocol.SignedRoster
		want int
	}{
		"rollback":                    {original, 409},
		"same version":                {roster(3, r.p1.ID, r.p1, ds[:3]), 409},
		"signed by a child":           {roster(4, r.c1.ID, r.c1, ds), 403},
		"names a parent, child's key": {roster(4, r.p1.ID, r.c1, ds), 400},
		"signer is not in it":         {roster(4, protocol.NewID(), r.p1, ds), 403},
		"no parent":                   {roster(4, r.p1.ID, r.p1, ds[2:]), 400},
		"altered body":                {protocol.SignedRoster{Body: original.Body, By: r.p1.ID, Sig: roster(4, r.p1.ID, r.p1, ds).Sig}, 400},
	} {
		if got := put(r.p2, c.sr); got != c.want {
			t.Errorf("%s: %d, want %d", name, got, c.want)
		}
	}
	var now protocol.SignedRoster
	_, err = r.c1.Call(t.Context(), "GET", "/v1/roster", nil, &now)
	r.check(err)
	if got, err := now.Parse(); err != nil || got.Version != 3 {
		t.Error(got, err)
	}
	r.restart()
	r.check(r.p1.Login(t.Context()))
	if code := put(r.p1, original); code != 409 {
		t.Error("rollback after a restart:", code)
	}
}

func TestRemovedPhone(t *testing.T) {
	r := newRig(t, nil)
	removed, stays := r.stream(r.c2, 0), r.stream(r.c1, 0)
	r.check(r.p1.PublishRoster(t.Context(), r.p1.Roster.Devices[:3]...))
	if it, err := removed.Next(); err != io.EOF {
		t.Errorf("stream of the removed phone goes on: %+v %v", it, err)
	}
	if it, err := stays.Next(); err != nil || it.Type != "roster" {
		t.Errorf("the others must hear of it: %+v %v", it, err)
	}
	_, _, err := r.c2.Page(t.Context(), 0, 10)
	r.want(401, err)
	_, _, err = r.c2.Send(t.Context(), "parents", "queue", hello)
	r.want(401, err)
	_, err = r.c2.Stream(t.Context(), 0)
	r.want(401, err)
	r.want(401, r.c2.Login(t.Context()))

	// A new signing key under the old id also ends the old sessions.
	old := r.c1.Token
	key, err := protocol.NewSigningKey()
	r.check(err)
	ds := append([]protocol.Device{}, r.p1.Roster.Devices...)
	ds[2].SignPub = protocol.SignPub(key)
	r.check(r.p1.PublishRoster(t.Context(), ds...))
	if code, _ := r.raw("GET", "/v1/roster", old, ""); code != 401 {
		t.Error("session of the old key still works:", code)
	}
	if it, err := stays.Next(); err != io.EOF {
		t.Errorf("stream of the old key goes on: %+v %v", it, err)
	}
}

func TestJoin(t *testing.T) {
	r := newRig(t, nil)
	ctx := t.Context()
	hc := http.DefaultClient
	st := r.stream(r.p1, 0)
	code, err := r.p1.StartPairing(ctx, "child")
	r.check(err)
	again := map[string]string{"joinId": code.JoinID}
	if c, err := r.p1.Call(ctx, "POST", "/v1/joins", again, nil); c != 201 {
		t.Error("repeat by the same parent:", err)
	}
	if c, _ := r.p2.Call(ctx, "POST", "/v1/joins", again, nil); c != 409 {
		t.Error("same id from another parent:", c)
	}
	_, err = r.p2.Call(ctx, "GET", "/v1/joins/"+code.JoinID, nil, nil)
	r.want(404, err)
	state := func() string {
		var s struct{ State string }
		_, err := r.p1.Call(ctx, "GET", "/v1/joins/"+code.JoinID, nil, &s)
		r.check(err)
		return s.State
	}
	if s := state(); s != "waiting" {
		t.Error(s)
	}

	phone, err := client.Scan(ctx, hc, code)
	r.check(err)
	if it, err := st.Next(); err != nil || it.Type != "join" || it.JoinID != code.JoinID {
		t.Errorf("%+v %v", it, err)
	}
	if s := state(); s != "requested" {
		t.Error(s)
	}
	req, err := phone.JoinRequest(code)
	r.check(err)
	path := "/v1/joins/" + code.JoinID + "/request"
	if c, _ := phone.CallAs(ctx, "", "POST", path, req, nil); c != 202 {
		t.Error("word-for-word repeat:", c)
	}
	_, err = client.Scan(ctx, hc, code)
	r.want(409, err)
	if err := phone.FinishJoin(ctx, code); !errors.Is(err, client.ErrWaiting) {
		t.Error("roster before the parent agreed:", err)
	}
	// A roster change that does not include the phone gives nothing away.
	r.check(r.p1.PublishRoster(ctx, r.p1.Roster.Devices...))
	if err := phone.FinishJoin(ctx, code); !errors.Is(err, client.ErrWaiting) {
		t.Error("roster without the phone:", err)
	}
	r.check(r.p1.AcceptJoin(ctx, code, "Child 3"))
	r.check(phone.FinishJoin(ctx, code))
	if _, _, err := phone.Send(ctx, "parents", "queue", hello); err != nil {
		t.Error(err)
	}

	// A parent who reconnects hears of an answered join.
	st2 := r.stream(r.p1, 0)
	if it, err := st2.Next(); err != nil || it.Type != "join" {
		t.Errorf("%+v %v", it, err)
	}

	// Wrong MAC: the relay cannot tell, the parent must.
	code, err = r.p1.StartPairing(ctx, "child")
	r.check(err)
	wrong := code
	wrong.JoinSecret = protocol.EncodeB64(protocol.RandomBytes(32))
	_, err = client.Scan(ctx, hc, wrong)
	r.check(err)
	if err := r.p1.AcceptJoin(ctx, code, "Intruder"); err == nil {
		t.Error("a phone without the secret was accepted")
	}

	// Malformed, unknown and expired.
	code, err = r.p1.StartPairing(ctx, "child")
	r.check(err)
	path = "/v1/joins/" + code.JoinID + "/request"
	for _, bad := range []protocol.JoinRequest{{}, {Device: req.Device, SignPub: "AAAA", MAC: req.MAC},
		{Device: "x", SignPub: req.SignPub, MAC: req.MAC}, {Device: req.Device, SignPub: req.SignPub, MAC: "AAAA"}} {
		if c, _ := phone.CallAs(ctx, "", "POST", path, bad, nil); c != 400 {
			t.Errorf("%+v: %d", bad, c)
		}
	}
	if c, _ := phone.CallAs(ctx, "", "POST", "/v1/joins/"+protocol.NewID()+"/request", req, nil); c != 404 {
		t.Error("unknown join:", c)
	}
	r.clock.add(10*time.Minute + time.Second)
	if c, _ := phone.CallAs(ctx, "", "POST", path, req, nil); c != 404 {
		t.Error("expired join:", c)
	}
	if c, _ := phone.CallAs(ctx, "", "GET", "/v1/joins/"+code.JoinID+"/roster", nil, nil); c != 404 {
		t.Error("expired join roster:", c)
	}
}

func TestStreamOrderAndLive(t *testing.T) {
	r := newRig(t, nil)
	_, a := r.send(r.p1, "all", "queue", hello)
	_, b := r.send(r.p1, r.c1.ID, "latest:policy", hello)
	r.send(r.p1, "children", "live", hello) // nobody is connected, so nobody gets it
	st := r.stream(r.c1, 0)
	for _, want := range []int64{a.Cursor, b.Cursor} {
		if it, err := st.Next(); err != nil || it.Cursor != want || it.Type != "envelope" {
			t.Fatalf("%+v %v", it, err)
		}
	}
	r.send(r.p1, r.c2.ID, "queue", hello) // not for this phone
	live, rc := r.send(r.p1, r.c1.ID, "live", hello)
	if rc.Cursor != 0 || rc.ReceivedAt == 0 {
		t.Errorf("%+v", rc)
	}
	if it, err := st.Next(); err != nil || it.Cursor != 0 || it.Envelope.ID != live.ID || it.ReceivedAt != rc.ReceivedAt {
		t.Fatalf("%+v %v", it, err)
	}
	items, _, err := r.c1.Page(t.Context(), 0, 200)
	r.check(err)
	if len(items) != 2 {
		t.Errorf("a live envelope was stored: %d items", len(items))
	}

	st2 := r.stream(r.c1, b.Cursor)
	if it, err := st.Next(); err != io.EOF {
		t.Errorf("the older stream must end: %+v %v", it, err)
	}
	_, c := r.send(r.p2, "all", "queue", hello)
	if it, err := st2.Next(); err != nil || it.Cursor != c.Cursor {
		t.Errorf("%+v %v", it, err)
	}
}

func TestPaging(t *testing.T) {
	r := newRig(t, nil)
	for range 5 {
		r.send(r.p1, "all", "queue", hello)
	}
	var n int
	var after int64
	for {
		items, next, err := r.c1.Page(t.Context(), after, 2)
		r.check(err)
		if len(items) == 0 {
			break
		}
		n, after = n+len(items), next
	}
	if n != 5 {
		t.Errorf("%d items", n)
	}
	for _, q := range []string{"limit=0", "limit=201", "limit=x", "after=-1", "after=01", "after=99999999999999999999"} {
		if code, _ := r.raw("GET", "/v1/envelopes?"+q, r.c1.Token, ""); code != 400 {
			t.Errorf("%s: %d", q, code)
		}
	}
	if _, body := r.raw("GET", "/v1/envelopes?after=0", r.p1.Token, ""); !strings.Contains(body, `"items":[]`) {
		t.Errorf("empty list must be [], got %s", body)
	}
}

func TestPing(t *testing.T) {
	r := newRig(t, func(r *rig) { r.cfg.PingInterval = 20 * time.Millisecond })
	st := r.stream(r.c1, 0)
	for range 3 {
		if it, err := st.Next(); err != nil || it.Type != "ping" {
			t.Fatalf("%+v %v", it, err)
		}
	}
}

// TestStreamResume posts from several phones while a reader keeps dropping its stream at
// random points and resuming from its last cursor. It must see everything once, in order.
func TestStreamResume(t *testing.T) {
	r := newRig(t, nil)
	const each = 60
	ctx, cancel := context.WithTimeout(t.Context(), 60*time.Second)
	defer cancel()
	var wg sync.WaitGroup
	var mu sync.Mutex
	posted := map[string]bool{}
	for _, p := range []*client.Phone{r.p2, r.c1, r.c2} {
		var envs []*protocol.Envelope
		for range each {
			e, err := p.Seal("parents", "queue", hello)
			r.check(err)
			envs = append(envs, e)
			posted[e.ID] = true
		}
		wg.Go(func() {
			for _, e := range envs {
				if _, err := p.Post(ctx, e); err != nil {
					t.Error(err)
					return
				}
			}
		})
	}
	var cursor int64
	got := map[string]bool{}
	streams := 0
	for len(got) < 3*each {
		st, err := r.p1.Stream(ctx, cursor)
		r.check(err)
		streams++
		for range 7 + streams%5 {
			if len(got) == 3*each {
				break
			}
			it, err := st.NextEnvelope()
			if err != nil {
				t.Fatalf("after %d of %d: %v", len(got), 3*each, err)
			}
			if it.Cursor <= cursor {
				t.Fatalf("cursor went from %d to %d", cursor, it.Cursor)
			}
			if got[it.Envelope.ID] {
				t.Fatal("delivered twice")
			}
			cursor = it.Cursor
			got[it.Envelope.ID] = true
		}
		st.Close()
	}
	wg.Wait()
	mu.Lock()
	defer mu.Unlock()
	for id := range posted {
		if !got[id] {
			t.Error("lost", id)
		}
	}
	t.Logf("%d envelopes over %d streams", len(got), streams)
}

// TestSlowReader opens a stream that never reads. Other phones must not notice, and the slow
// phone must be cut off and then get everything when it comes back.
func TestSlowReader(t *testing.T) {
	r := newRig(t, func(r *rig) { r.cfg.StallTimeout = 300 * time.Millisecond })
	conn, err := net.Dial("tcp", r.ts.Listener.Addr().String())
	r.check(err)
	defer conn.Close()
	conn.(*net.TCPConn).SetReadBuffer(4096)
	fmt.Fprintf(conn, "GET /v1/stream HTTP/1.1\r\nHost: relay\r\nAuthorization: Bearer %s\r\n\r\n", r.c1.Token)
	quick := r.stream(r.c2, 0)

	big := map[string]any{"t": "broadcast", "text": strings.Repeat("x", 45_000)}
	const n = 120 // about 10 MB, more than the socket buffers hold
	start := time.Now()
	for range n {
		r.send(r.p1, "children", "queue", big)
		if it, err := quick.NextEnvelope(); err != nil || it.Cursor == 0 {
			t.Fatal(it, err)
		}
		r.send(r.p1, "children", "live", hello)
		if it, err := quick.NextEnvelope(); err != nil || it.Cursor != 0 {
			t.Fatal(it, err)
		}
	}
	t.Logf("quick phone got %d envelopes in %v", 2*n, time.Since(start))

	open := func() bool {
		r.srv.hub.mu.Lock()
		defer r.srv.hub.mu.Unlock()
		return r.srv.hub.subs[r.c1.Family.ID][r.c1.ID] != nil
	}
	for deadline := time.Now().Add(10 * time.Second); open(); time.Sleep(10 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("slow stream was never cut off")
		}
	}
	st := r.stream(r.c1, 0)
	for i := range n {
		if it, err := st.NextEnvelope(); err != nil || it.Cursor == 0 {
			t.Fatalf("envelope %d: %+v %v", i, it, err)
		}
	}
}

func TestLiveBufferKeepsTheNewest(t *testing.T) {
	s := newHub().open("f", "d")
	for i := range liveBuffer + 10 {
		s.addLive([]byte{byte(i)})
	}
	lines, dropped := s.takeLive()
	if len(lines) != liveBuffer || dropped != 10 || lines[0][0] != 10 {
		t.Error(len(lines), dropped, lines[0])
	}
}

func TestRestartDurability(t *testing.T) {
	r := newRig(t, nil)
	_, a := r.send(r.p1, "all", "queue", hello)
	sos := protocol.NewID()
	frame, err := r.c1.SealMedia(sos, "photo", 0, 9, []byte("picture"))
	r.check(err)
	if code, err := r.c1.PutMedia(t.Context(), client.MediaPath(sos, "photo", 0), 9, bytes.NewReader(frame)); code != 201 {
		t.Fatal(code, err)
	}
	r.restart()
	if code, _ := r.raw("GET", "/v1/roster", r.c1.Token, ""); code != 401 {
		t.Error("tokens must not survive a restart:", code)
	}
	for _, p := range r.phones() {
		r.check(p.Login(t.Context()))
	}
	st := r.stream(r.c1, 0)
	if it, err := st.Next(); err != nil || it.Cursor != a.Cursor {
		t.Errorf("%+v %v", it, err)
	}
	_, b := r.send(r.p1, "all", "queue", hello)
	if b.Cursor <= a.Cursor {
		t.Errorf("cursor fell from %d to %d", a.Cursor, b.Cursor)
	}
	items, _, err := r.p2.ListMedia(t.Context(), sos, 0)
	r.check(err)
	if len(items) != 1 {
		t.Fatal(items)
	}
	got, err := r.p2.FetchMedia(t.Context(), sos, items[0])
	if err != nil || string(got) != "picture" {
		t.Errorf("%q %v", got, err)
	}
}

func TestMediaUpload(t *testing.T) {
	r := newRig(t, nil)
	ctx := t.Context()
	sos := protocol.NewID()
	path := client.MediaPath(sos, "av", 0)
	plain := protocol.RandomBytes(300_000)
	frame, err := r.c1.SealMedia(sos, "av", 0, 9, plain)
	r.check(err)
	put := func(p *client.Phone, path string, started int64, body []byte) int {
		code, _ := p.PutMedia(ctx, path, started, bytes.NewReader(body))
		return code
	}
	tampered := bytes.Clone(frame)
	tampered[len(tampered)-1] ^= 1
	for name, got := range map[string]int{
		"tampered":         put(r.c1, path, 9, tampered),
		"cut short":        put(r.c1, path, 9, frame[:len(frame)-1]),
		"head only":        put(r.c1, path, 9, frame[:120]),
		"empty":            put(r.c1, path, 9, nil),
		"rubbish":          put(r.c1, path, 9, make([]byte, 1000)),
		"other start time": put(r.c1, path, 10, frame),
		"other sequence":   put(r.c1, client.MediaPath(sos, "av", 1), 9, frame),
		"other child":      put(r.c2, path, 9, frame),
		"other SOS":        put(r.c1, client.MediaPath(protocol.NewID(), "av", 0), 9, frame),
		"unknown track":    put(r.c1, client.MediaPath(sos, "video", 0), 9, frame),
		"negative seq":     put(r.c1, client.MediaPath(sos, "av", -1), 9, frame),
	} {
		if got != 400 {
			t.Errorf("%s: %d", name, got)
		}
	}
	if code, _ := r.raw("PUT", path, r.c1.Token, string(frame)); code != 400 {
		t.Error("no start time:", code)
	}
	if items, _, err := r.p1.ListMedia(ctx, sos, 0); err != nil || len(items) != 0 {
		t.Fatalf("bad upload was stored: %v %v", items, err)
	}
	if got := put(r.c1, path, 9, frame); got != 201 {
		t.Fatal(got)
	}
	if got := put(r.c1, path, 9, frame); got != 200 {
		t.Error("again:", got)
	}
	// Length unknown in advance.
	frame1, err := r.c1.SealMedia(sos, "av", 1, 9, plain)
	r.check(err)
	if code, err := r.c1.PutMedia(ctx, client.MediaPath(sos, "av", 1), 9, struct{ io.Reader }{bytes.NewReader(frame1)}); code != 201 {
		t.Error("chunked:", code, err)
	}
	items, next, err := r.p1.ListMedia(ctx, sos, 0)
	r.check(err)
	if len(items) != 2 || items[0].Size != int64(len(frame)) || items[0].StartedAt != 9 || next != items[1].Index {
		t.Fatalf("%+v %d", items, next)
	}
	for _, it := range items {
		if got, err := r.p2.FetchMedia(ctx, sos, it); err != nil || !bytes.Equal(got, plain) {
			t.Error("fetched media differs", err)
		}
	}
	if code, _ := r.raw("GET", "/v1/media/"+sos+"/"+r.c2.ID+"/av/0", r.p1.Token, ""); code != 404 {
		t.Error("segment of the wrong phone:", code)
	}

	// Files left behind by failed uploads.
	tmp, _ := filepath.Glob(filepath.Join(r.dir, "families", "*", "tmp", "*"))
	if len(tmp) != 0 {
		t.Errorf("%d temporary files left", len(tmp))
	}
}

func TestMediaSizeCap(t *testing.T) {
	r := newRig(t, nil)
	sos := protocol.NewID()
	max := make([]byte, protocol.MaxMediaBytes-4-65-12-2-72-16)
	frame, err := r.c1.SealMedia(sos, "av", 0, 9, max)
	r.check(err)
	if code, err := r.c1.PutMedia(t.Context(), client.MediaPath(sos, "av", 0), 9, bytes.NewReader(frame)); code != 201 {
		t.Error("a segment of 16 MiB:", code, err)
	}
	over := append(frame, make([]byte, protocol.MaxMediaBytes+1-len(frame))...)
	for name, body := range map[string]io.Reader{"announced": bytes.NewReader(over), "chunked": struct{ io.Reader }{bytes.NewReader(over)}} {
		// The relay may hang up before it has read everything; then there is no status.
		code, err := r.c1.PutMedia(t.Context(), client.MediaPath(sos, "av", 1), 9, body)
		if code != 413 && (code != 0 || err == nil) {
			t.Errorf("%s: %d %v", name, code, err)
		}
	}
	if items, _, _ := r.p1.ListMedia(t.Context(), sos, 0); len(items) != 1 {
		t.Errorf("%d segments", len(items))
	}
}

// TestMediaStall checks that a trickle is accepted and a stall is not.
func TestMediaStall(t *testing.T) {
	r := newRig(t, func(r *rig) {
		r.cfg.StallTimeout = 400 * time.Millisecond
		r.readTimeout = 300 * time.Millisecond // shorter than the whole upload
	})
	sos := protocol.NewID()
	frame, err := r.c1.SealMedia(sos, "audio", 0, 9, make([]byte, 1000))
	r.check(err)
	slow := func(pause time.Duration) (int, error) {
		pr, pw := io.Pipe()
		go func() {
			for b := frame; len(b) > 0; {
				n := min(len(b), 150)
				if _, err := pw.Write(b[:n]); err != nil {
					return
				}
				b = b[n:]
				time.Sleep(pause)
			}
			pw.Close()
		}()
		defer pr.Close()
		return r.c1.PutMedia(t.Context(), client.MediaPath(sos, "audio", 0), 9, pr)
	}
	if code, err := slow(1500 * time.Millisecond); code == 201 {
		t.Error("stalled upload accepted", err)
	}
	if code, err := slow(80 * time.Millisecond); code != 201 {
		t.Error("slow but steady upload refused:", code, err)
	}
}

func TestPathTraversal(t *testing.T) {
	r := newRig(t, nil)
	secret := filepath.Join(filepath.Dir(r.dir), "secret")
	r.check(os.WriteFile(secret, []byte("secret"), 0o600))
	before, _ := filepath.Glob(filepath.Join(r.dir, "*"))
	up := []string{"..%2f..%2f..%2fsecret", "%2e%2e", "..", "..%5c..%5c..%5csecret", "C:%5csecret", "%00", "a%0ab",
		strings.Repeat("A", 22) + "%2f..", "%2fetc%2fpasswd"}
	id := protocol.NewID()
	for _, x := range up {
		for _, c := range [][3]string{
			{"GET", "/v1/media/" + x, r.p1.Token}, {"DELETE", "/v1/media/" + x, r.p1.Token},
			{"GET", "/v1/media/" + id + "/" + x + "/av/0", r.p1.Token}, {"GET", "/v1/media/" + id + "/" + id + "/" + x + "/0", r.p1.Token},
			{"GET", "/v1/media/" + id + "/" + id + "/av/" + x, r.p1.Token},
			{"PUT", "/v1/media/" + x + "/av/0", r.c1.Token}, {"PUT", "/v1/media/" + id + "/" + x + "/0", r.c1.Token},
			{"PUT", "/v1/media/" + id + "/av/" + x, r.c1.Token}, {"GET", "/v1/joins/" + x, r.p1.Token},
			{"GET", "/v1/joins/" + x + "/roster", ""}, {"POST", "/v1/joins/" + x + "/request", ""},
		} {
			code, body := r.raw(c[0], c[1], c[2], "{}", "X-Homeward-Started-At", "1")
			if code < 300 || code >= 500 || strings.Contains(body, "secret") {
				t.Errorf("%s %s: %d %s", c[0], c[1], code, body)
			}
		}
		if code, _ := r.raw("POST", "/v1/auth/challenge", "", `{"family":"`+strings.ReplaceAll(x, "%", "")+`","device":"x"}`); code != 400 {
			t.Errorf("challenge for %q: %d", x, code)
		}
	}
	after, _ := filepath.Glob(filepath.Join(r.dir, "*"))
	if len(after) != len(before) {
		t.Errorf("files appeared: %v", after)
	}
}

func TestStorageFull(t *testing.T) {
	r := newRig(t, func(r *rig) { r.opt.MaxBytes = 400_000 })
	ctx := t.Context()
	sos := protocol.NewID()
	codes := map[int]int{}
	for seq := range int64(8) {
		frame, err := r.c1.SealMedia(sos, "av", seq, 9, make([]byte, 60_000))
		r.check(err)
		code, _ := r.c1.PutMedia(ctx, client.MediaPath(sos, "av", seq), 9, bytes.NewReader(frame))
		codes[code]++
	}
	if codes[201] != 2 || codes[507] != 6 { // one phone gets half
		t.Errorf("%v", codes)
	}
	// An alert must still get through.
	r.send(r.c1, "parents", "queue", map[string]any{"t": "sos.start"})
	// Deleting the recording makes room again.
	if code, err := r.p1.Call(ctx, "DELETE", "/v1/media/"+sos, nil, nil); code != 204 {
		t.Error(code, err)
	}
	frame, err := r.c1.SealMedia(sos, "av", 9, 9, make([]byte, 60_000))
	r.check(err)
	if code, err := r.c1.PutMedia(ctx, client.MediaPath(sos, "av", 9), 9, bytes.NewReader(frame)); code != 201 {
		t.Error(code, err)
	}
}

func TestRateLimits(t *testing.T) {
	slow := Rate{0.001, 5}
	r := newRig(t, nil)
	ctx := t.Context()
	// Tighten two of the generous limits; the phones are logged in already.
	for _, l := range []*limiter{r.srv.ordinary, r.srv.challenge.one} {
		l.mu.Lock()
		l.rate, l.m = slow, map[string]*bucket{}
		l.mu.Unlock()
	}

	exhaust := func(fn func() error) {
		t.Helper()
		var err error
		for range 6 {
			err = fn()
		}
		r.want(429, err)
	}
	exhaust(func() error { _, _, err := r.c1.Send(ctx, "parents", "latest:location", hello); return err })
	_, _, err := r.c1.Send(ctx, "parents", "live", hello)
	r.want(429, err)
	// The SOS still gets through, and so does the other child's location.
	r.send(r.c1, "parents", "queue", map[string]any{"t": "sos.start"})
	r.send(r.c2, "parents", "latest:location", hello)
	sos := protocol.NewID()
	frame, err := r.c1.SealMedia(sos, "av", 0, 9, []byte("x"))
	r.check(err)
	if code, err := r.c1.PutMedia(ctx, client.MediaPath(sos, "av", 0), 9, bytes.NewReader(frame)); code != 201 {
		t.Error(code, err)
	}

	// Login counts against the address, and no session is needed to count.
	exhaust(func() error {
		_, err := r.p1.CallAs(ctx, "", "POST", "/v1/auth/challenge", map[string]string{"family": "x"}, nil)
		return err
	})
	stranger, err := client.NewPhone(r.ts.URL, "child", r.p1.Family)
	r.check(err)
	r.want(429, stranger.Login(ctx))
	// The claimed address is ignored unless a proxy is configured.
	if code, _ := r.raw("POST", "/v1/auth/challenge", "", "{}", "X-Forwarded-For", "203.0.113.9"); code != 429 {
		t.Error("X-Forwarded-For was believed:", code)
	}
	// Waiting helps.
	r.clock.add(time.Hour)
	r.want(401, stranger.Login(ctx))
}

func TestLimiterIsBounded(t *testing.T) {
	ck := &clock{}
	l := newLimiter(Rate{1, 2}, ck.now)
	for i := range maxBuckets + 500 {
		l.allow(fmt.Sprint(i))
	}
	if len(l.m) > maxBuckets {
		t.Errorf("%d buckets", len(l.m))
	}
	// Somebody who is over the limit must not get a fresh start by filling the table.
	for range 3 {
		l.allow("greedy")
	}
	for i := range 2000 {
		l.allow(fmt.Sprint("more", i))
	}
	if ok, _ := l.allow("greedy"); ok {
		t.Error("an empty bucket was dropped before fuller ones")
	}
	ck.add(time.Minute)
	if ok, _ := l.allow("another new caller"); !ok || len(l.m) > 2 {
		t.Errorf("idle buckets were not dropped: %d", len(l.m))
	}
}

func TestClientAddr(t *testing.T) {
	for _, c := range []struct {
		remote, xff string
		trust       bool
		want        string
	}{
		{"192.0.2.1:1234", "203.0.113.9", false, "192.0.2.1"},
		{"192.0.2.1:1234", "203.0.113.9", true, "203.0.113.9"},
		{"192.0.2.1:1234", "198.51.100.1, 203.0.113.9", true, "203.0.113.9"},
		{"192.0.2.1:1234", "", true, "192.0.2.1"},
		{"192.0.2.1:1234", "rubbish", true, "unknown"},
		{"[2001:db8:1:2:3::4]:1", "", false, "2001:db8:1:2::/64"},
		{"[::ffff:192.0.2.1]:1", "", false, "192.0.2.1"},
	} {
		r := httptest.NewRequest("GET", "/", nil)
		r.RemoteAddr = c.remote
		if c.xff != "" {
			r.Header.Set("X-Forwarded-For", c.xff)
		}
		if got, _ := addrKeys(clientAddr(r, c.trust)); got != c.want {
			t.Errorf("%+v: got %q", c, got)
		}
	}
}

func TestUploadSlots(t *testing.T) {
	r := newRig(t, nil)
	key := r.c1.Family.ID + "/" + r.c1.ID
	var ups []*upload
	for i := range 4 {
		u := &upload{path: fmt.Sprint(i)}
		if ups = append(ups, u); !r.srv.startUpload(key, u) {
			t.Fatal("refused too early")
		}
	}
	sos := protocol.NewID()
	frame, err := r.c1.SealMedia(sos, "av", 0, 9, []byte("x"))
	r.check(err)
	code, _ := r.c1.PutMedia(t.Context(), client.MediaPath(sos, "av", 0), 9, bytes.NewReader(frame))
	if code != 429 {
		t.Error(code)
	}
	for _, u := range ups {
		r.srv.endUpload(key, u)
	}
	if len(r.srv.uploads) != 0 {
		t.Error("slots leaked")
	}
}
