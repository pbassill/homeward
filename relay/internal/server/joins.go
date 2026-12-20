package server

import (
	"sync"
	"time"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

const (
	joinTTL          = 10 * time.Minute
	maxJoinsPerMaker = 8
)

type join struct {
	id, family, creator string
	expires             time.Time
	req                 *protocol.JoinRequest // nil while waiting
}

// joins holds pairings in progress. They live in memory only: after a restart the parent
// shows a new code.
type joins struct {
	now func() time.Time
	mu  sync.Mutex
	m   map[string]*join
}

func newJoins(now func() time.Time) *joins { return &joins{now: now, m: map[string]*join{}} }

// create starts a join. Repeating the call before a phone has answered is harmless.
func (j *joins) create(id, family, creator string) (time.Time, string) {
	j.mu.Lock()
	defer j.mu.Unlock()
	j.prune()
	if old := j.m[id]; old != nil {
		if old.family == family && old.creator == creator && old.req == nil {
			return old.expires, ""
		}
		return time.Time{}, "join_exists"
	}
	n := 0
	for _, o := range j.m {
		if o.family == family && o.creator == creator {
			n++
		}
	}
	if n >= maxJoinsPerMaker {
		return time.Time{}, "too_many_joins"
	}
	exp := j.now().Add(joinTTL)
	j.m[id] = &join{id: id, family: family, creator: creator, expires: exp}
	return exp, ""
}

func (j *joins) get(id string) (join, bool) {
	j.mu.Lock()
	defer j.mu.Unlock()
	o := j.m[id]
	if o == nil || !j.now().Before(o.expires) {
		return join{}, false
	}
	return *o, true
}

// request records the joining phone. Only the first request counts. The same phone may repeat
// it word for word, in case it did not see the answer.
func (j *joins) request(id string, req protocol.JoinRequest) (o join, first bool, code string) {
	j.mu.Lock()
	defer j.mu.Unlock()
	p := j.m[id]
	if p == nil || !j.now().Before(p.expires) {
		return join{}, false, "not_found"
	}
	if p.req != nil {
		if *p.req == req {
			return *p, false, ""
		}
		return join{}, false, "join_used"
	}
	p.req = &req
	return *p, true, ""
}

// requested lists joins by creator that a phone has answered.
func (j *joins) requested(family, creator string) []string {
	j.mu.Lock()
	defer j.mu.Unlock()
	var ids []string
	for _, o := range j.m {
		if o.family == family && o.creator == creator && o.req != nil && j.now().Before(o.expires) {
			ids = append(ids, o.id)
		}
	}
	return ids
}

func (j *joins) prune() {
	now := j.now()
	for id, o := range j.m {
		if !now.Before(o.expires) {
			delete(j.m, id)
		}
	}
}

func (j *joins) sweep() {
	j.mu.Lock()
	defer j.mu.Unlock()
	j.prune()
}
