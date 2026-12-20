// Package store keeps rosters, envelopes and media on disk.
//
// Layout, per family:
//
//	families/<hex family id>/roster.json   the signed roster, replaced atomically
//	families/<hex family id>/chain.json    every signed roster up to that one, see chain.go
//	families/<hex family id>/log           append-only log of envelopes and media records
//	families/<hex family id>/media/<n>.seg sealed media, named by the relay's own counter
//	families/<hex family id>/lost/<n>.seg  media files that are damaged or cannot be explained
//	families/<hex family id>/tmp/          uploads in progress
//	clock                                  the time as far as the relay knows, see steadyClock
//	probe                                  written to test the disk
//
// No part of a path comes from a request: the family directory is the hex form of a decoded
// id that the store already knows, and media files are named by number.
package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

// Errors the server turns into status codes.
var (
	ErrExists           = errors.New("already exists")
	ErrNotFound         = errors.New("not found")
	ErrNotMember        = errors.New("device is not in the roster")
	ErrUnknownRecipient = errors.New("addressee is not in the roster")
	ErrIDConflict       = errors.New("id already used by another device")
	ErrFull             = errors.New("storage limit reached")
	ErrTooManySlots     = errors.New("too many latest slots")
	ErrTooLong          = errors.New("envelope is too long for a child's phone")
	ErrSegmentConflict  = errors.New("another segment is stored under this number")
)

const (
	maxSlotsPerDevice = 32
	maxSeen           = 200_000
	pageBytes         = 2 << 20
	compactMin        = 1 << 20
	compactPause      = 10 * time.Minute // after a failure
	maxReadFailures   = 3                // then a record counts as damaged
)

// Options configures a Store. Zero values get the defaults of the protocol.
type Options struct {
	QueueTTL     time.Duration // how long queue envelopes wait
	RetentionTTL time.Duration // how long media is kept
	SeenTTL      time.Duration // how long ids are remembered, so that retries stay safe
	MaxBytes     int64         // per family
	Now          func() time.Time
	Log          *slog.Logger

	// For tests. Uptime is running time that setting the clock does not change. Fault can make
	// a disk operation fail. Free replaces the free space of the disk.
	Uptime func() time.Duration
	Fault  func(op string, at int64) error
	Free   func(dir string) (int64, error)
}

// What Fault is asked about, and what its second argument then is.
const (
	OpLogWrite     = "write log"     // offset
	OpLogRead      = "read log"      // cursor
	OpLogOpen      = "open log"      // 0
	OpSegmentWrite = "write segment" // offset
	OpProbe        = "probe"         // 0
)

func (o *Options) fault(op string, at int64) error {
	if o.Fault == nil {
		return nil
	}
	return o.Fault(op, at)
}

func (o *Options) setDefaults() {
	const day = 24 * time.Hour
	if o.QueueTTL <= 0 {
		o.QueueTTL = 7 * day
	}
	if o.RetentionTTL <= 0 {
		o.RetentionTTL = 30 * day
	}
	if o.SeenTTL <= 0 {
		o.SeenTTL = 30 * day
	}
	o.SeenTTL = max(o.SeenTTL, o.QueueTTL)
	if o.MaxBytes <= 0 {
		o.MaxBytes = 5 << 30
	}
	if o.Now == nil {
		o.Now = time.Now
	}
	if o.Uptime == nil {
		start := o.Now() // which has a monotonic reading
		o.Uptime = func() time.Duration { return o.Now().Sub(start) }
	}
	if o.Log == nil {
		o.Log = slog.New(slog.DiscardHandler)
	}
}

// Store holds every family on this relay.
type Store struct {
	root  string
	dir   string // root/families
	opt   Options
	clock *steadyClock

	mu    sync.RWMutex
	fams  map[string]*Family
	count atomic.Int64 // len(fams), for use under a family's lock

	probeFailed atomic.Bool
}

