package frpclient

import (
	"context"
	"crypto/x509"
	"encoding/pem"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/Prism-Shadow/penguin-remote-client/internal/remote"
)

type loopbackFixture struct {
	runner                      *Runner
	vhost                       string
	active, accepted, posts     atomic.Int32
	drop, refuseNew, refuseOnce atomic.Bool
	lastDial, lastRefusal       atomic.Pointer[time.Time]
	controls                    chan net.Conn
	sendNext, afterRegistration chan struct{}
	wait                        func(string, time.Duration, func() bool)
}

// Each binary has a separate contract. All sockets use ephemeral loopback ports.
func startLoopback(t *testing.T, env string, budgetSeconds int) *loopbackFixture {
	t.Helper()
	binary := os.Getenv(env)
	if binary == "" {
		t.Skipf("set %s to the matching frps executable", env)
	}
	f := &loopbackFixture{
		controls: make(chan net.Conn, 32),
		sendNext: make(chan struct{}), afterRegistration: make(chan struct{}),
	}
	listen := func() net.Listener {
		l, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		return l
	}
	a, b, relay := listen(), listen(), listen()
	t.Cleanup(func() { relay.Close() })
	server := a.Addr().String()
	f.vhost = b.Addr().String()
	port := func(l net.Listener) int { return l.Addr().(*net.TCPAddr).Port }
	fixture := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	cert := fixture.TLS.Certificates[0]
	fixture.Close()
	key, err := x509.MarshalPKCS8PrivateKey(cert.PrivateKey)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	save := func(name string, data []byte) {
		if err := os.WriteFile(filepath.Join(dir, name), data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	save("ca.pem", pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: cert.Certificate[0]}))
	save("key.pem", pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: key}))
	save("frps.toml", []byte(fmt.Sprintf(`bindAddr = "127.0.0.1"
bindPort = %d
vhostHTTPPort = %d
userConnTimeout = %d
transport.tcpMux = false
transport.heartbeatTimeout = 30
transport.tls.certFile = "ca.pem"
transport.tls.keyFile = "key.pem"
auth.token = "local-fixture"
`, port(a), port(b), budgetSeconds)))
	a.Close()
	b.Close()
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	cmd := exec.CommandContext(ctx, binary, "-c", "frps.toml")
	cmd.Dir = dir
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { cancel(); cmd.Wait() })
	f.wait = func(label string, limit time.Duration, check func() bool) {
		t.Helper()
		deadline := time.Now().Add(limit)
		for !check() {
			if time.Now().After(deadline) {
				t.Fatal(label)
			}
			time.Sleep(5 * time.Millisecond)
		}
	}
	f.wait("frps startup", 5*time.Second, func() bool {
		c, e := net.DialTimeout("tcp", f.vhost, time.Second)
		if e != nil {
			return false
		}
		c.Close()
		return true
	})
	go func() {
		for {
			local, e := relay.Accept()
			if e != nil {
				return
			}
			now := time.Now()
			f.lastDial.Store(&now)
			f.accepted.Add(1)
			if f.refuseNew.Load() || f.refuseOnce.Swap(false) {
				f.lastRefusal.Store(&now)
				local.Close()
				continue
			}
			upstream, e := net.Dial("tcp", server)
			if e != nil {
				local.Close()
				continue
			}
			select {
			case f.controls <- local:
			case <-ctx.Done():
				local.Close()
				upstream.Close()
				return
			}
			f.active.Add(2)
			pump := func(dst, src net.Conn) {
				defer f.active.Add(-1)
				defer dst.Close()
				defer src.Close()
				buf := make([]byte, 32768)
				for {
					n, e := src.Read(buf)
					if n > 0 && !f.drop.Load() {
						if _, err := dst.Write(buf[:n]); err != nil {
							return
						}
					}
					if e != nil {
						return
					}
				}
			}
			go pump(local, upstream)
			go pump(upstream, local)
		}
	}()
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/probe" {
			w.Header().Set("Connection", "close")
			if r.Method == http.MethodPost {
				f.posts.Add(1)
				body, err := io.ReadAll(r.Body)
				if err != nil || string(body) != "once" {
					t.Error("unexpected POST body")
				}
			}
		}
		if r.URL.Path == "/stream" {
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprint(w, "data: before\n\n")
			w.(http.Flusher).Flush()
			select {
			case <-f.sendNext:
			case <-r.Context().Done():
				return
			}
			fmt.Fprint(w, "data: after\n\n")
			w.(http.Flusher).Flush()
			select {
			case <-f.afterRegistration:
			case <-r.Context().Done():
				return
			}
			fmt.Fprint(w, "data: registered\n\n")
			w.(http.Flusher).Flush()
			<-r.Context().Done()
			return
		}
		fmt.Fprint(w, "pong")
	}))
	t.Cleanup(backend.Close)
	cfg := remote.Config{
		Source: remote.SourceDevConfig, Device: remote.DeviceConfig{ID: "fixture"},
		Harness: remote.HarnessConfig{LocalURL: backend.URL},
		Tunnel: &remote.TunnelConfig{
			ServerAddr: "127.0.0.1", ServerPort: port(relay), Token: "local-fixture",
			TrustedCAFile: filepath.Join(dir, "ca.pem"), ProxyName: "slot", CustomDomain: "fixture.test",
		},
	}
	runner, err := NewRunner(cfg)
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- runner.Run(ctx) }()
	f.runner = runner
	t.Cleanup(func() {
		runner.GracefulClose(0)
		select {
		case err := <-done:
			if err != nil {
				t.Error(err)
			}
		case <-time.After(2 * time.Second):
			t.Error("stop hung")
			cancel()
		}
		f.wait("socket leak", 2*time.Second, func() bool { return f.active.Load() == 0 })
		n := f.accepted.Load()
		time.Sleep(650 * time.Millisecond)
		if runner.ProxyConnected() || runner.ConnectionSnapshot().DataPlaneStatus != "unknown" || f.accepted.Load() != n {
			t.Error("retried after stop")
		}
		t.Logf("after stop: sockets=%d goroutines=%d", f.active.Load(), runtime.NumGoroutine())
	})
	f.wait("first registration", 5*time.Second, runner.ProxyConnected)
	if runner.ConnectionPhase() != "connected" {
		t.Fatal("initial phase")
	}
	f.wait("pool startup", 2*time.Second, func() bool { return f.active.Load() == 4 })
	if runner.ConnectionSnapshot().DataPlaneStatus != "unknown" {
		t.Fatal("an unused pool entry is not a handoff")
	}
	return f
}

