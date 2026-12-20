package server

import (
	"crypto/sha256"
	"errors"
	"io"
	"net/http"
	"strconv"
	"time"

	"github.com/pbassill/homeward/relay/internal/protocol"
	"github.com/pbassill/homeward/relay/internal/store"
)

const mediaPage = 500

// steadyWriter does for a download what upload does for an upload.
type steadyWriter struct {
	w    io.Writer
	rc   *http.ResponseController
	wait time.Duration
}

func (s steadyWriter) Write(p []byte) (int, error) {
	if err := s.rc.SetWriteDeadline(time.Now().Add(s.wait)); err != nil {
		return 0, err
	}
	return s.w.Write(p)
}

func (s *Server) putMedia(w http.ResponseWriter, r *http.Request, c caller) {
	seq, err1 := protocol.ParseUint(r.PathValue("seq"), protocol.MaxSeq)
	started, err2 := protocol.ParseUint(r.Header.Get("X-Homeward-Started-At"), protocol.MaxTimestamp)
	m := protocol.MediaMeta{Family: c.fam.ID(), Device: c.ID, SosID: r.PathValue("sosId"),
		Track: r.PathValue("track"), Seq: seq, StartedAt: started}
	if err1 != nil || err2 != nil || m.Validate() != nil {
		fail(w, http.StatusBadRequest, "bad_request")
		return
	}
	if r.ContentLength > protocol.MaxMediaBytes {
		fail(w, http.StatusRequestEntityTooLarge, "too_large")
		return
	}
	rc := http.NewResponseController(w)
	body := &upload{path: r.URL.Path, r: http.MaxBytesReader(w, r.Body, protocol.MaxMediaBytes), rc: rc, wait: s.cfg.StallTimeout}
	if !s.startUpload(c.key(), body) {
		w.Header().Set("Retry-After", "1")
		fail(w, http.StatusTooManyRequests, "too_many_uploads")
		return
	}
	defer s.endUpload(c.key(), body)
	// The server's write deadline counts from the start of the request, so renew it before
	// answering.
	answering := func() { rc.SetWriteDeadline(time.Now().Add(s.cfg.StallTimeout)) }

	size := r.ContentLength
	if size < 0 {
		size = protocol.MaxMediaBytes
	}
	up, stored, err := c.fam.BeginMedia(m, size)
	if err != nil {
		answering()
		s.failWith(w, err)
		return
	}
	// If the number is taken, read and check the body all the same. The phone deletes its copy
	// when it hears that the relay has the segment, so that must be true of this very one.
	var dst io.Writer = io.Discard
	if up != nil {
		defer up.Abort()
		dst = up
	}
	head, err := protocol.ReadMediaHead(body)
	if err == nil {
		_, err = dst.Write(head.Bytes())
	}
	sum := sha256.New()
	var n int64
	if err == nil {
		n, err = io.Copy(io.MultiWriter(dst, sum), body)
	}
	answering()
	switch {
	case up != nil && up.Err() != nil: // the relay's fault, not the phone's
		s.failWith(w, up.Err())
		return
	case body.failure() != nil:
		failRead(w, body.failure())
		return
	case errors.Is(err, protocol.ErrMediaFormat), err == nil && n < protocol.TagBytes:
		fail(w, http.StatusBadRequest, "bad_media")
		return
	case err != nil:
		s.failWith(w, err)
		return
	}
	// The relay checks the signature to notice damage in transit while the phone still has
	// the segment, and to keep unsigned data off the disk.
	hash := [sha256.Size]byte(sum.Sum(nil))
	if err := head.VerifySig(m, hash, c.SignPub); err != nil {
		fail(w, http.StatusBadRequest, "bad_signature")
		return
	}
	exists := true
	if up != nil {
		exists, err = up.Commit(hash)
	} else if !stored.Same(started, hash) {
		err = store.ErrSegmentConflict
	}
	answering()
	switch {
	case err != nil:
		s.failWith(w, err)
	case exists:
		reply(w, http.StatusOK, struct{}{})
	default:
		reply(w, http.StatusCreated, struct{}{})
	}
}

// listRecordings lists what is stored by SOS and phone. A parent needs it to find recordings
// that take up space although no alert mentioned them.
func (s *Server) listRecordings(w http.ResponseWriter, r *http.Request, c caller) {
	after, ok := queryInt(r, "after", 0, protocol.MaxTimestamp)
	if !ok {
		fail(w, http.StatusBadRequest, "bad_query")
		return
	}
	items, next := c.fam.Recordings(after, mediaPage)
	reply(w, http.StatusOK, map[string]any{"items": items, "next": next})
}

// deleteDeviceMedia deletes everything one phone has uploaded, also after its removal.
func (s *Server) deleteDeviceMedia(w http.ResponseWriter, r *http.Request, c caller) {
	device := r.URL.Query().Get("device")
	if !protocol.ValidID(device) {
		fail(w, http.StatusBadRequest, "bad_query")
		return
	}
	if err := c.fam.DeleteDeviceMedia(device); err != nil {
		s.failWith(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) listMedia(w http.ResponseWriter, r *http.Request, c caller) {
	after, ok := queryInt(r, "after", 0, protocol.MaxTimestamp)
	sos := r.PathValue("sosId")
	if !ok || !protocol.ValidID(sos) {
		fail(w, http.StatusBadRequest, "bad_request")
		return
	}
	items, next := c.fam.ListMedia(sos, after, mediaPage)
	reply(w, http.StatusOK, map[string]any{"items": items, "next": next})
}

func (s *Server) getMedia(w http.ResponseWriter, r *http.Request, c caller) {
	sos, device, track := r.PathValue("sosId"), r.PathValue("device"), r.PathValue("track")
	seq, err := protocol.ParseUint(r.PathValue("seq"), protocol.MaxSeq)
	if err != nil || !protocol.ValidID(sos) || !protocol.ValidID(device) || !protocol.ValidTrack(track) {
		fail(w, http.StatusBadRequest, "bad_request")
		return
	}
	f, size, err := c.fam.OpenMedia(sos, device, track, seq)
	if err != nil {
		s.failWith(w, err)
		return
	}
	defer f.Close()
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.FormatInt(size, 10))
	w.WriteHeader(http.StatusOK)
	// Copy in small pieces so that each one gets a fresh deadline.
	buf := make([]byte, 64<<10)
	io.CopyBuffer(steadyWriter{w, http.NewResponseController(w), s.cfg.StallTimeout}, struct{ io.Reader }{f}, buf)
}

func (s *Server) deleteMedia(w http.ResponseWriter, r *http.Request, c caller) {
	sos := r.PathValue("sosId")
	if !protocol.ValidID(sos) {
		fail(w, http.StatusBadRequest, "bad_request")
		return
	}
	if err := c.fam.DeleteMedia(sos); err != nil {
		s.failWith(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
