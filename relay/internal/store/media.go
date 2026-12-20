package store

import (
	"cmp"
	"crypto/sha256"
	"encoding/binary"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"

	"github.com/pbassill/homeward/relay/internal/protocol"
)

// MediaItem describes a stored segment.
type MediaItem struct {
	Index     int64  `json:"index"`
	Device    string `json:"device"`
	Track     string `json:"track"`
	Seq       int64  `json:"seq"`
	StartedAt int64  `json:"startedAt"`
	Size      int64  `json:"size"`
}

const segSuffix = ".seg"

func (f *Family) mediaPath(index int64) string {
	return filepath.Join(f.dir, "media", strconv.FormatInt(index, 10)+segSuffix)
}

func (f *Family) insertMedia(m *mediaRec) {
	segs := f.media[m.sos]
	if segs == nil {
		segs = map[segKey]*mediaRec{}
		f.media[m.sos] = segs
	}
	if old := segs[m.key]; old != nil { // cannot happen in a log this package wrote
		delete(f.segments, old.index)
		f.countMedia(old.key.device, -old.cost())
	}
	segs[m.key] = m
	f.segments[m.index] = m
	f.countMedia(m.key.device, m.cost())
}

func (f *Family) forgetMedia(m *mediaRec) {
	segs := f.media[m.sos]
	if segs[m.key] != m {
		return
	}
	delete(segs, m.key)
	if len(segs) == 0 {
		delete(f.media, m.sos)
	}
	delete(f.segments, m.index)
	f.countMedia(m.key.device, -m.cost())
	f.dead += 300 // about one record
}

func (f *Family) countMedia(device string, n int64) {
	f.mediaBytes += n
	if f.mediaBy[device] += n; f.mediaBy[device] == 0 {
		delete(f.mediaBy, device)
	}
}

// A media file ends with its own log record and the length of that record, so that a
// recording is not lost with the log. The index is missing there, because it is not known
// until the file is named.
const trailerMax = 1024

func trailer(m *mediaRec) ([]byte, error) {
	r := m.record()
	r.Cursor = 0
	b, err := encodeRecord(r)
	return binary.BigEndian.AppendUint32(b, uint32(len(b))), err
}

func (f *Family) readTrailer(index, fileSize int64) (*mediaRec, error) {
	file, err := os.Open(f.mediaPath(index))
	if err != nil {
		return nil, err
	}
	defer file.Close()
	b := make([]byte, min(fileSize, trailerMax))
	if _, err := file.ReadAt(b, fileSize-int64(len(b))); err != nil {
		return nil, err
	}
	if len(b) < 4 {
		return nil, errBadRecord
	}
	n := int64(binary.BigEndian.Uint32(b[len(b)-4:]))
	b = b[:len(b)-4]
	if n > int64(len(b)) {
		return nil, errBadRecord
	}
	r, err := decodeRecord(b[int64(len(b))-n:])
	if err != nil || r.K != recMedia || r.Size != fileSize-4-n {
		return nil, errBadRecord
	}
	r.Cursor = index
	return mediaFrom(r), nil
}

// checkMedia compares the media files with the index after loading. No file is deleted before
// that, because the phone has deleted its copy and the file may be all there is.
//
// A file without a record is normally what a deletion left behind. But if the log was damaged,
// or ends before the file was made, the file is evidence that the log has lost a record, and
// the record is rebuilt from the file's trailer.
func (f *Family) checkMedia() {
	if !f.mediaUnchecked {
		return
	}
	files, err := f.mediaFiles()
	if err != nil {
		return // the next sweep tries again
	}
	log := f.st.opt.Log
	for _, m := range f.segments {
		size, ok := files[m.index]
		switch {
		case !ok:
			if !f.mediaExpired(m) {
				log.Error("media file is missing", "index", m.index)
			}
			f.forgetMedia(m)
		case size < m.size:
			f.setAside(m.index)
			f.forgetMedia(m)
			delete(files, m.index)
		}
	}
	head, rebuilt := f.head, 0
	for index, size := range files {
		if f.segments[index] != nil || f.dropped[index] || (index <= head && !f.logDamaged) {
			continue
		}
		m, err := f.readTrailer(index, size)
		if err != nil || f.media[m.sos][m.key] != nil {
			f.setAside(index)
			continue
		}
		f.insertMedia(m)
		f.head = max(f.head, index)
		rebuilt++
	}
	if rebuilt > 0 {
		f.compactDue = true // which writes the records
		log.Error("the log had lost recordings; found them again", "count", rebuilt)
	}
	f.mediaUnchecked = false
	clear(f.dropped)
}