// Upstream FRPS keeps assigned streams alive after a control disconnect.
func TestLoopbackRecovery(t *testing.T) {
	f := startLoopback(t, "FRPS_TEST_BINARY", 10)
	runner, wait, controls := f.runner, f.wait, f.controls
	drop, active, vhost := &f.drop, &f.active, f.vhost
	before := runtime.NumGoroutine()
	cycles := 3
	if os.Getenv("FRPS_LONG") == "1" {
		cycles = 4
	}
	for i := 0; i < cycles; i++ {
		var socket net.Conn
		select {
		case socket = <-controls:
		case <-time.After(time.Second):
			t.Fatal("no control")
		}
		select {
		case <-controls:
		case <-time.After(time.Second):
			t.Fatal("no pooled work connection")
		}
		if i == 3 {
			time.Sleep(62 * time.Second)
			if !runner.ProxyConnected() {
				t.Fatal("healthy connection expired")
			}
		}
		start := time.Now()
		if i == 3 {
			drop.Store(true)
		} else {
			socket.Close()
		}
		wait("lost status", 35*time.Second, func() bool { return !runner.ProxyConnected() })
		detected := time.Since(start)
		if runner.ConnectionPhase() != "reconnecting" {
			t.Fatal("registered connection did not transition to reconnecting")
		}
		drop.Store(false)
		wait("new registration", 35*time.Second, runner.ProxyConnected)
		if i == 3 && time.Since(start)-detected > 3*time.Second {
			t.Fatal("stable connection inherited retry history")
		}
		wait("old sockets still open", 2*time.Second, func() bool { return active.Load() == 4 })
		t.Logf("cycle=%d detect=%v recover_after_detection=%v activeSockets=%d goroutines=%d -> %d", i+1, detected, time.Since(start)-detected, active.Load(), before, runtime.NumGoroutine())
	}
	request, _ := http.NewRequest("GET", "http://"+vhost+"/", nil)
	request.Host = "fixture.test"
	response, err := (&http.Client{Timeout: 5 * time.Second}).Do(request)
	if err != nil {
		t.Fatal(err)
	}
	data, err := io.ReadAll(response.Body)
	response.Body.Close()
	if err != nil || string(data) != "pong" {
		t.Fatalf("work failed status=%d err=%v", response.StatusCode, err)
	}
	// Drop only the current control socket after an independent stream
	// has already delivered data. Explicit stop must still release that stream.
	var current net.Conn
	select {
	case current = <-controls:
	case <-time.After(time.Second):
		t.Fatal("missing control")
	}
	streamRequest, _ := http.NewRequest("GET", "http://"+vhost+"/stream", nil)
	streamRequest.Host = "fixture.test"
	stream, err := (&http.Client{Timeout: 25 * time.Second}).Do(streamRequest)
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Body.Close()
	readEvent := func(want string) {
		t.Helper()
		buf := make([]byte, len(want))
		if _, err := io.ReadFull(stream.Body, buf); err != nil || string(buf) != want {
			t.Fatalf("SSE expected %q got %q err=%v", want, buf, err)
		}
	}
	readEvent("data: before\n\n")
	current.Close()
	wait("control still connected", 2*time.Second, func() bool { return runner.ConnectionPhase() == "reconnecting" })
	time.Sleep(100 * time.Millisecond)
	close(f.sendNext)
	readEvent("data: after\n\n")
	wait("replacement control registration", 18*time.Second, runner.ProxyConnected)
	close(f.afterRegistration)
	readEvent("data: registered\n\n")
	// Only the replacement control, its first spare and the original SSE stream remain.
	wait("replacement pool", 2*time.Second, func() bool { return active.Load() == 6 })
	if runner.ConnectionSnapshot().DataPlaneStatus != "unknown" {
		t.Fatal("replacement inherited old stream health")
	}
	// Stop before closing the response to exercise service-owned cleanup.
	runner.GracefulClose(0)
	if n, err := stream.Body.Read(make([]byte, 1)); n != 0 || (err != io.EOF && err != io.ErrUnexpectedEOF) {
		t.Fatalf("expected end of assigned stream after stop: n=%d err=%v", n, err)
	}
}

