// Package client is a phone without a screen: enough of the app's side of the protocol to
// test a relay through its real HTTP API. The simulator and the server tests use it.
package client

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ecdsa"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"time"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

// Family is what all phones of a family share. Only parents get ParentsPriv.
type Family struct {
	ID          string
	Key         []byte
	ParentsPub  string
	ParentsPriv *ecdh.PrivateKey
}

// NewFamily makes the keys a first parent makes.
func NewFamily() (Family, error) {
	k, err := protocol.NewECDH()
	if err != nil {
		return Family{}, err
	}
	return Family{ID: protocol.NewID(), Key: protocol.RandomBytes(protocol.KeyBytes),
		ParentsPub: protocol.EncodeB64(k.PublicKey().Bytes()), ParentsPriv: k}, nil
}

// Phone is one simulated phone. It is not safe for concurrent use, except that Open may run
// beside other calls while the roster does not change.
type Phone struct {
	Base   string // relay origin, without a trailing slash
	HTTP   *http.Client
	Family Family
	ID     string
	Role   string
	Sign   *ecdsa.PrivateKey
	Token  string
	Roster *protocol.Roster
	Signed protocol.SignedRoster // Roster as it was signed
	seen   map[string]bool
}

// NewPhone makes a phone with a fresh id and signing key.
func NewPhone(base, role string, fam Family) (*Phone, error) {
	k, err := protocol.NewSigningKey()
	if err != nil {
		return nil, err
	}
	if role == protocol.RoleChild {
		fam.ParentsPriv = nil
	}
	return &Phone{Base: base, HTTP: http.DefaultClient, Family: fam, ID: protocol.NewID(), Role: role,
		Sign: k, seen: map[string]bool{}}, nil
}

// StatusError is any answer that is not a success.
type StatusError struct {
	Status int
	Code   string
}

func (e *StatusError) Error() string { return fmt.Sprintf("relay answered %d %s", e.Status, e.Code) }

// StatusOf returns the HTTP status behind err, or 0.
func StatusOf(err error) int {
	var s *StatusError
	if errors.As(err, &s) {
		return s.Status
	}
	return 0
}

func (p *Phone) send(ctx context.Context, method, path, token string, header http.Header, body io.Reader) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, p.Base+path, body)
	if err != nil {
		return nil, err
	}
	for k, v := range header {
		req.Header[k] = v
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	res, err := p.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode/100 == 2 {
		return res, nil
	}
	defer res.Body.Close()
	var e struct {
		Error string `json:"error"`
	}
	json.NewDecoder(io.LimitReader(res.Body, 4096)).Decode(&e)
	return nil, &StatusError{res.StatusCode, e.Error}
}

// CallAs makes a JSON call with an explicit bearer token and returns the status.
func (p *Phone) CallAs(ctx context.Context, token, method, path string, in, out any) (int, error) {
	var body io.Reader
	if in != nil {
		b, err := json.Marshal(in)
		if err != nil {
			return 0, err
		}
		body = bytes.NewReader(b)
	}
	res, err := p.send(ctx, method, path, token, nil, body)
	if err != nil {
		return StatusOf(err), err
	}
	defer res.Body.Close()
	if out != nil {
		if err := json.NewDecoder(res.Body).Decode(out); err != nil {
			return res.StatusCode, err
		}
	}
	return res.StatusCode, nil
}

// Call makes a JSON call with the phone's session.
func (p *Phone) Call(ctx context.Context, method, path string, in, out any) (int, error) {
	return p.CallAs(ctx, p.Token, method, path, in, out)
}

// Device returns the phone's roster entry with its name sealed.
func (p *Phone) Device(name string) (protocol.Device, error) {
	nonce := protocol.RandomBytes(protocol.NonceBytes)
	ct, err := protocol.SealName(p.Family.Key, nonce, p.Family.ID, p.ID, name)
	return protocol.Device{ID: p.ID, Role: p.Role, SignPub: protocol.SignPub(p.Sign),
		NameNonce: protocol.EncodeB64(nonce), NameCt: ct}, err
}

// NextRoster builds the roster that follows the one the phone holds.
func (p *Phone) NextRoster(devices ...protocol.Device) *protocol.Roster {
	v := int64(1)
	if p.Roster != nil {
		v = p.Roster.Version + 1
	}
	return &protocol.Roster{V: 1, Family: p.Family.ID, Version: v, TS: time.Now().UnixMilli(), Devices: devices}
}

