package server

import (
	"net"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"time"
)

// Rate is a token bucket: Burst requests at once, then PerSecond.
type Rate struct {
	PerSecond float64
	Burst     float64
}

// Limits holds every rate limit. Each has its own buckets, so using one up never affects
// another. In particular Queue and Media, which carry an SOS, share nothing with Ordinary.
type Limits struct {
	Challenge Rate // per address
	Session   Rate // per address
	Known     Rate // per address and phone in a roster: login once the address has used up its limit
	Pairing   Rate // per address: creating a family, and the join calls without a session

	Ordinary   Rate // per device: latest and live envelopes, rosters, joins
	Read       Rate // per device: every GET
	Queue      Rate // per device: queue envelopes
	QueueBytes Rate // per child: bytes of queue envelopes
	Media      Rate // per device: media uploads

	MediaUploads int // simultaneous uploads per device
}

// DefaultLimits suits a handful of phones, several of which may share one address with
// strangers.
func DefaultLimits() Limits {
	return Limits{
		// A challenge costs the relay one HMAC and a session one signature check.
		Challenge: Rate{10, 300},
		Session:   Rate{5, 150},
		Known:     Rate{1, 20},
		Pairing:   Rate{1, 60},
		Ordinary:  Rate{4, 120},
		Read:      Rate{10, 240},
		Queue:     Rate{5, 240},
		// Enough for Queue's rate at the size of an sos.location. Larger envelopes must come
		// more slowly, so that a stolen phone cannot quickly pile up a backlog which parents
		// have to download before they see the other child's alert.
		QueueBytes:   Rate{6 << 10, 512 << 10},
		Media:        Rate{3, 120},
		MediaUploads: 4,
	}
}

const maxBuckets = 20_000

type bucket struct {
	tokens float64
	last   time.Time
}

type limiter struct {
	rate Rate
	now  func() time.Time

	mu     sync.Mutex
	m      map[string]*bucket
	pruned time.Time
}

func newLimiter(r Rate, now func() time.Time) *limiter {
	return &limiter{rate: r, now: now, m: map[string]*bucket{}}
}

// level is what b holds now.
func (l *limiter) level(b *bucket, now time.Time) float64 {
	return min(l.rate.Burst, b.tokens+max(0, now.Sub(b.last).Seconds())*l.rate.PerSecond)
}

// allow takes a token for key. When it refuses, it says how long to wait.
func (l *limiter) allow(key string) (bool, time.Duration) { return l.take(key, 1) }

func (l *limiter) take(key string, n float64) (bool, time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	b := l.m[key]
	if b == nil {
		l.makeRoom(now)
		b = &bucket{tokens: l.rate.Burst, last: now}
		l.m[key] = b
	}
	b.tokens, b.last = l.level(b, now), now
	if b.tokens < n {
		return false, time.Duration((n - b.tokens) / l.rate.PerSecond * float64(time.Second))
	}
	b.tokens -= n
	return true, 0
}

// exhausted reports whether allow would refuse key. It changes nothing.
func (l *limiter) exhausted(key string) (bool, time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	b := l.m[key]
	if b == nil {
		return false, 0
	}
	t := l.level(b, l.now())
	return t < 1, time.Duration((1 - t) / l.rate.PerSecond * float64(time.Second))
}

// makeRoom keeps the table bounded. A new caller is never refused because of it. Otherwise
// somebody with many addresses could fill the table and lock out everyone else. Instead a
// caller who has used little of its allowance is forgotten, which costs next to nothing.
func (l *limiter) makeRoom(now time.Time) {
	if len(l.m) < maxBuckets {
		return
	}
	if now.Sub(l.pruned) >= time.Second {
		l.prune(now)
		if len(l.m) < maxBuckets {
			return
		}
	}
	// The fullest of a few picked at random, which is how Go orders a map.
	var victim string
	best, n := -1.0, 0
	for k, b := range l.m {
		if t := l.level(b, now); t > best {
			victim, best = k, t
		}
		if n++; n == 8 {
			break
		}
	}
	delete(l.m, victim)
}

func (l *limiter) prune(now time.Time) {
	l.pruned = now
	for k, b := range l.m {
		if l.level(b, now) >= l.rate.Burst {
			delete(l.m, k)
		}
	}
}

func (l *limiter) sweep() {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.prune(l.now())
}

// An addrLimiter limits by address. Hosting providers hand out a whole IPv6 /48, which has
// 65,536 networks of the size that counts as one address, so each /48 has a limit as well.
type addrLimiter struct {
	one, wide *limiter
}

const wideFactor = 8

func newAddrLimiter(r Rate, now func() time.Time) addrLimiter {
	return addrLimiter{newLimiter(r, now), newLimiter(Rate{r.PerSecond * wideFactor, r.Burst * wideFactor}, now)}
}

func (l addrLimiter) allow(a netip.Addr) (bool, time.Duration) {
	key, wide := addrKeys(a)
	if wide == "" {
		return l.one.allow(key)
	}
	// One busy network must not use up the limit of its neighbours, so look at it first.
	if out, wait := l.one.exhausted(key); out {
		return false, wait
	}
	if ok, wait := l.wide.allow(wide); !ok {
		return false, wait
	}
	return l.one.allow(key)
}

func (l addrLimiter) sweep() {
	l.one.sweep()
	l.wide.sweep()
}

// addrKeys returns the keys for per-address limits. An IPv6 customer usually controls a whole
// /64, so that counts as one address.
func addrKeys(a netip.Addr) (key, wide string) {
	if a.Is6() {
		one, _ := a.Prefix(64)
		all, _ := a.Prefix(48)
		return one.String(), all.String()
	}
	if !a.IsValid() {
		return "unknown", ""
	}
	return a.String(), ""
}

// clientAddr returns the address a request came from, or the zero Addr if that is unclear.
func clientAddr(r *http.Request, trustProxy bool) netip.Addr {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	if trustProxy {
		// The last entry is the one our own proxy added. Earlier ones are whatever the
		// client claimed.
		if xff := r.Header.Values("X-Forwarded-For"); len(xff) > 0 {
			list := strings.Split(xff[len(xff)-1], ",")
			if last := strings.TrimSpace(list[len(list)-1]); last != "" {
				host = last
			}
		}
	}
	ip, err := netip.ParseAddr(host)
	if err != nil {
		return netip.Addr{}
	}
	return ip.Unmap().WithZone("")
}