// Open loads the store, repairing what a crash may have left behind.
func Open(dir string, opt Options) (*Store, error) {
	opt.setDefaults()
	s := &Store{root: dir, dir: filepath.Join(dir, "families"), opt: opt, fams: map[string]*Family{},
		clock: newSteadyClock(opt.Now, opt.Uptime)}
	if err := os.MkdirAll(s.dir, 0o700); err != nil {
		return nil, err
	}
	entries, err := os.ReadDir(s.dir)
	if err != nil {
		return nil, err
	}
	known, haveClock := readClock(dir)
	if haveClock {
		s.clock.resume(known)
	}
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		f, err := s.load(filepath.Join(s.dir, e.Name()))
		if errors.Is(err, fs.ErrNotExist) {
			continue // creation was interrupted before the first roster was written
		}
		if err != nil {
			s.Close()
			// Carrying on without this family would look like a working relay that silently
			// refuses its phones, so stop instead.
			return nil, fmt.Errorf("load family directory %s: %w", e.Name(), err)
		}
		if hex, _ := protocol.IDHex(f.id); hex != e.Name() {
			f.close()
			s.Close()
			return nil, fmt.Errorf("family directory %s holds another family's roster", e.Name())
		}
		s.fams[f.id] = f
		known = max(known, f.newest)
	}
	s.count.Store(int64(len(s.fams)))
	if !haveClock && known > 0 {
		s.clock.resume(known)
	}
	s.Sweep()
	s.Probe()
	return s, nil
}

// Close releases the open files.
func (s *Store) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, f := range s.fams {
		f.mu.Lock()
		f.close()
		f.mu.Unlock()
	}
	s.saveClock()
	return nil
}

// Family returns a family, or nil if the relay does not hold it.
func (s *Store) Family(id string) *Family {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.fams[id]
}

func (s *Store) all() []*Family {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*Family, 0, len(s.fams))
	for _, f := range s.fams {
		out = append(out, f)
	}
	return out
}

// Create stores the first roster of a new family.
func (s *Store) Create(sr protocol.SignedRoster) (*Family, error) {
	r, err := protocol.VerifyFirstOnRelay(sr)
	if err != nil {
		return nil, err
	}
	name, err := protocol.IDHex(r.Family)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.fams[r.Family] != nil {
		return nil, ErrExists
	}
	dir := filepath.Join(s.dir, name)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	if err := writeRoster(dir, sr); err != nil {
		return nil, err
	}
	if err := syncDir(s.dir); err != nil {
		return nil, err
	}
	f, err := s.load(dir)
	if err != nil {
		return nil, err
	}
	s.fams[f.id] = f
	s.count.Store(int64(len(s.fams)))
	return f, nil
}

// Sweep removes what has expired and tidies the logs. Call it regularly.
func (s *Store) Sweep() {
	for _, f := range s.all() {
		f.mu.Lock()
		if err := f.sweep(); err != nil {
			s.opt.Log.Error("sweep failed", "err", err)
		}
		f.mu.Unlock()
	}
	s.saveClock()
}

type envRec struct {
	cursor, at int64
	id         string
	from, to   string
	retain     string
	fromRole   string
	off, n     int64
	failures   int  // attempts to read it that failed
	gone       bool // used by forgetAll
}

func (e *envRec) latest() bool { return e.retain != protocol.RetainQueue }

// broadcast reports whether the envelope certainly has nothing to do with an SOS.
//
// The relay cannot read payload types, but section 6 fixes who may send which type to whom.
// A queued envelope from a parent to everybody or to the children can only be a broadcast.
// Anything else in the queue might belong to an SOS, such as a child's alert or a parent's
// sos.end, and is never given up.
func (e *envRec) broadcast() bool {
	return e.fromRole == protocol.RoleParent && !e.latest() && (e.to == protocol.ToAll || e.to == protocol.ToChildren)
}

type slotKey struct{ from, to, retain string }

func (e *envRec) slot() slotKey { return slotKey{e.from, e.to, e.retain} }

type seenRec struct {
	id, from   string
	cursor, at int64
}

type segKey struct {
	device, track string
	seq           int64
}