// CreateFamily publishes the first roster.
func (p *Phone) CreateFamily(ctx context.Context, setupToken, name string) error {
	d, err := p.Device(name)
	if err != nil {
		return err
	}
	r := p.NextRoster(d)
	sr, err := protocol.SignRoster(r, p.ID, p.Sign)
	if err != nil {
		return err
	}
	if _, err := p.CallAs(ctx, setupToken, "POST", "/v1/families", sr, nil); err != nil {
		return err
	}
	p.Roster, p.Signed = r, sr
	return nil
}

// PublishRoster signs a roster with the given devices and sends it.
func (p *Phone) PublishRoster(ctx context.Context, devices ...protocol.Device) error {
	r := p.NextRoster(devices...)
	sr, err := protocol.SignRoster(r, p.ID, p.Sign)
	if err != nil {
		return err
	}
	if _, err := p.Call(ctx, "PUT", "/v1/roster", sr, nil); err != nil {
		return err
	}
	p.Roster, p.Signed = r, sr
	return nil
}

// FetchRoster brings the phone and the relay to the same roster, as section 8.2 describes. The
// relay may be ahead by several steps, or behind after it was restored from a backup.
func (p *Phone) FetchRoster(ctx context.Context) error {
	var sr protocol.SignedRoster
	if _, err := p.Call(ctx, "GET", "/v1/roster", nil, &sr); err != nil {
		return err
	}
	if sr == p.Signed {
		return nil
	}
	r, err := protocol.VerifyNext(p.Roster, sr)
	if err == nil {
		p.Roster, p.Signed = r, sr
		return nil
	}
	// Not verified: good enough to choose between asking and telling, and for nothing else.
	theirs, perr := sr.Parse()
	switch {
	case perr != nil:
		return perr
	case theirs.Version > p.Roster.Version:
		return p.followChain(ctx)
	case theirs.Version < p.Roster.Version && p.Role == protocol.RoleParent:
		return p.repairRelay(ctx)
	}
	return nil
}

// Rosters fetches a page of the roster chain.
func (p *Phone) Rosters(ctx context.Context, after int64) ([]protocol.SignedRoster, int64, error) {
	var out struct {
		Items []protocol.SignedRoster `json:"items"`
		Next  int64                   `json:"next"`
	}
	_, err := p.Call(ctx, "GET", fmt.Sprintf("/v1/rosters?after=%d", after), nil, &out)
	return out.Items, out.Next, err
}

func (p *Phone) followChain(ctx context.Context) error {
	for {
		steps, _, err := p.Rosters(ctx, p.Roster.Version)
		if err != nil || len(steps) == 0 {
			return err
		}
		r, n, err := protocol.VerifyChain(p.Roster, steps)
		if n > 0 {
			p.Roster, p.Signed = r, steps[n-1]
		}
		if err != nil {
			return err
		}
	}
}

// repairRelay gives an older relay the roster this parent holds. The relay refuses it if it does
// not know the parent who signed it. It does know this one, or there would be no session.
func (p *Phone) repairRelay(ctx context.Context) error {
	_, err := p.Call(ctx, "PUT", "/v1/roster", p.Signed, nil)
	if StatusOf(err) == http.StatusForbidden {
		return p.PublishRoster(ctx, p.Roster.Devices...)
	}
	return err
}

// Login opens a session.
func (p *Phone) Login(ctx context.Context) error {
	var c struct {
		Challenge string `json:"challenge"`
	}
	who := map[string]string{"family": p.Family.ID, "device": p.ID}
	if _, err := p.CallAs(ctx, "", "POST", "/v1/auth/challenge", who, &c); err != nil {
		return err
	}
	msg, err := protocol.AuthString(p.Family.ID, p.ID, c.Challenge)
	if err != nil {
		return err
	}
	sig, err := protocol.Sign(p.Sign, msg)
	if err != nil {
		return err
	}
	who["challenge"], who["sig"] = c.Challenge, sig
	var t struct {
		Token string `json:"token"`
	}
	if _, err := p.CallAs(ctx, "", "POST", "/v1/auth/session", who, &t); err != nil {
		return err
	}
	p.Token = t.Token
	return nil
}

// Pairing is the content of a pairing code.
type Pairing struct {
	V           int    `json:"v"`
	Relay       string `json:"relay"`
	Family      string `json:"family"`
	JoinID      string `json:"joinId"`
	JoinSecret  string `json:"joinSecret"`
	Issuer      string `json:"issuer"`
	IssuerPub   string `json:"issuerPub"`
	Role        string `json:"role"`
	FamilyKey   string `json:"familyKey"`
	ParentsPub  string `json:"parentsPub"`
	ParentsPriv string `json:"parentsPriv,omitempty"`
	ExpiresAt   int64  `json:"expiresAt"`
}

