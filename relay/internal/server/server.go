// Package server is the relay's HTTP API, as described in section 8 of docs/PROTOCOL.md.
package server

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"math"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/pbassill/homeward/relay/internal/protocol"
	"github.com/pbassill/homeward/relay/internal/store"
)

const (
	maxSmallBody    = 4 << 10
	maxEnvelopeBody = 128 << 10
	maxRosterBody   = 64 << 10
)

// Config holds what the operator can set. Zero durations get defaults.
type Config struct {
	SetupToken   string // empty: creating families is disabled
	TrustProxy   bool
	PingInterval time.Duration // on an idle stream, at most 50 s
	StallTimeout time.Duration // how long one read or write on a long transfer may take
	Limits       Limits
	Now          func() time.Time
	Log          *slog.Logger
}

// Server handles requests. Create it with New and release it with Close.
type Server struct {
	cfg      Config
	st       *store.Store
	log      *slog.Logger
	hub      *hub
	sessions *sessions
	joins    *joins

	challenge, session, pairing                     addrLimiter
	known, ordinary, read, queue, queueBytes, media *limiter

	uploadMu sync.Mutex
	uploads  map[string][]*upload // by device

	dummyPub string // verified against when a device is unknown, so both cases take as long
	stop     chan struct{}
	stopOnce sync.Once
}

// New returns a server for st and starts its housekeeping.
func New(st *store.Store, cfg Config) *Server {
	if cfg.PingInterval <= 0 {
		cfg.PingInterval = 45 * time.Second
	}
	if cfg.StallTimeout <= 0 {
		cfg.StallTimeout = 30 * time.Second
	}
	if cfg.Limits == (Limits{}) {
		cfg.Limits = DefaultLimits()
	}
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Log == nil {
		cfg.Log = slog.New(slog.DiscardHandler)
	}
	dummy, err := protocol.NewSigningKey()
	if err != nil {
		panic(err)
	}
	lim := func(r Rate) *limiter { return newLimiter(r, cfg.Now) }
	s := &Server{
		cfg: cfg, st: st, log: cfg.Log,
		hub: newHub(), sessions: newSessions(cfg.Now), joins: newJoins(cfg.Now),
		challenge: newAddrLimiter(cfg.Limits.Challenge, cfg.Now),
		session:   newAddrLimiter(cfg.Limits.Session, cfg.Now),
		pairing:   newAddrLimiter(cfg.Limits.Pairing, cfg.Now),
		known:     lim(cfg.Limits.Known), ordinary: lim(cfg.Limits.Ordinary), read: lim(cfg.Limits.Read),
		queue: lim(cfg.Limits.Queue), queueBytes: lim(cfg.Limits.QueueBytes), media: lim(cfg.Limits.Media),
		uploads: map[string][]*upload{}, dummyPub: protocol.SignPub(dummy), stop: make(chan struct{}),
	}
	go s.housekeeping()
	return s
}

func (s *Server) housekeeping() {
	minute := time.NewTicker(time.Minute)
	hour := time.NewTicker(time.Hour)
	defer minute.Stop()
	defer hour.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-minute.C:
			s.sessions.sweep()
			s.joins.sweep()
			for _, l := range []interface{ sweep() }{s.challenge, s.session, s.pairing, s.known, s.ordinary,
				s.read, s.queue, s.queueBytes, s.media} {
				l.sweep()
			}
			s.st.Probe()
		case <-hour.C:
			s.st.Sweep()
		}
	}
}

// Close ends every open stream and refuses new ones. Call it before http.Server.Shutdown,
// which would otherwise wait for the streams.
func (s *Server) Close() {
	s.stopOnce.Do(func() { close(s.stop) })
	s.hub.closeAll()
}

