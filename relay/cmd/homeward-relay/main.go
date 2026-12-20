// Command homeward-relay passes sealed messages between a family's phones.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/pbassill/homeward/relay/internal/server"
	"github.com/pbassill/homeward/relay/internal/store"
)

const (
	minSetupToken = 24
	minMaxBytes   = 256 << 20
)

type config struct {
	listen      string
	data        string
	setupToken  string
	retention   int64
	queue       int64
	maxBytes    int64
	trustProxy  bool
	healthcheck bool
}

// parse reads flags, with the environment as defaults. The setup token can come from the
// environment or a file but not from a flag, because other users can see a command line.
func parse(args []string, getenv func(string) string) (config, error) {
	var c config
	var tokenFile string
	env := func(name, def string) string {
		if v := getenv(name); v != "" {
			return v
		}
		return def
	}
	num := func(name string, def int64) (int64, error) {
		v := getenv(name)
		if v == "" {
			return def, nil
		}
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil {
			return 0, fmt.Errorf("%s must be a whole number", name)
		}
		return n, nil
	}
	retention, err1 := num("HOMEWARD_RETENTION_DAYS", 30)
	queue, err2 := num("HOMEWARD_QUEUE_DAYS", 7)
	maxBytes, err3 := num("HOMEWARD_MAX_BYTES", 5<<30)
	trust := false
	var err4 error
	if v := getenv("HOMEWARD_TRUST_PROXY"); v != "" {
		if trust, err4 = strconv.ParseBool(v); err4 != nil {
			err4 = errors.New("HOMEWARD_TRUST_PROXY must be true or false")
		}
	}
	if err := errors.Join(err1, err2, err3, err4); err != nil {
		return c, err
	}

	fs := flag.NewFlagSet("homeward-relay", flag.ContinueOnError)
	fs.StringVar(&c.listen, "listen", env("HOMEWARD_LISTEN", "127.0.0.1:8787"), "address to listen on (HOMEWARD_LISTEN)")
	fs.StringVar(&c.data, "data", env("HOMEWARD_DATA", "data"), "data directory (HOMEWARD_DATA)")
	fs.StringVar(&tokenFile, "setup-token-file", "", "file with the setup token, instead of HOMEWARD_SETUP_TOKEN")
	fs.Int64Var(&c.retention, "retention-days", retention, "days to keep SOS media (HOMEWARD_RETENTION_DAYS)")
	fs.Int64Var(&c.queue, "queue-days", queue, "days to keep undelivered messages (HOMEWARD_QUEUE_DAYS)")
	fs.Int64Var(&c.maxBytes, "max-bytes", maxBytes, "bytes to store per family (HOMEWARD_MAX_BYTES)")
	fs.BoolVar(&c.trustProxy, "trust-proxy", trust, "take client addresses from X-Forwarded-For; only behind your own proxy (HOMEWARD_TRUST_PROXY)")
	fs.BoolVar(&c.healthcheck, "healthcheck", false, "ask a running relay whether it is healthy, then exit")
	if err := fs.Parse(args); err != nil {
		return c, err
	}
	if fs.NArg() > 0 {
		return c, fmt.Errorf("unexpected argument %q", fs.Arg(0))
	}

	c.setupToken = strings.TrimSpace(getenv("HOMEWARD_SETUP_TOKEN"))
	if tokenFile != "" {
		b, err := os.ReadFile(tokenFile)
		if err != nil {
			return c, fmt.Errorf("setup token file: %w", err)
		}
		if c.setupToken = strings.TrimSpace(string(b)); c.setupToken == "" {
			return c, errors.New("setup token file is empty")
		}
	}
	if c.setupToken != "" && len(c.setupToken) < minSetupToken {
		return c, fmt.Errorf("the setup token must have at least %d characters", minSetupToken)
	}
	if c.retention < 1 || c.retention > 3650 || c.queue < 1 || c.queue > 3650 {
		return c, errors.New("days must be between 1 and 3650")
	}
	if c.maxBytes < minMaxBytes {
		return c, fmt.Errorf("HOMEWARD_MAX_BYTES must be at least %d", minMaxBytes)
	}
	return c, nil
}

func main() {
	c, err := parse(os.Args[1:], os.Getenv)
	if errors.Is(err, flag.ErrHelp) {
		return
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "homeward-relay:", err)
		os.Exit(2)
	}
	if c.healthcheck {
		if err := healthcheck(c.listen); err != nil {
			fmt.Fprintln(os.Stderr, "homeward-relay:", err)
			os.Exit(1)
		}
		return
	}
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx, c, log, nil); err != nil {
		log.Error("relay stopped", "err", err)
		os.Exit(1)
	}
}

func healthcheck(listen string) error {
	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		return err
	}
	if ip := net.ParseIP(host); host == "" || (ip != nil && ip.IsUnspecified()) {
		host = "127.0.0.1"
	}
	hc := http.Client{Timeout: 3 * time.Second}
	res, err := hc.Get("http://" + net.JoinHostPort(host, port) + "/healthz")
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return fmt.Errorf("unhealthy: status %d", res.StatusCode)
	}
	return nil
}

// run serves until ctx ends. ready, if not nil, receives the address once it is listening.
func run(ctx context.Context, c config, log *slog.Logger, ready chan<- string) error {
	// Listen before opening the data: a second relay started by mistake fails here and does
	// not touch files the first one is using.
	ln, err := net.Listen("tcp", c.listen)
	if err != nil {
		return err
	}
	defer ln.Close()
	const day = 24 * time.Hour
	st, err := store.Open(c.data, store.Options{
		QueueTTL: time.Duration(c.queue) * day, RetentionTTL: time.Duration(c.retention) * day,
		MaxBytes: c.maxBytes, Log: log,
	})
	if err != nil {
		return err
	}
	defer st.Close()

	app := server.New(st, server.Config{SetupToken: c.setupToken, TrustProxy: c.trustProxy, Log: log})
	defer app.Close()
	srv := &http.Server{
		Handler:           app.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		// These suit small JSON requests. The stream and media handlers move their own
		// deadlines along with the data.
		ReadTimeout:    30 * time.Second,
		WriteTimeout:   60 * time.Second,
		IdleTimeout:    120 * time.Second,
		MaxHeaderBytes: 16 << 10,
		ErrorLog:       slog.NewLogLogger(log.Handler(), slog.LevelWarn),
	}
	log.Info("relay listening", "addr", ln.Addr().String(), "setup", c.setupToken != "",
		"queueDays", c.queue, "retentionDays", c.retention, "maxBytes", c.maxBytes, "trustProxy", c.trustProxy)
	if ready != nil {
		ready <- ln.Addr().String()
	}

	served := make(chan error, 1)
	go func() { served <- srv.Serve(ln) }()
	select {
	case err := <-served:
		return err
	case <-ctx.Done():
	}
	log.Info("shutting down")
	app.Close() // ends the streams, which Shutdown would otherwise wait for
	grace, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.Shutdown(grace); err != nil {
		srv.Close()
	}
	log.Info("stopped")
	return nil
}
