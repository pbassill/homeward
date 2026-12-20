package main

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/pbassill/homeward/relay/internal/client"
	"github.com/pbassill/homeward/relay/internal/protocol"
)

func env(kv ...string) func(string) string {
	m := map[string]string{}
	for i := 0; i < len(kv); i += 2 {
		m[kv[i]] = kv[i+1]
	}
	return func(k string) string { return m[k] }
}

func TestParse(t *testing.T) {
	c, err := parse(nil, env())
	if err != nil || c.listen != "127.0.0.1:8787" || c.retention != 30 || c.queue != 7 || c.trustProxy || c.setupToken != "" {
		t.Fatalf("defaults: %+v %v", c, err)
	}
	token := strings.Repeat("x", 24)
	c, err = parse([]string{"-queue-days", "3"}, env("HOMEWARD_QUEUE_DAYS", "9", "HOMEWARD_RETENTION_DAYS", "4",
		"HOMEWARD_SETUP_TOKEN", token, "HOMEWARD_TRUST_PROXY", "true"))
	if err != nil || c.queue != 3 || c.retention != 4 || c.setupToken != token || !c.trustProxy {
		t.Fatalf("%+v %v", c, err)
	}
	file := filepath.Join(t.TempDir(), "token")
	os.WriteFile(file, []byte(token+"\n"), 0o600)
	if c, err := parse([]string{"-setup-token-file", file}, env()); err != nil || c.setupToken != token {
		t.Fatalf("%+v %v", c, err)
	}
	for _, bad := range []func(string) string{
		env("HOMEWARD_SETUP_TOKEN", token[1:]),
		env("HOMEWARD_MAX_BYTES", "lots"),
		env("HOMEWARD_MAX_BYTES", "1000"),
		env("HOMEWARD_QUEUE_DAYS", "0"),
		env("HOMEWARD_TRUST_PROXY", "perhaps"),
	} {
		if _, err := parse(nil, bad); err == nil {
			t.Error("bad setting accepted")
		}
	}
}

type syncBuffer struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuffer) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.Write(p)
}

func (s *syncBuffer) String() string { s.mu.Lock(); defer s.mu.Unlock(); return s.b.String() }

// TestShutdownEndsStreams runs the real server with its real timeouts, and also checks that
// nothing secret reached the log.
func TestShutdownEndsStreams(t *testing.T) {
	token := strings.Repeat("setup-token-", 3)
	var logs syncBuffer
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	ready, done := make(chan string, 1), make(chan error, 1)
	c := config{listen: "127.0.0.1:0", data: t.TempDir(), setupToken: token, retention: 30, queue: 7, maxBytes: minMaxBytes}
	go func() { done <- run(ctx, c, slog.New(slog.NewJSONHandler(&logs, nil)), ready) }()
	var addr string
	select {
	case addr = <-ready:
	case err := <-done:
		t.Fatal(err)
	}
	if err := healthcheck(addr); err != nil {
		t.Fatal(err)
	}
	fam, err := client.NewFamily()
	if err != nil {
		t.Fatal(err)
	}
	p, err := client.NewPhone("http://"+addr, protocol.RoleParent, fam)
	if err != nil {
		t.Fatal(err)
	}
	p.HTTP = &http.Client{Transport: &http.Transport{}}
	if err := p.CreateFamily(t.Context(), token, "Parent 1"); err != nil {
		t.Fatal(err)
	}
	if err := p.Login(t.Context()); err != nil {
		t.Fatal(err)
	}
	st, err := p.Stream(t.Context(), 0)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if it, err := st.Next(); err != nil || it.Type != "roster" {
		t.Fatalf("%+v %v", it, err)
	}
	e, _, err := p.Send(t.Context(), "all", "queue", map[string]any{"t": "broadcast", "text": "hello", "urgent": false})
	if err != nil {
		t.Fatal(err)
	}

	start := time.Now()
	cancel()
	if _, err := st.Next(); err != io.EOF {
		t.Fatalf("stream should end cleanly, got %v", err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if d := time.Since(start); d > 5*time.Second {
		t.Errorf("shutdown took %v", d)
	}
	for what, secret := range map[string]string{"setup token": token, "session token": p.Token, "ciphertext": e.CT,
		"signature": e.Sig, "device id": p.ID, "family id": fam.ID} {
		if strings.Contains(logs.String(), secret) {
			t.Errorf("%s in the log", what)
		}
	}
	if !strings.Contains(logs.String(), `"route":"POST /v1/envelopes","status":202`) {
		t.Errorf("request not logged:\n%s", logs.String())
	}
}