// mediaFiles returns the sizes of the media files by index.
func (f *Family) mediaFiles() (map[int64]int64, error) {
	entries, err := os.ReadDir(filepath.Join(f.dir, "media"))
	if err != nil {
		f.st.opt.Log.Error("cannot list media", "err", err)
		return nil, err
	}
	files := map[int64]int64{}
	for _, e := range entries {
		n, err := strconv.ParseInt(strings.TrimSuffix(e.Name(), segSuffix), 10, 64)
		if err != nil {
			continue
		}
		info, err := e.Info()
		if err != nil {
			f.st.opt.Log.Error("cannot examine a media file", "index", n, "err", err)
			return nil, err
		}
		files[n] = info.Size()
	}
	return files, nil
}

// setAside moves a media file out of the way instead of deleting it.
func (f *Family) setAside(index int64) {
	to := filepath.Join(f.dir, "lost", filepath.Base(f.mediaPath(index)))
	if err := rename(f.mediaPath(index), to); err != nil {
		f.keepFiles[index] = true
		f.st.opt.Log.Error("a media file is damaged", "index", index, "err", err)
		return
	}
	f.st.opt.Log.Error("a media file is damaged; moved it to the lost directory", "index", index)
}

// sweepLost ends the retention of files that were set aside. Their index is about the time
// they were made.
func (f *Family) sweepLost() {
	files, _ := filepath.Glob(filepath.Join(f.dir, "lost", "*"+segSuffix))
	for _, p := range files {
		n, err := strconv.ParseInt(strings.TrimSuffix(filepath.Base(p), segSuffix), 10, 64)
		if err == nil && n+f.st.opt.RetentionTTL.Milliseconds() <= f.st.clock.ms() {
			removeQuietly(p)
		}
	}
}

// removeMediaFile deletes a segment that is no longer in the index. Windows refuses while a
// phone is still downloading it; the next sweep then removes it as an orphan.
func (f *Family) removeMediaFile(index int64) {
	if err := removeQuietly(f.mediaPath(index)); err != nil {
		f.st.opt.Log.Info("media file is in use, will remove it later", "index", index)
	}
}

// removeOrphans deletes files of segments that were deleted or have expired.
func (f *Family) removeOrphans() {
	if f.mediaUnchecked {
		return
	}
	files, err := f.mediaFiles()
	if err != nil {
		return
	}
	for n := range files {
		if f.segments[n] == nil && !f.keepFiles[n] {
			f.removeMediaFile(n)
		}
	}
	f.sweepLost()
}

// Upload is a segment being received. Finish it with Commit or Abort.
type Upload struct {
	f        *Family
	meta     protocol.MediaMeta
	tmp      *os.File
	reserved int64 // including segOverhead
	written  int64
	err      error
	done     bool
}

func (f *Family) child(device string) (protocol.Device, error) {
	d, ok := f.roster.Device(device)
	if !ok {
		return d, ErrNotMember
	}
	if d.Role != protocol.RoleChild {
		return d, protocol.ErrForbidden
	}
	return d, nil
}

// Segment is what the store remembers of a stored segment.
type Segment struct {
	startedAt int64
	hash      string
}

// Same reports whether an upload repeats the stored segment. hash is that of the ciphertext.
func (s *Segment) Same(startedAt int64, hash [sha256.Size]byte) bool {
	return s.startedAt == startedAt && s.hash == protocol.EncodeB64(hash[:])
}

