package store

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"testing"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

func (r *rig) chainVersions(after int64) []int64 {
	r.t.Helper()
	var all []int64
	for {
		items, next := r.f.Rosters(after)
		if len(items) == 0 {
			if next != after {
				r.t.Errorf("an empty page moved on from %d to %d", after, next)
			}
			return all
		}
		for _, sr := range items {
			got, err := sr.Parse()
			all = append(all, must(r.t, got, err).Version)
		}
		if next != all[len(all)-1] {
			r.t.Errorf("next is %d after version %d", next, all[len(all)-1])
		}
		after = next
	}
}

func (r *rig) wantChain(after int64, want ...int64) {
	r.t.Helper()
	if got := r.chainVersions(after); !slices.Equal(got, want) {
		r.t.Errorf("after %d: versions %v, want %v", after, got, want)
	}
}

func TestChain(t *testing.T) {
	r := newRig(t, 0)
	r.wantChain(0, 1)
	r.putRoster(2, r.devices...)
	r.putRoster(5, r.devices[:3]...)
	for range 2 {
		r.wantChain(0, 1, 2, 5)
		r.wantChain(1, 2, 5)
		r.wantChain(3, 5)
		r.wantChain(5)
		r.wantChain(99) // a phone that is ahead of a restored relay
		r.reopen()
	}
	if _, err := r.f.PutRoster(r.signed); !errors.Is(err, protocol.ErrStaleRoster) {
		t.Error(err)
	}
	r.wantChain(0, 1, 2, 5)
}

func TestChainFiles(t *testing.T) {
	r := newRig(t, 0)
	dir := filepath.Dir(r.logPath())
	chain, roster := filepath.Join(dir, "chain.json"), filepath.Join(dir, "roster.json")
	read := func(path string) []byte { t.Helper(); b, err := os.ReadFile(path); return must(t, b, err) }
	write := func(path string, b []byte) {
		t.Helper()
		if err := os.WriteFile(path, b, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	r.putRoster(2, r.devices...)
	before := read(roster)

	// A crash after the chain was written and before the roster was.
	r.putRoster(3, r.devices[:3]...)
	r.st.Close()
	write(roster, before)
	r.reopen()
	r.wantChain(0, 1, 2)
	r.putRoster(3, r.devices...) // another change takes the number
	r.reopen()
	r.wantChain(0, 1, 2, 3)

	// A roster that cannot be added to the chain is refused, and nothing has changed.
	good := read(chain)
	if err := errors.Join(os.Remove(chain), os.MkdirAll(filepath.Join(chain, "x"), 0o700)); err != nil {
		t.Fatal(err)
	}
	sr, err := protocol.SignRoster(&protocol.Roster{V: 1, Family: r.p1.Family.ID, Version: 4, Devices: r.devices}, r.p1.ID, r.p1.Sign)
	must(t, sr, err)
	if changed, err := r.f.PutRoster(sr); err == nil || changed {
		t.Error("accepted a roster without writing the chain")
	}
	if now, _ := r.f.Roster(); now.Version != 3 {
		t.Error("the roster changed all the same")
	}
	r.wantChain(0, 1, 2, 3)
	if err := os.RemoveAll(chain); err != nil {
		t.Fatal(err)
	}
	write(chain, good)
	r.putRoster(4, r.devices...)
	r.wantChain(0, 1, 2, 3, 4)

	// A relay from before there were chains, and a damaged file. Neither may stop the relay.
	for _, bad := range [][]byte{nil, []byte("[{"), good[:len(good)-9], bytes.Replace(good, []byte(`"body":"`), []byte(`"body":"!`), 1)} {
		r.st.Close()
		if bad == nil {
			os.Remove(chain)
		} else {
			write(chain, bad)
		}
		r.reopen()
		r.wantChain(0, 4)
	}
	r.putRoster(6, r.devices...)
	r.reopen()
	r.wantChain(0, 4, 6)
}

func TestChainLosesOnlyItsStart(t *testing.T) {
	r := newRig(t, 0)
	big := slices.Clone(r.devices)
	for i := range big {
		name := protocol.RandomBytes(1024)
		big[i].NameCt = protocol.EncodeB64(name)
	}
	versions := int64(1)
	for size := 0; size < maxChainBytes*5/4; versions++ {
		r.putRoster(versions+1, big...)
		size += stepBytes(r.f.signed)
	}
	got := r.chainVersions(0)
	if len(got) < 100 || got[0] == 1 || got[len(got)-1] != versions {
		t.Fatalf("%d steps from %d to %d, newest is %d", len(got), got[0], got[len(got)-1], versions)
	}
	for i := range got {
		if got[i] != got[0]+int64(i) {
			t.Fatalf("a step is missing before %d", got[i])
		}
	}
}