type mediaRec struct {
	index, at int64
	sos       string
	key       segKey
	started   int64
	size      int64
	hash      string // of the ciphertext, to recognise a repeat
}

// segOverhead is what a segment costs beyond its size: its trailer, its log record, and the
// rest of its last disk block. Counting it keeps a flood of tiny segments within the cap.
const segOverhead = 4096

func (m *mediaRec) cost() int64 { return m.size + segOverhead }

func (m *mediaRec) record() *record {
	return &record{K: recMedia, Cursor: m.index, At: m.at, Sos: m.sos, From: m.key.device,
		Track: m.key.track, Seq: m.key.seq, Started: m.started, Size: m.size, Hash: m.hash}
}

func mediaFrom(r *record) *mediaRec {
	return &mediaRec{index: r.Cursor, at: r.At, sos: r.Sos, started: r.Started, size: r.Size, hash: r.Hash,
		key: segKey{r.From, r.Track, r.Seq}}
}

// Family is one family's data. All methods are safe for concurrent use.
type Family struct {
	st  *Store
	id  string
	dir string

	mu     sync.Mutex
	signed protocol.SignedRoster
	roster *protocol.Roster // replaced, never modified
	chain  []step           // ascending version, ends with signed

	log         *os.File // nil if it could not be reopened, see openLog
	closed      bool
	failing     atomic.Bool // the last write failed
	logSize     int64
	dead        int64
	compactDue  bool      // the index holds something that the log does not
	compactWait time.Time // after a failure, do not try again before this
	compactedAt time.Time

	head      int64
	envs      []*envRec // ascending cursor
	slots     map[slotKey]*envRec
	seen      map[string]*seenRec
	seenOrder []*seenRec // ascending time, roughly
	media     map[string]map[segKey]*mediaRec
	segments  map[int64]*mediaRec // the same by index
	newest    int64               // latest receive time in the log

	mediaUnchecked bool           // compare files and index before deleting any file
	logDamaged     bool           // records may be missing from the log
	dropped        map[int64]bool // segments deleted on purpose, until the files are checked
	keepFiles      map[int64]bool // files that belong in lost/ but could not be moved there

	envBytes    int64
	latestBytes int64
	queueBytes  map[string]int64 // by sender
	mediaBytes  int64            // stored, plus reserved by uploads in progress
	mediaBy     map[string]int64 // the same by device
	uploading   int64            // the reserved part
	wasLow      bool
}

func writeRoster(dir string, sr protocol.SignedRoster) error {
	b, err := json.Marshal(sr)
	if err != nil {
		return err
	}
	return writeAtomic(dir, "roster.json", b)
}

func (s *Store) load(dir string) (*Family, error) {
	raw, err := os.ReadFile(filepath.Join(dir, "roster.json"))
	if err != nil {
		return nil, err
	}
	f := &Family{
		st: s, dir: dir,
		slots:      map[slotKey]*envRec{},
		seen:       map[string]*seenRec{},
		media:      map[string]map[segKey]*mediaRec{},
		segments:   map[int64]*mediaRec{},
		dropped:    map[int64]bool{},
		keepFiles:  map[int64]bool{},
		queueBytes: map[string]int64{},
		mediaBy:    map[string]int64{},
	}
	if err := protocol.DecodeExact(raw, &f.signed); err != nil {
		return nil, fmt.Errorf("roster.json: %w", err)
	}
	if f.roster, err = f.signed.Parse(); err != nil {
		return nil, fmt.Errorf("roster.json: %w", err)
	}
	f.id = f.roster.Family
	if err := f.loadChain(); err != nil {
		return nil, err
	}

	for _, d := range []string{"media", "tmp", "lost"} {
		if err := os.MkdirAll(filepath.Join(dir, d), 0o700); err != nil {
			return nil, err
		}
	}
	for _, pattern := range []string{filepath.Join(dir, "tmp", "*"), filepath.Join(dir, "*.tmp-*")} {
		old, _ := filepath.Glob(pattern)
		for _, p := range old {
			removeQuietly(p)
		}
	}

	f.log, err = os.OpenFile(filepath.Join(dir, "log"), os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return nil, err
	}
	if err := syncDir(dir); err != nil {
		f.close()
		return nil, err
	}
	end, damaged, err := scan(f.log, f.replay)
	if err != nil {
		f.close()
		return nil, fmt.Errorf("read log: %w", err)
	}
	info, err := f.log.Stat()
	if err != nil {
		f.close()
		return nil, err
	}
	if cut := info.Size() - end; cut > 0 {
		f.logDamaged = true
		s.opt.Log.Warn("cut a damaged tail off the log", "bytes", cut)
		if err := f.log.Truncate(end); err != nil {
			f.close()
			return nil, err
		}
	}
	if damaged > 0 {
		f.logDamaged = true
		s.opt.Log.Error("skipped damaged records in the log", "bytes", damaged)
	}
	f.logSize = end
	f.dead += damaged

	f.mediaUnchecked = true
	f.checkMedia()
	f.forgetAll(f.purgeable(nil))
	return f, nil
}

