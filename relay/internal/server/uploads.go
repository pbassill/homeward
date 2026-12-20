package server

import (
	"errors"
	"io"
	"net/http"
	"slices"
	"sync"
	"time"
)

// An upload is the receiving side of one media segment.
//
// It moves the read deadline along with the data. An upload over a bad mobile connection may
// take as long as it needs, provided something keeps arriving.
type upload struct {
	path string // which segment
	r    io.Reader
	rc   *http.ResponseController
	wait time.Duration

	mu        sync.Mutex
	last      time.Time // when data last arrived
	cancelled bool
	err       error // what ended the body, if not its regular end
}

var errCancelled = errors.New("replaced by a newer upload")

func (u *upload) Read(p []byte) (int, error) {
	u.mu.Lock()
	err := errCancelled
	if !u.cancelled {
		err = u.rc.SetReadDeadline(time.Now().Add(u.wait))
	}
	u.mu.Unlock()
	n := 0
	if err == nil {
		n, err = u.r.Read(p)
	}
	u.mu.Lock()
	defer u.mu.Unlock()
	if n > 0 {
		u.last = time.Now()
	}
	if err != nil && err != io.EOF && u.err == nil {
		u.err = err
	}
	return n, err
}

// failure returns why the body did not arrive in full, or nil.
func (u *upload) failure() error {
	u.mu.Lock()
	defer u.mu.Unlock()
	return u.err
}

func (u *upload) cancel() {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.cancelled = true
	u.rc.SetReadDeadline(time.Now()) // wakes a Read that is waiting
}

func (u *upload) idle() time.Duration {
	u.mu.Lock()
	defer u.mu.Unlock()
	return time.Since(u.last)
}

// startUpload takes one of the device's upload slots.
//
// When a phone changes from Wi-Fi to mobile, its old connections stay half open, and their
// uploads would hold every slot until they time out, while the parents wait for pictures. So
// a new upload of the same segment replaces the old one, and if all slots are taken, one that
// has stalled gives way.
func (s *Server) startUpload(key string, u *upload) bool {
	u.last = time.Now()
	s.uploadMu.Lock()
	defer s.uploadMu.Unlock()
	list := s.uploads[key]
	drop := slices.IndexFunc(list, func(o *upload) bool { return o.path == u.path })
	if drop < 0 && len(list) >= s.cfg.Limits.MediaUploads {
		longest := s.cfg.StallTimeout / 10
		for i, o := range list {
			if d := o.idle(); d >= longest {
				drop, longest = i, d
			}
		}
		if drop < 0 {
			return false
		}
	}
	if drop >= 0 {
		list[drop].cancel()
		list = slices.Delete(list, drop, drop+1)
	}
	s.uploads[key] = append(list, u)
	return true
}

// endUpload must run before the handler returns: until then, u may be cancelled, which uses
// its connection.
func (s *Server) endUpload(key string, u *upload) {
	s.uploadMu.Lock()
	defer s.uploadMu.Unlock()
	list := slices.DeleteFunc(s.uploads[key], func(o *upload) bool { return o == u })
	if len(list) == 0 {
		delete(s.uploads, key)
		return
	}
	s.uploads[key] = list
}
