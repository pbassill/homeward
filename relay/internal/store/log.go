package store

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"time"
)

// The log is append-only text, one record a line: eight hex digits of CRC-32C, a space, JSON.
// The line structure lets the reader pick up again after a damaged record, and the checksum
// tells it which records are damaged.

const (
	recHead  = "head" // highest cursor ever used
	recEnv   = "env"  // a stored envelope
	recSeen  = "seen" // an id whose envelope is gone
	recMedia = "med"  // a stored media segment
	recDrop  = "drop" // envelopes and segments removed before their time
)

type record struct {
	K       string          `json:"k"`
	Cursor  int64           `json:"c,omitempty"`
	At      int64           `json:"r,omitempty"`
	ID      string          `json:"id,omitempty"`
	From    string          `json:"from,omitempty"`
	Role    string          `json:"role,omitempty"`
	Env     json.RawMessage `json:"e,omitempty"`
	Sos     string          `json:"sos,omitempty"`
	Track   string          `json:"track,omitempty"`
	Seq     int64           `json:"seq,omitempty"`
	Started int64           `json:"started,omitempty"`
	Size    int64           `json:"size,omitempty"`
	Hash    string          `json:"h,omitempty"`
	Cursors []int64         `json:"cs,omitempty"`
}

var castagnoli = crc32.MakeTable(crc32.Castagnoli)

func encodeRecord(r *record) ([]byte, error) {
	b, err := json.Marshal(r)
	if err != nil {
		return nil, err
	}
	line := make([]byte, 0, len(b)+10)
	line = fmt.Appendf(line, "%08x ", crc32.Checksum(b, castagnoli))
	line = append(line, b...)
	return append(line, '\n'), nil
}

var errBadRecord = errors.New("damaged record")

func decodeRecord(line []byte) (*record, error) {
	if len(line) < 11 || line[8] != ' ' || line[len(line)-1] != '\n' {
		return nil, errBadRecord
	}
	body := line[9 : len(line)-1]
	if fmt.Sprintf("%08x", crc32.Checksum(body, castagnoli)) != string(line[:8]) {
		return nil, errBadRecord
	}
	var r record
	if err := json.Unmarshal(body, &r); err != nil {
		return nil, errBadRecord
	}
	return &r, nil
}

// scan calls fn for every intact record. It returns the length of the usable part of the
// file, which excludes a damaged tail, and the number of damaged bytes before that.
func scan(f *os.File, fn func(r *record, off, n int64)) (end, damaged int64, err error) {
	if _, err := f.Seek(0, io.SeekStart); err != nil {
		return 0, 0, err
	}
	br := bufio.NewReaderSize(f, 1<<20)
	var off, pending int64
	for {
		line, rerr := br.ReadBytes('\n')
		if rerr != nil && rerr != io.EOF {
			return 0, 0, rerr
		}
		n := int64(len(line))
		if n > 0 {
			if r, derr := decodeRecord(line); derr != nil {
				pending += n
			} else {
				damaged += pending
				pending = 0
				fn(r, off, n)
				end = off + n
			}
			off += n
		}
		if rerr == io.EOF {
			return end, damaged, nil
		}
	}
}

// openLog makes sure the log is open. It is closed while the family is in use only if compact
// could not open it again, for example because a virus scanner had it.
func (f *Family) openLog() error {
	if f.closed {
		return errors.New("store is closed")
	}
	if f.log != nil {
		return nil
	}
	if err := f.st.opt.fault(OpLogOpen, 0); err != nil {
		return err
	}
	log, err := os.OpenFile(filepath.Join(f.dir, "log"), os.O_RDWR, 0o600)
	if err != nil {
		return err
	}
	info, err := log.Stat()
	if err == nil && info.Size() < f.logSize {
		err = errors.New("log is shorter than it was")
	}
	if err == nil && info.Size() > f.logSize {
		err = log.Truncate(f.logSize)
	}
	if err != nil {
		log.Close()
		return err
	}
	f.log = log
	return nil
}

// append writes lines in one go and syncs. On failure the file is cut back to where it was,
// so a half-written record cannot end up in front of a later good one.
func (f *Family) append(lines []byte) (err error) {
	defer func() { f.failing.Store(err != nil) }()
	if err := f.openLog(); err != nil {
		return err
	}
	err = f.st.opt.fault(OpLogWrite, f.logSize)
	if err == nil {
		_, err = f.log.WriteAt(lines, f.logSize)
	}
	if err == nil {
		err = f.log.Sync()
	}
	if err != nil {
		if terr := f.log.Truncate(f.logSize); terr != nil {
			f.st.opt.Log.Error("log could not be cut back after a failed write", "err", terr)
		}
		return diskErr(fmt.Errorf("write log: %w", err))
	}
	f.logSize += int64(len(lines))
	return nil
}