func (f *Family) close() {
	f.closed = true
	if f.log != nil {
		f.log.Close()
		f.log = nil
	}
}

func (f *Family) replay(r *record, off, n int64) {
	f.head = max(f.head, r.Cursor)
	f.newest = max(f.newest, r.At)
	switch r.K {
	case recEnv:
		var env protocol.Envelope
		if json.Unmarshal(r.Env, &env) != nil {
			f.dead += n
			return
		}
		f.insert(&envRec{cursor: r.Cursor, at: r.At, id: env.ID, from: env.From, to: env.To,
			retain: env.Retain, fromRole: r.Role, off: off, n: n})
	case recSeen:
		f.remember(&seenRec{id: r.ID, from: r.From, cursor: r.Cursor, at: r.At})
	case recMedia:
		f.insertMedia(mediaFrom(r))
	case recDrop:
		f.dead += n
		var gone []*envRec
		for _, c := range r.Cursors {
			if i, ok := f.find(c); ok {
				gone = append(gone, f.envs[i])
				continue
			}
			f.dropped[c] = true
			if m := f.segments[c]; m != nil {
				f.forgetMedia(m)
			}
		}
		f.forgetAll(gone)
	}
}

func (f *Family) find(cursor int64) (int, bool) {
	return slices.BinarySearchFunc(f.envs, cursor, func(e *envRec, c int64) int {
		switch {
		case e.cursor < c:
			return -1
		case e.cursor > c:
			return 1
		}
		return 0
	})
}

// insert adds a stored envelope to the index, replacing the previous one in its slot.
func (f *Family) insert(e *envRec) {
	if e.latest() {
		if old := f.slots[e.slot()]; old != nil {
			f.forget(old)
		}
		f.slots[e.slot()] = e
		f.latestBytes += e.n
	} else {
		f.queueBytes[e.from] += e.n
	}
	f.envBytes += e.n
	i, dup := f.find(e.cursor)
	if dup { // cannot happen in a log this package wrote
		f.forget(f.envs[i])
	}
	f.envs = slices.Insert(f.envs, i, e)
	f.remember(&seenRec{id: e.id, from: e.from, cursor: e.cursor, at: e.at})
}

// forget removes an envelope from the index. Its id stays remembered.
func (f *Family) forget(e *envRec) {
	i, ok := f.find(e.cursor)
	if !ok || f.envs[i] != e {
		return
	}
	f.envs = slices.Delete(f.envs, i, i+1)
	f.uncount(e)
}

// forgetAll removes many envelopes in one pass.
func (f *Family) forgetAll(es []*envRec) {
	if len(es) == 0 {
		return
	}
	for _, e := range es {
		e.gone = true
	}
	f.envs = slices.DeleteFunc(f.envs, func(e *envRec) bool {
		if e.gone {
			f.uncount(e)
		}
		return e.gone
	})
}