// Handler returns the routes.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		if !s.st.Healthy() {
			w.WriteHeader(http.StatusServiceUnavailable)
			io.WriteString(w, "cannot write to disk")
			return
		}
		io.WriteString(w, "ok")
	})
	mux.HandleFunc("POST /v1/auth/challenge", s.login("challenge", s.challenge, s.postChallenge))
	mux.HandleFunc("POST /v1/auth/session", s.login("session", s.session, s.postSession))
	mux.HandleFunc("POST /v1/families", s.perAddress(s.pairing, s.postFamilies))
	mux.HandleFunc("POST /v1/joins/{joinId}/request", s.perAddress(s.pairing, s.postJoinRequest))
	mux.HandleFunc("GET /v1/joins/{joinId}/roster", s.perAddress(s.pairing, s.getJoinRoster))

	mux.HandleFunc("GET /v1/roster", s.device("", s.read, s.getRoster))
	mux.HandleFunc("GET /v1/rosters", s.device("", s.read, s.getRosters))
	mux.HandleFunc("PUT /v1/roster", s.device(protocol.RoleParent, s.ordinary, s.putRoster))
	mux.HandleFunc("POST /v1/joins", s.device(protocol.RoleParent, s.ordinary, s.postJoins))
	mux.HandleFunc("GET /v1/joins/{joinId}", s.device(protocol.RoleParent, s.read, s.getJoin))
	mux.HandleFunc("POST /v1/envelopes", s.device("", nil, s.postEnvelopes)) // limited by retain
	mux.HandleFunc("GET /v1/envelopes", s.device("", s.read, s.getEnvelopes))
	mux.HandleFunc("GET /v1/stream", s.device("", s.read, s.getStream))
	mux.HandleFunc("PUT /v1/media/{sosId}/{track}/{seq}", s.device(protocol.RoleChild, s.media, s.putMedia))
	mux.HandleFunc("GET /v1/media", s.device(protocol.RoleParent, s.read, s.listRecordings))
	mux.HandleFunc("DELETE /v1/media", s.device(protocol.RoleParent, s.ordinary, s.deleteDeviceMedia))
	mux.HandleFunc("GET /v1/media/{sosId}", s.device(protocol.RoleParent, s.read, s.listMedia))
	mux.HandleFunc("GET /v1/media/{sosId}/{device}/{track}/{seq}", s.device(protocol.RoleParent, s.read, s.getMedia))
	mux.HandleFunc("DELETE /v1/media/{sosId}", s.device(protocol.RoleParent, s.ordinary, s.deleteMedia))
	mux.HandleFunc("/", func(w http.ResponseWriter, _ *http.Request) { fail(w, http.StatusNotFound, "not_found") })
	return s.logged(mux)
}

// recorder notes the outcome for the log. Unwrap keeps http.ResponseController working.
type recorder struct {
	http.ResponseWriter
	status int
	bytes  int64
	device string
}

func (r *recorder) WriteHeader(code int) {
	if r.status == 0 {
		r.status = code
	}
	r.ResponseWriter.WriteHeader(code)
}

func (r *recorder) Write(b []byte) (int, error) {
	if r.status == 0 {
		r.status = http.StatusOK
	}
	n, err := r.ResponseWriter.Write(b)
	r.bytes += int64(n)
	return n, err
}

func (r *recorder) Unwrap() http.ResponseWriter { return r.ResponseWriter }

// logged writes one line a request. It logs the route, not the path, because a join id in a
// path is as good as a ticket for ten minutes. Addresses, tokens and bodies are never logged.
func (s *Server) logged(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		rec := &recorder{ResponseWriter: w}
		defer func() {
			if r.Pattern == "GET /healthz" {
				return
			}
			route := r.Pattern
			if route == "" || route == "/" {
				route = "unknown"
			}
			s.log.Info("request", "route", route, "status", rec.status, "bytes", rec.bytes,
				"ms", time.Since(start).Milliseconds(), "device", rec.device)
		}()
		next.ServeHTTP(rec, r)
	})
}

