package store

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	clockTolerance = 2 * time.Hour
	// clockSettle is below a day, so that a relay which a nightly backup stops still gets there.
	clockSettle = 12 * time.Hour
)

// steadyClock decides how much time has passed for the purpose of deleting things.
//
// A home server may start with a wrong clock and correct it minutes later. If expiry simply
// believed the clock, one start in the wrong year would erase every recording, and an SOS
// accepted under a slow clock would expire the moment the clock was put right.
//
// So this clock runs on from the last time it knew. It follows the host's clock while the two
// agree roughly, and adopts a very different time only after the host has stuck to it for
// clockSettle of running time. The price is that data may be kept that much longer after the
// relay was off for a while.
type steadyClock struct {
	now    func() time.Time
	uptime func() time.Duration

	mu sync.Mutex
	// Offsets are from running time to Unix time, in milliseconds.
	offset     int64
	doubt      bool // the host's clock disagrees
	doubtOff   int64
	doubtSince int64 // running time
}

func newSteadyClock(now func() time.Time, uptime func() time.Duration) *steadyClock {
	return &steadyClock{now: now, uptime: uptime, offset: now().UnixMilli() - uptime().Milliseconds()}
}

// resume continues from a time recorded before a restart.
func (c *steadyClock) resume(ms int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.offset = ms - c.uptime().Milliseconds()
}

func (c *steadyClock) ms() int64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	up := c.uptime().Milliseconds()
	off := c.now().UnixMilli() - up
	near := func(a, b int64) bool { return max(a-b, b-a) <= clockTolerance.Milliseconds() }
	switch {
	case near(off, c.offset):
		c.offset, c.doubt = off, false
	case !c.doubt || !near(off, c.doubtOff):
		c.doubt, c.doubtOff, c.doubtSince = true, off, up
	case up-c.doubtSince >= clockSettle.Milliseconds():
		c.offset, c.doubt = off, false
	}
	return up + c.offset
}

const clockFile = "clock"

func readClock(dir string) (int64, bool) {
	b, err := os.ReadFile(filepath.Join(dir, clockFile))
	if err != nil {
		return 0, false
	}
	ms, err := strconv.ParseInt(strings.TrimSpace(string(b)), 10, 64)
	return ms, err == nil && ms > 0
}

func (s *Store) saveClock() {
	if err := writeAtomic(s.root, clockFile, []byte(strconv.FormatInt(s.clock.ms(), 10)+"\n")); err != nil {
		s.opt.Log.Error("could not save the time", "err", err)
	}
}

// stamp is the receive time of something new. It is never earlier than time that is known to
// have passed, because retention counts from it.
func (s *Store) stamp() int64 { return max(s.opt.Now().UnixMilli(), s.clock.ms()) }