// StartPairing opens a join on the relay and returns the code to show.
func (p *Phone) StartPairing(ctx context.Context, role string) (Pairing, error) {
	code := Pairing{V: 1, Relay: p.Base, Family: p.Family.ID, JoinID: protocol.NewID(),
		JoinSecret: protocol.EncodeB64(protocol.RandomBytes(32)), Issuer: p.ID,
		IssuerPub: protocol.SignPub(p.Sign), Role: role, FamilyKey: protocol.EncodeB64(p.Family.Key),
		ParentsPub: p.Family.ParentsPub, ExpiresAt: time.Now().Add(10 * time.Minute).UnixMilli()}
	if role == protocol.RoleParent {
		code.ParentsPriv = protocol.EncodeB64(p.Family.ParentsPriv.Bytes())
	}
	_, err := p.Call(ctx, "POST", "/v1/joins", map[string]string{"joinId": code.JoinID}, nil)
	return code, err
}

// Scan makes a new phone from a pairing code and asks to join.
func Scan(ctx context.Context, hc *http.Client, code Pairing) (*Phone, error) {
	key, err := protocol.DecodeB64(code.FamilyKey)
	if err != nil {
		return nil, err
	}
	fam := Family{ID: code.Family, Key: key, ParentsPub: code.ParentsPub}
	if code.ParentsPriv != "" {
		raw, err := protocol.DecodeB64(code.ParentsPriv)
		if err != nil {
			return nil, err
		}
		if fam.ParentsPriv, err = ecdh.P256().NewPrivateKey(raw); err != nil {
			return nil, err
		}
	}
	p, err := NewPhone(code.Relay, code.Role, fam)
	if err != nil {
		return nil, err
	}
	p.HTTP = hc
	req, err := p.JoinRequest(code)
	if err != nil {
		return nil, err
	}
	_, err = p.CallAs(ctx, "", "POST", "/v1/joins/"+code.JoinID+"/request", req, nil)
	return p, err
}

// JoinRequest builds the request a joining phone sends.
func (p *Phone) JoinRequest(code Pairing) (protocol.JoinRequest, error) {
	req := protocol.JoinRequest{Device: p.ID, SignPub: protocol.SignPub(p.Sign)}
	secret, err := protocol.DecodeB64(code.JoinSecret)
	if err != nil {
		return req, err
	}
	req.MAC, err = protocol.JoinMAC(secret, code.Family, code.JoinID, req.Device, req.SignPub)
	return req, err
}

// AcceptJoin checks the joining phone's MAC and adds it to the roster under name.
func (p *Phone) AcceptJoin(ctx context.Context, code Pairing, name string) error {
	var st struct {
		State string `json:"state"`
		protocol.JoinRequest
	}
	if _, err := p.Call(ctx, "GET", "/v1/joins/"+code.JoinID, nil, &st); err != nil {
		return err
	}
	if st.State != "requested" {
		return fmt.Errorf("join is %q, not requested", st.State)
	}
	secret, err := protocol.DecodeB64(code.JoinSecret)
	if err != nil {
		return err
	}
	if err := protocol.CheckJoinMAC(secret, p.Family.ID, code.JoinID, st.Device, st.SignPub, st.MAC); err != nil {
		return err
	}
	nonce := protocol.RandomBytes(protocol.NonceBytes)
	ct, err := protocol.SealName(p.Family.Key, nonce, p.Family.ID, st.Device, name)
	if err != nil {
		return err
	}
	// The role comes from the code we showed, not from the phone.
	d := protocol.Device{ID: st.Device, Role: code.Role, SignPub: st.SignPub,
		NameNonce: protocol.EncodeB64(nonce), NameCt: ct}
	return p.PublishRoster(ctx, append(append([]protocol.Device{}, p.Roster.Devices...), d)...)
}

// ErrWaiting means the parent has not added the phone yet.
var ErrWaiting = errors.New("still waiting for the parent")