func reply(w http.ResponseWriter, status int, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		fail(w, http.StatusInternalServerError, "internal")
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	w.Write(append(b, '\n'))
}

func fail(w http.ResponseWriter, status int, code string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	io.WriteString(w, `{"error":"`+code+"\"}\n")
}

// passed answers the request if a limiter refused it.
func passed(w http.ResponseWriter, ok bool, wait time.Duration) bool {
	if !ok {
		w.Header().Set("Retry-After", strconv.Itoa(int(math.Ceil(wait.Seconds()))))
		fail(w, http.StatusTooManyRequests, "rate_limited")
	}
	return ok
}

func (s *Server) limited(w http.ResponseWriter, l *limiter, key string) bool {
	ok, wait := l.allow(key)
	return !passed(w, ok, wait)
}

func (s *Server) perAddress(l addrLimiter, h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if ok, wait := l.allow(clientAddr(r, s.cfg.TrustProxy)); passed(w, ok, wait) {
			h(w, r)
		}
	}
}

// login wraps the two calls that open a session.
//
// They are limited by address, but a phone shares its address with strangers: on a school's
// Wi-Fi, or behind a mobile network's NAT. If those use up the limit, a phone that is in a
// roster still has a small one of its own. Without a session it could not send an SOS.
func (s *Server) login(name string, l addrLimiter, h func(http.ResponseWriter, authRequest)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		addr := clientAddr(r, s.cfg.TrustProxy)
		var q authRequest
		body, readErr := io.ReadAll(http.MaxBytesReader(w, r.Body, maxSmallBody))
		jsonErr := protocol.DecodeExact(body, &q)
		valid := readErr == nil && jsonErr == nil && protocol.ValidID(q.Family) && protocol.ValidID(q.Device)
		ok, wait := l.allow(addr)
		if !ok && valid {
			if _, known := s.member(q.Family, q.Device); known {
				key, _ := addrKeys(addr)
				ok, wait = s.known.allow(name + " " + key + " " + q.Family + "/" + q.Device)
			}
		}
		switch {
		case !passed(w, ok, wait):
		case readErr != nil:
			failRead(w, readErr)
		case jsonErr != nil:
			fail(w, http.StatusBadRequest, "bad_json")
		case !valid:
			fail(w, http.StatusBadRequest, "bad_id")
		default:
			h(w, q)
		}
	}
}

func (s *Server) member(family, device string) (protocol.Device, bool) {
	fam := s.st.Family(family)
	if fam == nil {
		return protocol.Device{}, false
	}
	roster, _ := fam.Roster()
	return roster.Device(device)
}

// caller is an authenticated phone.
type caller struct {
	protocol.Device
	fam *store.Family
}

func (c caller) key() string { return c.fam.ID() + "/" + c.ID }

func bearer(r *http.Request) string {
	scheme, token, _ := strings.Cut(r.Header.Get("Authorization"), " ")
	if !strings.EqualFold(scheme, "Bearer") {
		return ""
	}
	return strings.TrimSpace(token)
}

// device wraps handlers that need a session. The role always comes from the current roster,
// never from the session.
func (s *Server) device(role string, l *limiter, h func(http.ResponseWriter, *http.Request, caller)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		c, ok := s.identify(r)
		if !ok {
			w.Header().Set("WWW-Authenticate", "Bearer")
			fail(w, http.StatusUnauthorized, "unauthorized")
			return
		}
		if rec, ok := w.(*recorder); ok {
			rec.device = c.ID[:6]
		}
		if role != "" && c.Role != role {
			fail(w, http.StatusForbidden, "forbidden")
			return
		}
		if l != nil && s.limited(w, l, c.key()) {
			return
		}
		h(w, r, c)
	}
}