func (f *loopbackFixture) probe(t *testing.T, method string, wantStatus int, wantMarker string) time.Duration {
	t.Helper()
	var payload io.Reader
	if method == http.MethodPost {
		payload = strings.NewReader("once")
	}
	req, err := http.NewRequest(method, "http://"+f.vhost+"/probe", payload)
	if err != nil {
		t.Fatal(err)
	}
	req.Host = "fixture.test"
	req.Close = true
	start := time.Now()
	resp, err := (&http.Client{Timeout: 13 * time.Second}).Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	elapsed := time.Since(start)
	marker := resp.Header.Get("X-Penguin-Remote-Error")
	t.Logf("%s elapsed=%v status=%d marker=%q dials=%d snapshot=%+v", method, elapsed, resp.StatusCode, marker, f.accepted.Load(), f.runner.ConnectionSnapshot())
	if err != nil || resp.StatusCode != wantStatus || marker != wantMarker || (wantStatus == http.StatusOK && string(body) != "pong") {
		t.Fatalf("expected %d marker=%q, read error=%v", wantStatus, wantMarker, err)
	}
	return elapsed
}

func (f *loopbackFixture) checkRecovery(t *testing.T) {
	t.Helper()
	if s := f.runner.ConnectionSnapshot(); s.Phase != "connected" || s.DataPlaneStatus != "degraded" || s.ConsecutiveWorkFailures < 3 {
		t.Fatalf("work outage not isolated: %+v", s)
	}
	f.refuseNew.Store(false)
	f.probe(t, http.MethodGet, http.StatusOK, "")
	if s := f.runner.ConnectionSnapshot(); s.Phase != "connected" || s.DataPlaneStatus != "healthy" || s.ConsecutiveWorkFailures != 0 {
		t.Fatalf("handoff did not recover: %+v", s)
	}
}

