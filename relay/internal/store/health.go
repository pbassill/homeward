package store

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"syscall"
)

func isErrno(err error, codes ...syscall.Errno) bool {
	var got syscall.Errno
	return errors.As(err, &got) && slices.Contains(codes, got)
}

// diskErr marks an error that means the disk is full, so that the phone hears of it as such.
func diskErr(err error) error {
	if err != nil && diskFull(err) && !errors.Is(err, ErrFull) {
		return fmt.Errorf("%w: %w", ErrFull, err)
	}
	return err
}

// Healthy reports whether the relay can store alerts, as far as it knows: the last write of
// every family and the last Probe worked.
func (s *Store) Healthy() bool {
	if s.probeFailed.Load() {
		return false
	}
	for _, f := range s.all() {
		if f.failing.Load() {
			return false
		}
	}
	return true
}

// Probe writes a little to the disk, so that Healthy notices a failure before an alert does,
// and notices when it is over. Call it regularly.
func (s *Store) Probe() {
	err := s.probe()
	if was := s.probeFailed.Swap(err != nil); err != nil && !was {
		s.opt.Log.Error("cannot write to the data directory, so alerts may be refused", "err", err)
	}
	for _, f := range s.all() {
		if !f.failing.Load() {
			continue
		}
		f.mu.Lock()
		if line, err := encodeRecord(&record{K: recHead, Cursor: f.head}); err == nil && f.append(line) == nil {
			f.dead += int64(len(line))
			s.opt.Log.Info("the log can be written again")
		}
		f.mu.Unlock()
	}
}

func (s *Store) probe() error {
	if err := s.opt.fault(OpProbe, 0); err != nil {
		return err
	}
	path := filepath.Join(s.root, "probe")
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	_, err = file.Write(make([]byte, 16<<10))
	if err == nil {
		err = file.Sync()
	}
	// Remove it every time. Overwriting it would reuse its own space, and work on a full disk.
	return errors.Join(err, file.Close(), removeQuietly(path))
}

// lowDisk reports whether n more bytes of media would take disk space that the families'
// envelopes may still need. The cap alone does not protect them: the disk may be smaller than
// that, or shared with something else.
func (f *Family) lowDisk(n int64) bool {
	low := !f.diskHas(n)
	if low && !f.wasLow {
		f.st.opt.Log.Error("the disk is nearly full: refusing recordings to keep room for alerts")
	}
	f.wasLow = low
	return low
}

func (f *Family) diskHas(n int64) bool {
	free := f.st.opt.Free
	if free == nil {
		free = diskFree
	}
	got, err := free(f.dir)
	if err != nil {
		f.st.opt.Log.Warn("cannot tell how much disk space is free", "err", err)
		return true
	}
	return got-f.uploading-n >= f.st.opt.MaxBytes/8*max(1, f.st.count.Load())
}
