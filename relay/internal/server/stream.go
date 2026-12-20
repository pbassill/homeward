package server

import (
	"encoding/json"
	"errors"
	"net/http"
	"time"

	"github.com/pbassill/homeward/relay/internal/protocol"
	"github.com/pbassill/homeward/relay/internal/store"
)

const streamPage = 50

type streamLine struct {
	Type       string `json:"type"`
	Cursor     *int64 `json:"cursor,omitempty"`
	ReceivedAt int64  `json:"receivedAt,omitempty"`
	Envelope   any    `json:"envelope,omitempty"`
	JoinID     string `json:"joinId,omitempty"`
}

func line(l streamLine) ([]byte, error) {
	b, err := json.Marshal(l)
	return append(b, '\n'), err
}

func envelopeLine(cursor, receivedAt int64, env any) ([]byte, error) {
	return line(streamLine{Type: "envelope", Cursor: &cursor, ReceivedAt: receivedAt, Envelope: env})
}

var errStreamEnded = errors.New("stream ended")

// getStream holds the response open and writes one JSON object a line.
//
// Only this goroutine writes, and every line has its own deadline. A phone that stops reading
// is disconnected when the deadline passes. It loses nothing: its cursor has not moved, and
// the store still has everything after it.
func (s *Server) getStream(w http.ResponseWriter, r *http.Request, c caller) {
	after, ok := queryInt(r, "after", 0, protocol.MaxTimestamp)
	if !ok {
		fail(w, http.StatusBadRequest, "bad_query")
		return
	}
	rc := http.NewResponseController(w)
	// The server's read deadline would end the stream, and its write deadline is replaced
	// line by line.
	if err := rc.SetReadDeadline(time.Time{}); err != nil {
		s.failWith(w, err)
		return
	}
	sub := s.hub.open(c.fam.ID(), c.ID)
	defer s.hub.remove(sub)

	w.Header().Set("Content-Type", "application/x-ndjson")
	w.Header().Set("X-Accel-Buffering", "no") // for operators who use nginx
	w.WriteHeader(http.StatusOK)

	var wrote time.Time
	write := func(b []byte) error {
		if sub.ended() {
			return errStreamEnded
		}
		if err := rc.SetWriteDeadline(time.Now().Add(s.cfg.StallTimeout)); err != nil {
			return err
		}
		if _, err := w.Write(b); err != nil {
			return err
		}
		wrote = time.Now()
		return rc.Flush()
	}

	// The phone may have been offline when the roster changed, or when a joining phone
	// answered. Say so before anything else, because it needs the current roster to check
	// the envelopes that follow.
	sub.addRoster()
	if c.Role == protocol.RoleParent {
		for _, id := range s.joins.requested(c.fam.ID(), c.ID) {
			sub.addJoin(id)
		}
	}
	ping := time.NewTimer(s.cfg.PingInterval)
	defer ping.Stop()
	for {
		more, err := s.pump(sub, c, &after, write)
		if err != nil {
			if !errors.Is(err, errStreamEnded) && !errors.Is(err, store.ErrNotMember) && r.Context().Err() == nil {
				s.log.Info("stream dropped", "device", c.ID[:6], "err", err)
			}
			return
		}
		if more {
			continue
		}
		// Count from the last line written, not from the last time round. Other phones' envelopes
		// wake this stream too, and during an SOS they come all the time.
		quiet := time.Since(wrote)
		if quiet >= s.cfg.PingInterval {
			if err := write([]byte(`{"type":"ping"}` + "\n")); err != nil {
				return
			}
			continue
		}
		ping.Reset(s.cfg.PingInterval - quiet)
		select {
		case <-sub.wake:
		case <-ping.C:
		case <-sub.done:
			return
		case <-r.Context().Done():
			return
		}
	}
}

// pump writes what is waiting: events, then one page of stored envelopes, then live ones. It
// reports whether the store may hold more. Live envelopes do not wait for the last page: a
// child's position is of no use to a parent after a long backlog has been read.
func (s *Server) pump(sub *sub, c caller, after *int64, write func([]byte) error) (more bool, err error) {
	roster, joins := sub.takeEvents()
	if roster {
		if err := write([]byte(`{"type":"roster"}` + "\n")); err != nil {
			return false, err
		}
	}
	for _, id := range joins {
		b, err := line(streamLine{Type: "join", JoinID: id})
		if err != nil {
			return false, err
		}
		if err := write(b); err != nil {
			return false, err
		}
	}
	items, next, err := c.fam.After(c.ID, c.SignPub, *after, streamPage)
	if err != nil {
		return false, err
	}
	for _, it := range items {
		b, err := envelopeLine(it.Cursor, it.ReceivedAt, it.Envelope)
		if err != nil {
			return false, err
		}
		if err := write(b); err != nil {
			return false, err
		}
	}
	*after = next
	lines, dropped := sub.takeLive()
	if dropped > 0 {
		s.log.Info("slow stream: dropped live envelopes", "device", c.ID[:6], "count", dropped)
	}
	for _, b := range lines {
		if err := write(b); err != nil {
			return false, err
		}
	}
	return len(items) > 0, nil
}