// BeginMedia reserves room for a segment of at most size bytes. If one is already stored under
// that number it returns that instead, and there is nothing to upload.
func (f *Family) BeginMedia(m protocol.MediaMeta, size int64) (up *Upload, stored *Segment, err error) {
	if err := m.Validate(); err != nil {
		return nil, nil, err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if _, err := f.child(m.Device); err != nil {
		return nil, nil, err
	}
	if old := f.media[m.SosID][segKey{m.Device, m.Track, m.Seq}]; old != nil {
		return nil, &Segment{old.started, old.hash}, nil
	}
	reserve := size + segOverhead
	if err := f.admitMedia(m.Device, m.Track, reserve); err != nil {
		return nil, nil, err
	}
	tmp, err := os.CreateTemp(filepath.Join(f.dir, "tmp"), "up-*")
	if err != nil {
		return nil, nil, diskErr(err)
	}
	f.countMedia(m.Device, reserve)
	f.uploading += reserve
	return &Upload{f: f, meta: m, tmp: tmp, reserved: reserve}, nil, nil
}

// Write adds bytes to the segment.
func (u *Upload) Write(p []byte) (int, error) {
	if u.written+int64(len(p)) > u.reserved-segOverhead {
		return 0, ErrFull
	}
	if err := u.f.st.opt.fault(OpSegmentWrite, u.written); err != nil {
		return 0, u.fail(err)
	}
	n, err := u.tmp.Write(p)
	u.written += int64(n)
	return n, u.fail(err)
}

func (u *Upload) fail(err error) error {
	if err != nil {
		u.err = diskErr(fmt.Errorf("write media: %w", err))
		u.f.st.opt.Log.Error("cannot store a recording", "err", u.err)
		return u.err
	}
	return nil
}

// Err returns the relay's own error, if it could not write what it received.
func (u *Upload) Err() error { return u.err }

// Abort discards the upload. It does nothing after Commit.
func (u *Upload) Abort() {
	if u.done {
		return
	}
	u.done = true
	u.tmp.Close()
	removeQuietly(u.tmp.Name())
	u.f.mu.Lock()
	u.f.countMedia(u.meta.Device, -u.reserved)
	u.f.uploading -= u.reserved
	u.f.mu.Unlock()
}

// Commit makes the segment durable. hash is that of the ciphertext. It reports exists when
// another upload of the same segment finished first.
func (u *Upload) Commit(hash [sha256.Size]byte) (exists bool, err error) {
	defer u.Abort()
	key := segKey{u.meta.Device, u.meta.Track, u.meta.Seq}
	m := &mediaRec{at: u.f.st.stamp(), sos: u.meta.SosID, key: key, started: u.meta.StartedAt, size: u.written,
		hash: protocol.EncodeB64(hash[:])}
	tail, err := trailer(m)
	if err != nil {
		return false, err
	}
	if _, err := u.tmp.Write(tail); err != nil {
		return false, u.fail(err)
	}
	// Sync the bulk of the data before taking the lock, so other phones do not wait for it.
	if err := u.tmp.Sync(); err != nil {
		return false, u.fail(err)
	}
	if err := u.tmp.Close(); err != nil {
		return false, u.fail(err)
	}
	f := u.f
	f.mu.Lock()
	defer f.mu.Unlock()
	if _, err := f.child(u.meta.Device); err != nil {
		return false, err
	}
	if old := f.media[m.sos][key]; old != nil {
		if old.started != m.started || old.hash != m.hash {
			return false, ErrSegmentConflict
		}
		return true, nil
	}
	m.index = f.nextCursor()
	line, err := encodeRecord(m.record())
	if err != nil {
		return false, err
	}
	// File first, record second. After a crash in between, the next start finds the file and
	// adds the record, see checkMedia.
	path := f.mediaPath(m.index)
	if err := rename(u.tmp.Name(), path); err != nil {
		return false, u.fail(err)
	}
	if err := syncDir(filepath.Dir(path)); err != nil {
		removeQuietly(path)
		return false, u.fail(err)
	}
	if err := f.append(line); err != nil {
		removeQuietly(path)
		return false, err
	}
	f.head = m.index
	f.insertMedia(m)
	return false, nil
}

// ListMedia returns up to limit segments of an SOS with an index above after.
func (f *Family) ListMedia(sos string, after int64, limit int) ([]MediaItem, int64) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if after > f.head {
		after = 0
	}
	items := []MediaItem{}
	for _, m := range f.media[sos] {
		if m.index > after && !f.mediaExpired(m) {
			items = append(items, MediaItem{m.index, m.key.device, m.key.track, m.key.seq, m.started, m.size})
		}
	}
	slices.SortFunc(items, func(a, b MediaItem) int {
		if a.Index < b.Index {
			return -1
		}
		return 1
	})
	if len(items) > limit {
		items = items[:limit]
	}
	if len(items) > 0 {
		after = items[len(items)-1].Index
	}
	return items, after
}

