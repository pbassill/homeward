package server

import (
	"sync"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

// liveBuffer is how many live envelopes wait for a slow phone before the oldest is dropped.
const liveBuffer = 64

// A sub is one open stream. Publishers only ever set flags and fill the bounded live buffer,
// so a phone that reads slowly cannot hold anybody up.
//
// Stored envelopes are deliberately not handed over here. A publisher stores the envelope and
// then wakes the stream, and the stream reads the store from its own cursor. Replay and live
// delivery are therefore the same loop, which leaves no seam for a gap or a duplicate.
type sub struct {
	family, device string
	done           chan struct{}
	wake           chan struct{} // capacity 1

	mu      sync.Mutex
	closed  bool
	roster  bool
	joins   []string
	live    [][]byte
	dropped int
}

func (s *sub) poke() {
	select {
	case s.wake <- struct{}{}:
	default:
	}
}

func (s *sub) close() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed {
		s.closed = true
		close(s.done)
	}
}

func (s *sub) ended() bool {
	select {
	case <-s.done:
		return true
	default:
		return false
	}
}

func (s *sub) addLive(line []byte) {
	s.mu.Lock()
	if len(s.live) >= liveBuffer {
		// The newest position is worth more than the oldest.
		s.live = s.live[1:]
		s.dropped++
	}
	s.live = append(s.live, line)
	s.mu.Unlock()
	s.poke()
}

func (s *sub) addRoster() {
	s.mu.Lock()
	s.roster = true
	s.mu.Unlock()
	s.poke()
}

func (s *sub) addJoin(id string) {
	s.mu.Lock()
	s.joins = append(s.joins, id)
	s.mu.Unlock()
	s.poke()
}

func (s *sub) takeEvents() (roster bool, joins []string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	roster, joins = s.roster, s.joins
	s.roster, s.joins = false, nil
	return roster, joins
}

func (s *sub) takeLive() (lines [][]byte, dropped int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	lines, dropped = s.live, s.dropped
	s.live, s.dropped = nil, 0
	return lines, dropped
}

type hub struct {
	mu     sync.Mutex
	closed bool
	subs   map[string]map[string]*sub // family, device
}

func newHub() *hub { return &hub{subs: map[string]map[string]*sub{}} }

// open registers a stream and ends the same device's previous one.
func (h *hub) open(family, device string) *sub {
	s := &sub{family: family, device: device, done: make(chan struct{}), wake: make(chan struct{}, 1)}
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closed {
		s.close()
		return s
	}
	devs := h.subs[family]
	if devs == nil {
		devs = map[string]*sub{}
		h.subs[family] = devs
	}
	if old := devs[device]; old != nil {
		old.close()
	}
	devs[device] = s
	return s
}

func (h *hub) remove(s *sub) {
	s.close()
	h.mu.Lock()
	defer h.mu.Unlock()
	devs := h.subs[s.family]
	if devs[s.device] == s {
		delete(devs, s.device)
		if len(devs) == 0 {
			delete(h.subs, s.family)
		}
	}
}

func (h *hub) each(family string, fn func(*sub)) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, s := range h.subs[family] {
		fn(s)
	}
}

// stored wakes the family's streams after an envelope was stored.
func (h *hub) stored(family string) { h.each(family, (*sub).poke) }

// live hands a live envelope to the addressees who are connected.
func (h *hub) live(r *protocol.Roster, from, to string, line []byte) {
	h.each(r.Family, func(s *sub) {
		if d, ok := r.Device(s.device); ok && protocol.Receives(d, from, to) {
			s.addLive(line)
		}
	})
}

func (h *hub) join(family, device, joinID string) {
	h.each(family, func(s *sub) {
		if s.device == device {
			s.addJoin(joinID)
		}
	})
}

// rosterChanged ends the streams of devices that were removed or whose key or role changed,
// and tells the others to fetch the new roster.
func (h *hub) rosterChanged(old, new *protocol.Roster) {
	h.each(new.Family, func(s *sub) {
		if sameDevice(old, new, s.device) {
			s.addRoster()
		} else {
			s.close()
		}
	})
}

func sameDevice(old, new *protocol.Roster, id string) bool {
	a, ok := old.Device(id)
	b, ok2 := new.Device(id)
	return ok && ok2 && a.SignPub == b.SignPub && a.Role == b.Role
}

func (h *hub) closeAll() {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.closed = true
	for _, devs := range h.subs {
		for _, s := range devs {
			s.close()
		}
	}
}