// readLine reads a stored envelope's record. It tries twice, because not every read error
// lasts.
func (f *Family) readLine(e *envRec) (line []byte, err error) {
	line = make([]byte, e.n)
	for range 2 {
		if err = f.st.opt.fault(OpLogRead, e.cursor); err == nil {
			_, err = f.log.ReadAt(line, e.off)
		}
		if err == nil {
			return line, nil
		}
	}
	return nil, err
}

func (f *Family) readEnvelope(e *envRec) (json.RawMessage, error) {
	line, err := f.readLine(e)
	if err != nil {
		return nil, err
	}
	r, err := decodeRecord(line)
	if err != nil {
		return nil, err
	}
	if r.K != recEnv || r.Cursor != e.cursor {
		return nil, errBadRecord
	}
	return r.Env, nil
}

// compact rewrites the log without dead records. The old file stays in place, and in use,
// until the new one is complete and synced.
func (f *Family) compact() error {
	if err := f.openLog(); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(f.dir, "log.tmp-*")
	if err != nil {
		return err
	}
	keep := false
	defer func() {
		if !keep {
			tmp.Close()
			os.Remove(tmp.Name())
		}
	}()
	w := bufio.NewWriterSize(tmp, 1<<20)
	var off int64
	put := func(b []byte) error {
		n, err := w.Write(b)
		off += int64(n)
		return err
	}
	putRec := func(r *record) error {
		b, err := encodeRecord(r)
		if err != nil {
			return err
		}
		return put(b)
	}

	if err := putRec(&record{K: recHead, Cursor: f.head}); err != nil {
		return err
	}
	stored := make(map[string]bool, len(f.envs))
	for _, e := range f.envs {
		stored[e.id] = true
	}
	for _, s := range f.seenOrder {
		if stored[s.id] {
			continue
		}
		if err := putRec(&record{K: recSeen, ID: s.id, From: s.from, Cursor: s.cursor, At: s.at}); err != nil {
			return err
		}
	}
	var lost []*envRec
	offs := make([]int64, len(f.envs))
	for i, e := range f.envs {
		line, err := f.readLine(e)
		if err != nil {
			if !f.unreadable(e, err) {
				return err
			}
			lost = append(lost, e)
			if line, err = encodeRecord(&record{K: recSeen, ID: e.id, From: e.from, Cursor: e.cursor, At: e.at}); err != nil {
				return err
			}
		}
		offs[i] = off
		if err := put(line); err != nil {
			return err
		}
	}
	for _, m := range f.segments {
		if err := putRec(m.record()); err != nil {
			return err
		}
	}
	if err := w.Flush(); err != nil {
		return err
	}
	if err := tmp.Sync(); err != nil {
		return err
	}

	path := filepath.Join(f.dir, "log")
	if runtime.GOOS != "windows" {
		// Replace the file under the old handle, so that there is no moment without a log.
		if err := os.Rename(tmp.Name(), path); err != nil {
			return err
		}
		f.log.Close()
		f.log = tmp
	} else {
		// Windows cannot replace a file that is open. Whatever happens to the rename, a
		// complete log is at the final path afterwards, and openLog can find it later.
		if err := tmp.Close(); err != nil {
			return err
		}
		f.log.Close()
		f.log = nil
		if err := rename(tmp.Name(), path); err != nil {
			return errors.Join(err, f.reopenLog())
		}
	}
	keep = true
	for i, e := range f.envs {
		e.off = offs[i]
	}
	f.forgetAll(lost)
	f.logSize, f.dead, f.compactDue = off, 0, false
	f.compactedAt = f.st.opt.Now()
	if err := f.reopenLog(); err != nil {
		return err
	}
	return syncDir(f.dir)
}

// reopenLog is openLog with a little patience.
func (f *Family) reopenLog() error {
	err := f.openLog()
	for i := 0; i < 10 && err != nil; i++ {
		time.Sleep(time.Duration(i+1) * 5 * time.Millisecond)
		err = f.openLog()
	}
	if err != nil {
		f.failing.Store(true)
		return fmt.Errorf("reopen log: %w", err)
	}
	return nil
}