// Recording sums up what one phone has uploaded for one SOS.
type Recording struct {
	Index      int64  `json:"index"` // of its first segment
	SosID      string `json:"sosId"`
	Device     string `json:"device"`
	Segments   int    `json:"segments"`
	Bytes      int64  `json:"bytes"`
	ReceivedAt int64  `json:"receivedAt"` // of its first segment
}

// Recordings returns up to limit recordings with an index above after, oldest first. Parents
// need it to find recordings that no alert has told them about.
func (f *Family) Recordings(after int64, limit int) ([]Recording, int64) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if after > f.head {
		after = 0
	}
	type id struct{ sos, device string }
	sums := map[id]*Recording{}
	for _, m := range f.segments {
		if f.mediaExpired(m) {
			continue
		}
		k := id{m.sos, m.key.device}
		r := sums[k]
		if r == nil {
			r = &Recording{Index: m.index, SosID: m.sos, Device: m.key.device, ReceivedAt: m.at}
			sums[k] = r
		}
		if m.index < r.Index {
			r.Index, r.ReceivedAt = m.index, m.at
		}
		r.Segments++
		r.Bytes += m.size
	}
	items := []Recording{}
	for _, r := range sums {
		if r.Index > after {
			items = append(items, *r)
		}
	}
	slices.SortFunc(items, func(a, b Recording) int { return cmp.Compare(a.Index, b.Index) })
	if len(items) > limit {
		items = items[:limit]
	}
	if len(items) > 0 {
		after = items[len(items)-1].Index
	}
	return items, after
}

type segmentFile struct {
	io.Reader
	io.Closer
}

// OpenMedia opens a stored segment for reading.
func (f *Family) OpenMedia(sos, device, track string, seq int64) (io.ReadCloser, int64, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	m := f.media[sos][segKey{device, track, seq}]
	if m == nil || f.mediaExpired(m) {
		return nil, 0, ErrNotFound
	}
	file, err := os.Open(f.mediaPath(m.index))
	if err != nil {
		return nil, 0, err
	}
	return segmentFile{io.LimitReader(file, m.size), file}, m.size, nil // without the trailer
}

// DeleteMedia removes every stored segment of an SOS.
func (f *Family) DeleteMedia(sos string) error {
	return f.deleteMedia(func(m *mediaRec) bool { return m.sos == sos })
}

// DeleteDeviceMedia removes every stored segment from a phone, which may have left the roster.
func (f *Family) DeleteDeviceMedia(device string) error {
	return f.deleteMedia(func(m *mediaRec) bool { return m.key.device == device })
}

func (f *Family) deleteMedia(match func(*mediaRec) bool) error {
	gone, err := f.dropMedia(match)
	// The record is written, so the files can go without holding up anybody's alert.
	for _, m := range gone {
		f.removeMediaFile(m.index)
	}
	return err
}

func (f *Family) dropMedia(match func(*mediaRec) bool) ([]*mediaRec, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	var gone []*mediaRec
	r := &record{K: recDrop}
	for _, m := range f.segments {
		if match(m) {
			gone = append(gone, m)
			r.Cursors = append(r.Cursors, m.index)
		}
	}
	if len(gone) == 0 {
		return nil, nil
	}
	line, err := encodeRecord(r)
	if err != nil {
		return nil, err
	}
	if err := f.append(line); err != nil {
		return nil, err
	}
	f.dead += int64(len(line))
	for _, m := range gone {
		f.forgetMedia(m)
	}
	f.maybeCompact()
	return gone, nil
}