func (f *Family) uncount(e *envRec) {
	f.envBytes -= e.n
	f.dead += e.n
	if e.latest() {
		f.latestBytes -= e.n
		if f.slots[e.slot()] == e {
			delete(f.slots, e.slot())
		}
	} else if f.queueBytes[e.from] -= e.n; f.queueBytes[e.from] <= 0 {
		delete(f.queueBytes, e.from)
	}
}

func (f *Family) remember(s *seenRec) {
	if f.seen[s.id] != nil {
		return
	}
	f.seen[s.id] = s
	f.seenOrder = append(f.seenOrder, s)
	if len(f.seenOrder) > maxSeen {
		f.trimSeen(len(f.seenOrder) - maxSeen + maxSeen/10)
	}
}

func (f *Family) trimSeen(n int) {
	for _, s := range f.seenOrder[:n] {
		delete(f.seen, s.id)
	}
	f.seenOrder = slices.Clone(f.seenOrder[n:])
}

func (f *Family) nowMS() int64 { return f.st.opt.Now().UnixMilli() }

// nextCursor returns a number above every one used before.
//
// It follows the clock so that this stays true after the operator restores an old backup.
// With a plain counter, a restored relay would hand out numbers the phones have already
// passed, and they would never ask for those envelopes.
func (f *Family) nextCursor() int64 { return max(f.head+1, f.nowMS()) }

func (f *Family) expired(e *envRec) bool {
	return !e.latest() && e.at+f.st.opt.QueueTTL.Milliseconds() <= f.st.clock.ms()
}

func (f *Family) mediaExpired(m *mediaRec) bool {
	return m.at+f.st.opt.RetentionTTL.Milliseconds() <= f.st.clock.ms()
}

// purgeable lists envelopes that no phone can use any more because of a roster change.
//
// Receivers refuse whatever a phone that left the roster has sent. Keeping it would only make
// them download it first, and a stolen phone could have queued a lot to hold up the next SOS.
// The same goes for a phone whose key or role changed since old, the roster before this one.
func (f *Family) purgeable(old *protocol.Roster) []*envRec {
	var out []*envRec
	for _, e := range f.envs {
		now, from := f.roster.Device(e.from)
		if from && old != nil {
			was, ok := old.Device(e.from)
			from = !ok || (was.SignPub == now.SignPub && was.Role == now.Role)
		}
		_, to := f.roster.Device(e.to)
		if !from || (protocol.ValidID(e.to) && !to) {
			out = append(out, e)
		}
	}
	return out
}

func (f *Family) expire() {
	var old []*envRec
	for _, e := range f.envs {
		if f.expired(e) {
			old = append(old, e)
		}
	}
	f.forgetAll(old)
	for _, m := range f.segments {
		if f.mediaExpired(m) {
			f.forgetMedia(m)
			f.removeMediaFile(m.index)
		}
	}
}

func (f *Family) sweep() error {
	if f.closed {
		return nil
	}
	f.checkMedia()
	f.expire()
	cutoff := f.st.clock.ms() - f.st.opt.SeenTTL.Milliseconds()
	n := 0
	for n < len(f.seenOrder) && f.seenOrder[n].at <= cutoff {
		n++
	}
	if n > 0 {
		f.trimSeen(n)
	}
	f.removeOrphans()
	f.lowDisk(0) // warns
	if used := f.envBytes + f.mediaBytes; used > f.st.opt.MaxBytes/10*8 {
		f.st.opt.Log.Warn("family storage is over 80% full", "used", used, "max", f.st.opt.MaxBytes)
	}
	// Rewriting the log is what actually erases expired data, so do it at least daily.
	if f.wantCompact() || (f.dead > 0 && f.st.opt.Now().Sub(f.compactedAt) >= 24*time.Hour) {
		return f.compact()
	}
	return nil
}

func (f *Family) wantCompact() bool {
	return f.compactDue || (f.dead > compactMin && f.dead > f.logSize/2)
}