// The client repository's legacy adapter adds a marker to upstream's 404.
func TestLegacyWorkRecovery(t *testing.T) {
	f := startLoopback(t, "FRPS_LEGACY_TEST_BINARY", 2)
	f.refuseNew.Store(true)
	f.probe(t, http.MethodGet, http.StatusOK, "")
	for range 3 {
		f.probe(t, http.MethodGet, http.StatusNotFound, "tunnel_unavailable")
	}
	f.checkRecovery(t)
}

// Penguin FRPS owns the retry and enforces a single 10s checkout budget.
// Keep the control open throughout the outage. No client request is replayed.
func TestPenguinWorkRecovery(t *testing.T) {
	f := startLoopback(t, "PENGUIN_FRPS_TEST_BINARY", 10)
	f.refuseOnce.Store(true)
	f.probe(t, http.MethodGet, http.StatusOK, "") // consume the initial spare
	f.wait("missing spare replacement", 2*time.Second, func() bool { return !f.refuseOnce.Load() })
	before := f.accepted.Load()
	f.refuseOnce.Store(true) // first demand dial fails, allow the server retry
	elapsed := f.probe(t, http.MethodPost, http.StatusOK, "")
	refused := f.lastRefusal.Load()
	if refused == nil || f.refuseOnce.Load() {
		t.Fatal("POST did not exercise a failed demand dial")
	}
	gap := f.lastDial.Load().Sub(*refused)
	t.Logf("POST work dial interval=%v", gap)
	if dials := f.accepted.Load() - before; dials != 2 || gap < 2900*time.Millisecond || gap > 4*time.Second || elapsed > 5*time.Second {
		t.Fatalf("expected one 3s retry, dials=%d gap=%v elapsed=%v", dials, gap, elapsed)
	}
	if f.posts.Load() != 1 {
		t.Fatalf("POST delivered %d times", f.posts.Load())
	}
	f.refuseNew.Store(true)
	for range 2 {
		elapsed = f.probe(t, http.MethodGet, http.StatusGatewayTimeout, "tunnel_timeout")
		if elapsed < 9800*time.Millisecond || elapsed > 12*time.Second {
			t.Fatalf("expected one 10s budget, got %v", elapsed)
		}
	}
	f.checkRecovery(t)
	if f.posts.Load() != 1 {
		t.Fatalf("POST replayed after recovery: %d deliveries", f.posts.Load())
	}
	t.Log("POST deliveries=1")
}

// Penguin FRPS revokes assigned streams with their owning control.
func TestPenguinControlReclaimsStream(t *testing.T) {
	f := startLoopback(t, "PENGUIN_FRPS_TEST_BINARY", 10)
	control := <-f.controls
	req, _ := http.NewRequest(http.MethodGet, "http://"+f.vhost+"/stream", nil)
	req.Host = "fixture.test"
	stream, err := (&http.Client{Timeout: 5 * time.Second}).Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Body.Close()
	const first = "data: before\n\n"
	buf := make([]byte, len(first))
	if _, err := io.ReadFull(stream.Body, buf); err != nil || string(buf) != first {
		t.Fatalf("SSE not established: %v", err)
	}
	control.Close()
	if n, err := stream.Body.Read(buf); n != 0 || (err != io.EOF && err != io.ErrUnexpectedEOF) {
		t.Fatalf("expected revoked SSE, n=%d err=%v", n, err)
	}
}