func (s *Server) identify(r *http.Request) (caller, bool) {
	token := bearer(r)
	if token == "" {
		return caller{}, false
	}
	ses, ok := s.sessions.lookup(token)
	if !ok {
		return caller{}, false
	}
	fam := s.st.Family(ses.family)
	if fam == nil {
		return caller{}, false
	}
	roster, _ := fam.Roster()
	d, ok := roster.Device(ses.device)
	if !ok || d.SignPub != ses.signPub {
		return caller{}, false
	}
	return caller{d, fam}, true
}

// readJSON decodes a small JSON body. It answers the request itself when that fails.
func readJSON(w http.ResponseWriter, r *http.Request, limit int64, v any) bool {
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err != nil {
		failRead(w, err)
		return false
	}
	if err := protocol.DecodeExact(b, v); err != nil {
		fail(w, http.StatusBadRequest, "bad_json")
		return false
	}
	return true
}

func failRead(w http.ResponseWriter, err error) {
	var tooBig *http.MaxBytesError
	if errors.As(err, &tooBig) {
		fail(w, http.StatusRequestEntityTooLarge, "too_large")
		return
	}
	// The connection's fault, not the request's: the phone must try again, so it must not be a
	// status that says the request was wrong.
	if errors.Is(err, os.ErrDeadlineExceeded) || errors.Is(err, errCancelled) {
		fail(w, http.StatusRequestTimeout, "timeout")
		return
	}
	fail(w, http.StatusRequestTimeout, "incomplete_body")
}

// failWith maps errors from the store and protocol packages. The text of an error never
// reaches the client; unexpected ones are logged.
func (s *Server) failWith(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, store.ErrNotMember):
		fail(w, http.StatusUnauthorized, "unauthorized")
	case errors.Is(err, protocol.ErrForbidden):
		fail(w, http.StatusForbidden, "forbidden")
	case errors.Is(err, protocol.ErrBadSignature):
		fail(w, http.StatusBadRequest, "bad_signature")
	case errors.Is(err, protocol.ErrRosterIssuer):
		fail(w, http.StatusForbidden, "roster_issuer")
	case errors.Is(err, protocol.ErrRosterInvalid):
		fail(w, http.StatusBadRequest, "bad_roster")
	case errors.Is(err, protocol.ErrStaleRoster):
		fail(w, http.StatusConflict, "stale_roster")
	case errors.Is(err, store.ErrExists):
		fail(w, http.StatusConflict, "exists")
	case errors.Is(err, store.ErrSegmentConflict):
		fail(w, http.StatusConflict, "segment_conflict")
	case errors.Is(err, store.ErrTooLong):
		fail(w, http.StatusRequestEntityTooLarge, "too_large")
	case errors.Is(err, store.ErrIDConflict):
		fail(w, http.StatusConflict, "id_conflict")
	case errors.Is(err, store.ErrUnknownRecipient):
		fail(w, http.StatusBadRequest, "unknown_recipient")
	case errors.Is(err, store.ErrTooManySlots):
		fail(w, http.StatusInsufficientStorage, "too_many_slots")
	case errors.Is(err, store.ErrFull):
		fail(w, http.StatusInsufficientStorage, "storage_full")
	case errors.Is(err, store.ErrNotFound):
		fail(w, http.StatusNotFound, "not_found")
	default:
		s.log.Error("request failed", "err", err)
		fail(w, http.StatusInternalServerError, "internal")
	}
}

type authRequest struct {
	Family    string `json:"family"`
	Device    string `json:"device"`
	Challenge string `json:"challenge"`
	Sig       string `json:"sig"`
}

func (s *Server) postChallenge(w http.ResponseWriter, q authRequest) {
	c, exp := s.sessions.challenge(q.Family, q.Device)
	reply(w, http.StatusOK, map[string]any{"challenge": c, "expiresAt": exp.UnixMilli()})
}