func (f *Family) maybeCompact() {
	if !f.wantCompact() || f.st.opt.Now().Before(f.compactWait) {
		return
	}
	if err := f.compact(); err != nil {
		// Rewriting a long log for nothing at every alert would slow the alerts down.
		f.compactWait = f.st.opt.Now().Add(compactPause)
		f.st.opt.Log.Error("compaction failed", "err", err)
	}
}

// Roster returns the current roster. Do not modify it.
func (f *Family) Roster() (*protocol.Roster, protocol.SignedRoster) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.roster, f.signed
}

// ID returns the family id.
func (f *Family) ID() string { return f.id }

// PutRoster replaces the roster if the chain rules allow it. Sending the current roster again
// succeeds and reports no change, so that a lost response can be retried.
func (f *Family) PutRoster(sr protocol.SignedRoster) (changed bool, err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if sr == f.signed {
		return false, nil
	}
	r, err := protocol.VerifyNext(f.roster, sr)
	if err != nil {
		return false, err
	}
	// The chain first. After a crash in between, loadChain drops the step nobody was told of. The
	// other way round, a step could be missing for good.
	chain, err := f.extendChain(r.Version, sr)
	if err != nil {
		return false, diskErr(err)
	}
	if err := writeRoster(f.dir, sr); err != nil {
		return false, diskErr(err)
	}
	old := f.roster
	f.signed, f.roster, f.chain = sr, r, chain
	// If this write is lost, loading the family purges them again, except after a change of
	// key. Receivers refuse those envelopes anyway.
	if gone := f.purgeable(old); len(gone) > 0 {
		line, err := dropRecord(gone)
		if err == nil {
			err = f.append(line)
		}
		if err != nil {
			f.st.opt.Log.Error("could not record removed envelopes", "err", err)
		}
		f.forgetAll(gone)
		f.maybeCompact()
	}
	return true, nil
}

func dropRecord(gone []*envRec) ([]byte, error) {
	r := &record{K: recDrop}
	for _, e := range gone {
		r.Cursors = append(r.Cursors, e.cursor)
	}
	return encodeRecord(r)
}

// maxChildCT is the limit on a child's ct in its encoded form.
const maxChildCT = (protocol.MaxChildCTBytes*4 + 2) / 3

// Receipt is the result of accepting an envelope.
type Receipt struct {
	Cursor     int64 `json:"cursor"`
	ReceivedAt int64 `json:"receivedAt"`
	// Duplicate is set when the envelope had been accepted before.
	Duplicate bool `json:"-"`
}

