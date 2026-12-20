package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

// The roster chain is every signed roster the relay has accepted, oldest first, ending with the
// current one.
//
// A phone takes a roster only from a parent it already knows. If it was off while one parent added
// a second, who then made a change, the newest roster alone is of no use to it. It needs the steps
// in between. They give the relay no power it did not have: the phone checks every step itself.

const (
	// A step is about 1.5 KiB in a family of four, so this holds thousands of them.
	maxChainBytes = 4 << 20
	// A page is at most this long, unless a single roster is longer.
	chainPageBytes = 512 << 10
)

type step struct {
	version int64
	signed  protocol.SignedRoster
}

func stepBytes(sr protocol.SignedRoster) int { return len(sr.Body) + len(sr.Sig) + 100 }

// loadChain reads the chain that leads to the current roster.
//
// The chain is written before roster.json. After a crash in between it has one step too many, which
// no phone was told of. A relay that was updated from a version without chains has none yet.
func (f *Family) loadChain() error {
	f.chain = nil
	raw, err := os.ReadFile(filepath.Join(f.dir, "chain.json"))
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return fmt.Errorf("chain.json: %w", err)
	}
	if err == nil {
		chain, err := parseChain(raw)
		if err != nil {
			// Phones that are up to date do not need it, so this must not stop the relay.
			f.st.opt.Log.Error("the roster history is damaged; starting a new one", "err", err)
		}
		f.chain = chain
	}
	if i := slices.IndexFunc(f.chain, func(s step) bool { return s.version >= f.roster.Version }); i >= 0 {
		f.chain = f.chain[:i]
	}
	f.chain = append(f.chain, step{f.roster.Version, f.signed})
	return nil
}

func parseChain(raw []byte) ([]step, error) {
	var signed []protocol.SignedRoster
	if err := json.Unmarshal(raw, &signed); err != nil {
		return nil, err
	}
	var chain []step
	for _, sr := range signed {
		r, err := sr.Parse()
		if err != nil {
			return nil, err
		}
		if n := len(chain); n > 0 && r.Version <= chain[n-1].version {
			return nil, errors.New("versions do not rise")
		}
		chain = append(chain, step{r.Version, sr})
	}
	return chain, nil
}

// extendChain returns the chain with one more step, after writing it to disk. If it gets too long
// it loses its oldest steps, never one in the middle.
func (f *Family) extendChain(version int64, sr protocol.SignedRoster) ([]step, error) {
	chain := append(slices.Clone(f.chain), step{version, sr})
	size := 0
	for _, s := range chain {
		size += stepBytes(s.signed)
	}
	for len(chain) > 1 && size > maxChainBytes {
		size -= stepBytes(chain[0].signed)
		chain = chain[1:]
	}
	signed := make([]protocol.SignedRoster, len(chain))
	for i, s := range chain {
		signed[i] = s.signed
	}
	b, err := json.Marshal(signed)
	if err != nil {
		return nil, err
	}
	return chain, writeAtomic(f.dir, "chain.json", b)
}

// Rosters returns the steps of the chain above version after, oldest first, and the version to
// continue from. A page may be short although more follow; only an empty one is the end.
func (f *Family) Rosters(after int64) ([]protocol.SignedRoster, int64) {
	f.mu.Lock()
	defer f.mu.Unlock()
	items, size := []protocol.SignedRoster{}, 0
	for _, s := range f.chain {
		if s.version <= after {
			continue
		}
		size += stepBytes(s.signed)
		if len(items) > 0 && size > chainPageBytes {
			break
		}
		items, after = append(items, s.signed), s.version
	}
	return items, after
}

// JoinRoster returns the newest roster that a joining phone can check: signed by the parent whose
// code it scanned, and listing the phone. The current roster may be the other parent's work, whom
// the new phone does not know yet. It reports false while the phone is not in the family.
func (f *Family) JoinRoster(creator, device, signPub string) (protocol.SignedRoster, bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if d, ok := f.roster.Device(device); !ok || d.SignPub != signPub {
		return protocol.SignedRoster{}, false
	}
	for _, s := range slices.Backward(f.chain) {
		if s.signed.By != creator {
			continue
		}
		r, err := s.signed.Parse()
		if err != nil {
			continue
		}
		if d, ok := r.Device(device); ok && d.SignPub == signPub {
			return s.signed, true
		}
	}
	return protocol.SignedRoster{}, false
}