func (s *Server) postSession(w http.ResponseWriter, q authRequest) {
	pub := s.dummyPub
	d, known := s.member(q.Family, q.Device)
	if known {
		pub = d.SignPub
	}
	msg, err := protocol.AuthString(q.Family, q.Device, q.Challenge)
	ok := err == nil && s.sessions.challengeValid(q.Challenge, q.Family, q.Device)
	// Always verify, so that an unknown device takes as long as a wrong signature.
	ok = protocol.Verify(pub, msg, q.Sig) == nil && ok && known
	if ok {
		var token string
		var exp time.Time
		token, exp, ok = s.sessions.open(q.Challenge, session{family: q.Family, device: q.Device, signPub: pub})
		if ok {
			reply(w, http.StatusOK, map[string]any{"token": token, "expiresAt": exp.UnixMilli()})
			return
		}
	}
	fail(w, http.StatusUnauthorized, "unauthorized")
}

func (s *Server) postFamilies(w http.ResponseWriter, r *http.Request) {
	if s.cfg.SetupToken == "" {
		fail(w, http.StatusForbidden, "setup_disabled")
		return
	}
	got, want := sha256.Sum256([]byte(bearer(r))), sha256.Sum256([]byte(s.cfg.SetupToken))
	if subtle.ConstantTimeCompare(got[:], want[:]) != 1 {
		fail(w, http.StatusUnauthorized, "unauthorized")
		return
	}
	var sr protocol.SignedRoster
	if !readJSON(w, r, maxRosterBody, &sr) {
		return
	}
	if _, err := s.st.Create(sr); err != nil {
		s.failWith(w, err)
		return
	}
	s.log.Info("family created")
	reply(w, http.StatusCreated, struct{}{})
}

func (s *Server) getRoster(w http.ResponseWriter, _ *http.Request, c caller) {
	_, sr := c.fam.Roster()
	reply(w, http.StatusOK, sr)
}

// getRosters serves the steps that lead to the current roster, for a phone that does not know
// the parent who signed it.
func (s *Server) getRosters(w http.ResponseWriter, r *http.Request, c caller) {
	after, ok := queryInt(r, "after", 0, protocol.MaxTimestamp)
	if !ok {
		fail(w, http.StatusBadRequest, "bad_query")
		return
	}
	items, next := c.fam.Rosters(after)
	reply(w, http.StatusOK, map[string]any{"items": items, "next": next})
}