// FinishJoin fetches and verifies the first roster, then opens a session.
func (p *Phone) FinishJoin(ctx context.Context, code Pairing) error {
	var st struct {
		State string `json:"state"`
		protocol.SignedRoster
	}
	if _, err := p.CallAs(ctx, "", "GET", "/v1/joins/"+code.JoinID+"/roster", nil, &st); err != nil {
		return err
	}
	if st.State == "waiting" {
		return ErrWaiting
	}
	r, err := protocol.VerifyFirstFromIssuer(st.SignedRoster, code.Family, code.Issuer, code.IssuerPub)
	if err != nil {
		return err
	}
	p.Roster, p.Signed = r, st.SignedRoster
	return p.Login(ctx)
}

// Seal builds a signed envelope. Children seal to the parents, parents use the family key.
func (p *Phone) Seal(to, retain string, payload any) (*protocol.Envelope, error) {
	pt, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	e := &protocol.Envelope{V: 1, ID: protocol.NewID(), Family: p.Family.ID, From: p.ID, To: to,
		Retain: retain, TS: time.Now().UnixMilli()}
	nonce := protocol.RandomBytes(protocol.NonceBytes)
	if p.Role == protocol.RoleParent {
		err = e.SealF(p.Family.Key, nonce, pt)
	} else {
		var eph *ecdh.PrivateKey
		if eph, err = protocol.NewECDH(); err == nil {
			err = e.SealP(p.Family.ParentsPub, eph, nonce, pt)
		}
	}
	if err != nil {
		return nil, err
	}
	return e, e.SignWith(p.Sign)
}

// Receipt is the relay's answer to an envelope.
type Receipt struct {
	Cursor     int64 `json:"cursor"`
	ReceivedAt int64 `json:"receivedAt"`
}

// Post sends an envelope.
func (p *Phone) Post(ctx context.Context, e *protocol.Envelope) (Receipt, error) {
	var r Receipt
	_, err := p.Call(ctx, "POST", "/v1/envelopes", e, &r)
	return r, err
}

// Send seals and posts in one step.
func (p *Phone) Send(ctx context.Context, to, retain string, payload any) (*protocol.Envelope, Receipt, error) {
	e, err := p.Seal(to, retain, payload)
	if err != nil {
		return nil, Receipt{}, err
	}
	r, err := p.Post(ctx, e)
	return e, r, err
}

// ErrSeen means the envelope was processed before.
var ErrSeen = errors.New("envelope already processed")

// Payload is a decrypted payload.
type Payload map[string]any

// Type returns the payload type.
func (m Payload) Type() string { s, _ := m["t"].(string); return s }

// Open applies the receiver checks of section 4.3 in order and decrypts.
func (p *Phone) Open(e *protocol.Envelope) (Payload, error) {
	if err := e.Validate(); err != nil {
		return nil, err
	}
	d, ok := p.Roster.Device(e.From)
	if !ok || e.Family != p.Family.ID {
		return nil, errors.New("sender is not in the roster")
	}
	if err := e.VerifySig(d.SignPub); err != nil {
		return nil, err
	}
	if err := protocol.CheckSend(d.Role, e); err != nil {
		return nil, err
	}
	if p.seen[e.ID] {
		return nil, ErrSeen
	}
	pt, err := e.Open(p.Family.Key, p.Family.ParentsPriv)
	if err != nil {
		return nil, err
	}
	var m Payload
	if err := json.Unmarshal(pt, &m); err != nil {
		return nil, err
	}
	p.seen[e.ID] = true
	return m, nil
}

// Item is one line of a stream or one entry of a page.
type Item struct {
	Type       string             `json:"type"`
	Cursor     int64              `json:"cursor"`
	ReceivedAt int64              `json:"receivedAt"`
	Envelope   *protocol.Envelope `json:"envelope"`
	JoinID     string             `json:"joinId"`
}

// Page fetches stored envelopes.
func (p *Phone) Page(ctx context.Context, after int64, limit int) ([]Item, int64, error) {
	var out struct {
		Items []Item `json:"items"`
		Next  int64  `json:"next"`
	}
	_, err := p.Call(ctx, "GET", fmt.Sprintf("/v1/envelopes?after=%d&limit=%d", after, limit), nil, &out)
	return out.Items, out.Next, err
}

// Stream is an open event stream.
type Stream struct {
	body   io.ReadCloser
	cancel context.CancelFunc
	br     *bufio.Reader
}

// Stream opens the event stream.
func (p *Phone) Stream(ctx context.Context, after int64) (*Stream, error) {
	ctx, cancel := context.WithCancel(ctx)
	res, err := p.send(ctx, "GET", "/v1/stream?after="+strconv.FormatInt(after, 10), p.Token, nil, nil)
	if err != nil {
		cancel()
		return nil, err
	}
	return &Stream{res.Body, cancel, bufio.NewReader(res.Body)}, nil
}