// Post checks an envelope against the current roster and stores it. An envelope with
// retain "live" is checked but not stored, and gets cursor 0.
//
// Checking and storing happen under one lock, so a device removed by a concurrent roster
// change cannot slip an envelope in afterwards.
func (f *Family) Post(env *protocol.Envelope) (Receipt, error) {
	if err := env.Validate(); err != nil {
		return Receipt{}, err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	sender, ok := f.roster.Device(env.From)
	if !ok || env.Family != f.id {
		return Receipt{}, ErrNotMember
	}
	if err := protocol.CheckSend(sender.Role, env); err != nil {
		return Receipt{}, err
	}
	if sender.Role == protocol.RoleChild && len(env.CT) > maxChildCT {
		return Receipt{}, ErrTooLong
	}
	if protocol.ValidID(env.To) {
		if _, ok := f.roster.Device(env.To); !ok {
			return Receipt{}, ErrUnknownRecipient
		}
	}
	if err := env.VerifySig(sender.SignPub); err != nil {
		return Receipt{}, protocol.ErrBadSignature
	}
	if s := f.seen[env.ID]; s != nil {
		if s.from != env.From {
			return Receipt{}, ErrIDConflict
		}
		return Receipt{Cursor: s.cursor, ReceivedAt: s.at, Duplicate: true}, nil
	}
	if env.Retain == protocol.RetainLive {
		return Receipt{ReceivedAt: f.st.stamp()}, nil
	}

	body, err := json.Marshal(env)
	if err != nil {
		return Receipt{}, err
	}
	e := &envRec{cursor: f.nextCursor(), at: f.st.stamp(), id: env.ID, from: env.From, to: env.To,
		retain: env.Retain, fromRole: sender.Role}
	line, err := encodeRecord(&record{K: recEnv, Cursor: e.cursor, At: e.at, Role: e.fromRole, Env: body})
	if err != nil {
		return Receipt{}, err
	}
	e.n = int64(len(line))
	victims, err := f.admit(e)
	if err != nil {
		return Receipt{}, err
	}
	buf := line
	if len(victims) > 0 {
		if buf, err = dropRecord(victims); err != nil {
			return Receipt{}, err
		}
		f.dead += int64(len(buf))
		buf = append(buf, line...)
	}
	e.off = f.logSize + int64(len(buf)-len(line))
	if err := f.append(buf); err != nil {
		return Receipt{}, err
	}
	f.logVictims(victims)
	f.head = e.cursor
	f.insert(e)
	f.maybeCompact()
	return Receipt{Cursor: e.cursor, ReceivedAt: e.at}, nil
}

func (f *Family) logVictims(victims []*envRec) {
	f.forgetAll(victims)
	if len(victims) > 0 {
		f.st.opt.Log.Warn("storage is tight: gave up old broadcasts", "count", len(victims))
	}
}

// How the byte cap is shared. The relay cannot see which envelopes belong to an SOS, so the
// split protects the two kinds of traffic an SOS uses: queue envelopes and media.
//
// There are three budgets, which never borrow from each other: media gets 7/8 of the cap, and
// the remaining eighth goes 3/4 to queue envelopes and 1/4 to latest envelopes.
//
// A disk full of recordings therefore cannot stop an SOS alert, and neither messages nor
// locations can take space from a recording.
//
// One device may use only its share of the queue budget: a quarter, or less when there are
// more than four senders. A broken or hostile phone cannot use up what another child's SOS
// would need. For media, admitMedia does the same.
//
// When a queue envelope does not fit, expired data goes first, then broadcasts, oldest first.
// If that would not make enough room, nothing is given up and the request is refused.
//
// Recordings are never deleted to make room. Otherwise anyone holding a child's phone could
// wipe the evidence by uploading rubbish. Parents can list and delete recordings instead.
func (o *Options) budgets() (media, queue, latest int64) {
	envelopes := o.MaxBytes / 8
	latest = envelopes / 4
	return o.MaxBytes - envelopes, envelopes - latest, latest
}

// share is how much of the queue budget one device may use.
func (f *Family) share() int64 {
	_, queue, _ := f.st.opt.budgets()
	return queue / int64(max(4, len(f.roster.Devices)))
}

// admit decides whether e fits. It returns the envelopes that must go to make room.
func (f *Family) admit(e *envRec) ([]*envRec, error) {
	_, queue, latest := f.st.opt.budgets()
	if e.latest() {
		var freed int64
		if old := f.slots[e.slot()]; old != nil {
			freed = old.n
		} else {
			n := 0
			for k := range f.slots {
				if k.from == e.from {
					n++
				}
			}
			if n >= maxSlotsPerDevice {
				return nil, ErrTooManySlots
			}
		}
		if f.latestBytes-freed+e.n > latest {
			return nil, ErrFull
		}
		return nil, nil
	}

	// How much is missing in this device's share, and in the whole budget.
	own := func() int64 { return f.queueBytes[e.from] + e.n - f.share() }
	total := func() int64 { return f.envBytes - f.latestBytes + e.n - queue }
	if own() <= 0 && total() <= 0 {
		return nil, nil
	}
	f.expire()
	ownShort, short := own(), total()
	var out []*envRec
	for _, v := range f.envs { // oldest first
		if ownShort <= 0 && short <= 0 {
			break
		}
		if !v.broadcast() || (short <= 0 && v.from != e.from) {
			continue
		}
		out = append(out, v)
		short -= v.n
		if v.from == e.from {
			ownShort -= v.n
		}
	}
	if ownShort > 0 || short > 0 {
		return nil, ErrFull
	}
	return out, nil
}

// admitMedia checks that n more bytes of media from device fit.
//
// No device may use more than half of the media budget. The other half is divided into one
// part for each child in the roster, and nobody else may use what a child has left of its
// part. So after one phone, whether stolen or just recording a lot, has used all it can, every
// other child can still record, and so can the phone that replaces it. Removing a phone does
// not free its space. Parents do that, by deleting its recordings.
//
// Video is thirty times as large as sound, so it would use up any room first. It therefore has to
// leave a quarter of a child's part free, where sound and photos still fit: an eighth of all that
// one of two children can use, or about nine hours of sound under the default cap.
func (f *Family) admitMedia(device, track string, n int64) error {
	if f.mediaFits(device, track, n) {
		return nil
	}
	f.expire()
	if f.mediaFits(device, track, n) {
		return nil
	}
	return ErrFull
}

func (f *Family) mediaFits(device, track string, n int64) bool {
	media, _, _ := f.st.opt.budgets()
	children := 0
	for _, d := range f.roster.Devices {
		if d.Role == protocol.RoleChild {
			children++
		}
	}
	part := media / 2 / int64(max(2, children))
	if f.lowDisk(n) {
		return false
	}
	if track == protocol.TrackVideo {
		n += part / 4
		if !f.diskHas(n) {
			return false
		}
	}
	used := f.mediaBy[device] + n
	if used > media/2 || f.mediaBytes+n > media {
		return false
	}
	if used <= part {
		return true
	}
	var kept int64
	for _, d := range f.roster.Devices {
		if d.Role == protocol.RoleChild && d.ID != device {
			kept += max(0, part-f.mediaBy[d.ID])
		}
	}
	return f.mediaBytes+n+kept <= media
}

// Item is a stored envelope as delivered.
type Item struct {
	Cursor     int64           `json:"cursor"`
	ReceivedAt int64           `json:"receivedAt"`
	Envelope   json.RawMessage `json:"envelope"`
}

// After returns up to limit envelopes for device with a cursor above after, oldest first, and
// the cursor to continue from. A page may be shorter than limit although more follow; only an
// empty one means there is nothing left.
//
// A cursor above any the store has used comes from a relay whose data was lost or replaced.
// The phone then gets everything again, because skipping is worse than repeating: receivers
// drop ids they have processed.
//
// A record that cannot be read does not hold up the ones behind it. But a disk that cannot be
// read at all must not look like an empty queue, or the phone would move on past an SOS. So
// After fails if it found nothing but read errors, until it has tried maxReadFailures times.
func (f *Family) After(device, signPub string, after int64, limit int) ([]Item, int64, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	d, ok := f.roster.Device(device)
	if !ok || d.SignPub != signPub {
		return nil, 0, ErrNotMember
	}
	if err := f.openLog(); err != nil {
		return nil, 0, err
	}
	if after > f.head {
		after = 0
	}
	items := []Item{}
	bytes := int64(0)
	var failed error
	i, _ := f.find(after + 1)
	for _, e := range f.envs[i:] {
		if !protocol.Receives(d, e.from, e.to) || f.expired(e) {
			continue
		}
		if len(items) == limit || (len(items) > 0 && bytes+e.n > pageBytes) {
			return items, items[len(items)-1].Cursor, nil
		}
		env, err := f.readEnvelope(e)
		if err != nil {
			if !f.unreadable(e, err) {
				failed = err
			}
			continue
		}
		items = append(items, Item{e.cursor, e.at, env})
		bytes += e.n
	}
	switch {
	case failed == nil:
		return items, f.head, nil
	case len(items) > 0:
		return items, items[len(items)-1].Cursor, nil
	}
	return nil, 0, failed
}

// unreadable notes that e could not be read, and reports whether to give it up.
func (f *Family) unreadable(e *envRec, err error) bool {
	e.failures++
	f.st.opt.Log.Error("stored envelope cannot be read", "cursor", e.cursor, "failures", e.failures, "err", err)
	return errors.Is(err, errBadRecord) || e.failures >= maxReadFailures
}