func (s *Server) putRoster(w http.ResponseWriter, r *http.Request, c caller) {
	var sr protocol.SignedRoster
	if !readJSON(w, r, maxRosterBody, &sr) {
		return
	}
	old, _ := c.fam.Roster()
	changed, err := c.fam.PutRoster(sr)
	if err != nil {
		s.failWith(w, err)
		return
	}
	if changed {
		// Every request and every stream batch checks the current roster too, so nothing gets
		// through between storing it and ending the sessions here.
		now, _ := c.fam.Roster()
		s.sessions.rosterChanged(old, now)
		s.hub.rosterChanged(old, now)
		s.log.Info("roster changed", "version", now.Version, "devices", len(now.Devices))
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) postJoins(w http.ResponseWriter, r *http.Request, c caller) {
	var q struct {
		JoinID string `json:"joinId"`
	}
	if !readJSON(w, r, maxSmallBody, &q) {
		return
	}
	if !protocol.ValidID(q.JoinID) {
		fail(w, http.StatusBadRequest, "bad_id")
		return
	}
	exp, code := s.joins.create(q.JoinID, c.fam.ID(), c.ID)
	switch code {
	case "":
		reply(w, http.StatusCreated, map[string]any{"joinId": q.JoinID, "expiresAt": exp.UnixMilli()})
	case "too_many_joins":
		fail(w, http.StatusTooManyRequests, code)
	default:
		fail(w, http.StatusConflict, code)
	}
}

func (s *Server) postJoinRequest(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("joinId")
	var q protocol.JoinRequest
	if !readJSON(w, r, maxSmallBody, &q) {
		return
	}
	if !protocol.ValidID(id) || q.Validate() != nil {
		fail(w, http.StatusBadRequest, "bad_request")
		return
	}
	j, first, code := s.joins.request(id, q)
	switch code {
	case "":
		if first {
			s.hub.join(j.family, j.creator, j.id)
		}
		reply(w, http.StatusAccepted, struct{}{})
	case "not_found":
		fail(w, http.StatusNotFound, code)
	default:
		fail(w, http.StatusConflict, code)
	}
}

func (s *Server) getJoin(w http.ResponseWriter, r *http.Request, c caller) {
	j, ok := s.joins.get(r.PathValue("joinId"))
	if !ok || j.family != c.fam.ID() || j.creator != c.ID {
		fail(w, http.StatusNotFound, "not_found")
		return
	}
	if j.req == nil {
		reply(w, http.StatusOK, map[string]string{"state": "waiting"})
		return
	}
	reply(w, http.StatusOK, map[string]string{"state": "requested",
		"device": j.req.Device, "signPub": j.req.SignPub, "mac": j.req.MAC})
}

func (s *Server) getJoinRoster(w http.ResponseWriter, r *http.Request) {
	j, ok := s.joins.get(r.PathValue("joinId"))
	if !ok {
		fail(w, http.StatusNotFound, "not_found")
		return
	}
	if j.req != nil {
		if fam := s.st.Family(j.family); fam != nil {
			if sr, ok := fam.JoinRoster(j.creator, j.req.Device, j.req.SignPub); ok {
				reply(w, http.StatusOK, sr)
				return
			}
		}
	}
	reply(w, http.StatusOK, map[string]string{"state": "waiting"})
}

func (s *Server) postEnvelopes(w http.ResponseWriter, r *http.Request, c caller) {
	var env protocol.Envelope
	if !readJSON(w, r, maxEnvelopeBody, &env) {
		return
	}
	if err := env.Validate(); err != nil {
		fail(w, http.StatusBadRequest, "bad_envelope")
		return
	}
	if env.Family != c.fam.ID() || env.From != c.ID {
		fail(w, http.StatusForbidden, "forbidden")
		return
	}
	l := s.ordinary
	if env.Retain == protocol.RetainQueue {
		l = s.queue
	}
	if s.limited(w, l, c.key()) {
		return
	}
	if env.Retain == protocol.RetainQueue && c.Role == protocol.RoleChild {
		const header = 600 // about what the other members take
		if ok, wait := s.queueBytes.take(c.key(), float64(min(len(env.CT), protocol.MaxChildCTBytes*4/3)+header)); !passed(w, ok, wait) {
			return
		}
	}
	rcpt, err := c.fam.Post(&env)
	if err != nil {
		s.failWith(w, err)
		return
	}
	switch {
	case rcpt.Duplicate:
	case env.Retain == protocol.RetainLive:
		line, err := envelopeLine(0, rcpt.ReceivedAt, &env)
		if err != nil {
			s.failWith(w, err)
			return
		}
		roster, _ := c.fam.Roster()
		s.hub.live(roster, env.From, env.To, line)
	default:
		s.hub.stored(env.Family)
	}
	reply(w, http.StatusAccepted, rcpt)
}

func queryInt(r *http.Request, name string, def, max int64) (int64, bool) {
	v := r.URL.Query().Get(name)
	if v == "" {
		return def, true
	}
	n, err := protocol.ParseUint(v, max)
	return n, err == nil
}

func (s *Server) getEnvelopes(w http.ResponseWriter, r *http.Request, c caller) {
	after, ok1 := queryInt(r, "after", 0, protocol.MaxTimestamp)
	limit, ok2 := queryInt(r, "limit", 100, 200)
	if !ok1 || !ok2 || limit < 1 {
		fail(w, http.StatusBadRequest, "bad_query")
		return
	}
	items, next, err := c.fam.After(c.ID, c.SignPub, after, int(limit))
	if err != nil {
		s.failWith(w, err)
		return
	}
	reply(w, http.StatusOK, map[string]any{"items": items, "next": next})
}