// Next waits for the next line.
func (s *Stream) Next() (Item, error) {
	var it Item
	b, err := s.br.ReadBytes('\n')
	if err != nil {
		return it, err
	}
	return it, json.Unmarshal(b, &it)
}

// NextEnvelope skips lines that are not envelopes.
func (s *Stream) NextEnvelope() (Item, error) {
	for {
		it, err := s.Next()
		if err != nil || it.Type == "envelope" {
			return it, err
		}
	}
}

// Close ends the stream.
func (s *Stream) Close() {
	s.cancel()
	s.body.Close()
}

// MediaPath is the path under which a phone uploads a segment.
func MediaPath(sosID, track string, seq int64) string {
	return fmt.Sprintf("/v1/media/%s/%s/%d", sosID, track, seq)
}

// SealMedia seals a segment recorded by this phone.
func (p *Phone) SealMedia(sosID, track string, seq, startedAt int64, plaintext []byte) ([]byte, error) {
	eph, err := protocol.NewECDH()
	if err != nil {
		return nil, err
	}
	m := protocol.MediaMeta{Family: p.Family.ID, Device: p.ID, SosID: sosID, Track: track, Seq: seq, StartedAt: startedAt}
	return protocol.SealMedia(m, p.Sign, p.Family.ParentsPub, eph, protocol.RandomBytes(protocol.NonceBytes), plaintext)
}

// PutMedia uploads a sealed segment and returns the status.
func (p *Phone) PutMedia(ctx context.Context, path string, startedAt int64, frame io.Reader) (int, error) {
	h := http.Header{"Content-Type": {"application/octet-stream"},
		"X-Homeward-Started-At": {strconv.FormatInt(startedAt, 10)}}
	res, err := p.send(ctx, "PUT", path, p.Token, h, frame)
	if err != nil {
		return StatusOf(err), err
	}
	res.Body.Close()
	return res.StatusCode, nil
}

// MediaItem is an entry of the media list.
type MediaItem struct {
	Index     int64  `json:"index"`
	Device    string `json:"device"`
	Track     string `json:"track"`
	Seq       int64  `json:"seq"`
	StartedAt int64  `json:"startedAt"`
	Size      int64  `json:"size"`
}

// ListMedia lists the segments of an SOS.
func (p *Phone) ListMedia(ctx context.Context, sosID string, after int64) ([]MediaItem, int64, error) {
	var out struct {
		Items []MediaItem `json:"items"`
		Next  int64       `json:"next"`
	}
	_, err := p.Call(ctx, "GET", fmt.Sprintf("/v1/media/%s?after=%d", sosID, after), nil, &out)
	return out.Items, out.Next, err
}

// Recording is an entry of the list of everything stored.
type Recording struct {
	Index      int64  `json:"index"`
	SosID      string `json:"sosId"`
	Device     string `json:"device"`
	Segments   int    `json:"segments"`
	Bytes      int64  `json:"bytes"`
	ReceivedAt int64  `json:"receivedAt"`
}

// ListRecordings lists what is stored, by SOS and phone.
func (p *Phone) ListRecordings(ctx context.Context, after int64) ([]Recording, int64, error) {
	var out struct {
		Items []Recording `json:"items"`
		Next  int64       `json:"next"`
	}
	_, err := p.Call(ctx, "GET", fmt.Sprintf("/v1/media?after=%d", after), nil, &out)
	return out.Items, out.Next, err
}

// FetchMedia downloads, verifies and opens a segment.
func (p *Phone) FetchMedia(ctx context.Context, sosID string, it MediaItem) ([]byte, error) {
	res, err := p.send(ctx, "GET", fmt.Sprintf("/v1/media/%s/%s/%s/%d", sosID, it.Device, it.Track, it.Seq), p.Token, nil, nil)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	frame, err := io.ReadAll(res.Body)
	if err != nil {
		return nil, err
	}
	d, ok := p.Roster.Device(it.Device)
	if !ok {
		return nil, errors.New("recording phone is not in the roster")
	}
	m := protocol.MediaMeta{Family: p.Family.ID, Device: it.Device, SosID: sosID, Track: it.Track, Seq: it.Seq, StartedAt: it.StartedAt}
	return protocol.OpenMedia(m, frame, d.SignPub, p.Family.ParentsPriv)
}
