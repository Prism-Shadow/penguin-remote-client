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
	"sync/atomic"
	"testing"
	"time"

	"github.com/Prism-Shadow/penguin-remote-client/internal/remote"
)

// Use an independently built, unmodified frps and only ephemeral loopback ports.
// The relay can cut one control socket or silently drop its traffic.
func TestLoopbackRecovery(t *testing.T) {
	binary := os.Getenv("FRPS_TEST_BINARY")
	if binary == "" {
		t.Skip("set FRPS_TEST_BINARY to the local frps executable")
	}
	listen := func() net.Listener {
		l, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		return l
	}
	a, b, relay := listen(), listen(), listen()
	defer relay.Close()
	server := a.Addr().String()
	vhost := b.Addr().String()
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
transport.tcpMux = false
transport.heartbeatTimeout = 30
transport.tls.certFile = "ca.pem"
transport.tls.keyFile = "key.pem"
auth.token = "local-fixture"
`, port(a), port(b))))
	a.Close()
	b.Close()
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	cmd := exec.CommandContext(ctx, binary, "-c", "frps.toml")
	cmd.Dir = dir
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { cancel(); cmd.Wait() }()
	wait := func(label string, limit time.Duration, check func() bool) {
		deadline := time.Now().Add(limit)
		for !check() {
			if time.Now().After(deadline) {
				t.Fatal(label)
			}
			time.Sleep(5 * time.Millisecond)
		}
	}
	wait("frps startup", 5*time.Second, func() bool {
		c, e := net.DialTimeout("tcp", vhost, time.Second)
		if e != nil {
			return false
		}
		c.Close()
		return true
	})
	var active, accepted atomic.Int32
	var drop atomic.Bool
	controls := make(chan net.Conn, 32)
	go func() {
		for {
			local, e := relay.Accept()
			if e != nil {
				return
			}
			accepted.Add(1)
			upstream, e := net.Dial("tcp", server)
			if e != nil {
				local.Close()
				continue
			}
			controls <- local
			active.Add(2)
			pump := func(dst, src net.Conn) {
				defer active.Add(-1)
				defer dst.Close()
				defer src.Close()
				buf := make([]byte, 32768)
				for {
					n, e := src.Read(buf)
					if n > 0 && !drop.Load() {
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
	sendNext := make(chan struct{})
	afterRegistration := make(chan struct{})
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/stream" {
			w.Header().Set("Content-Type", "text/event-stream")
			fmt.Fprint(w, "data: before\n\n")
			w.(http.Flusher).Flush()
			select {
			case <-sendNext:
			case <-r.Context().Done():
				return
			}
			fmt.Fprint(w, "data: after\n\n")
			w.(http.Flusher).Flush()
			select {
			case <-afterRegistration:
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
	defer backend.Close()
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
	wait("first registration", 5*time.Second, runner.ProxyConnected)
	if runner.ConnectionPhase() != "connected" {
		t.Fatal("initial phase")
	}
	wait("pool startup", 2*time.Second, func() bool { return active.Load() == 4 })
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
	close(sendNext)
	readEvent("data: after\n\n")
	wait("replacement control registration", 18*time.Second, runner.ProxyConnected)
	close(afterRegistration)
	readEvent("data: registered\n\n")
	runner.GracefulClose(0)
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("stop hung")
	}
	wait("socket leak", 2*time.Second, func() bool { return active.Load() == 0 })
	n := accepted.Load()
	time.Sleep(650 * time.Millisecond)
	if runner.ProxyConnected() || accepted.Load() != n {
		t.Fatal("retried after stop")
	}
	t.Logf("after stop: sockets=%d goroutines=%d", active.Load(), runtime.NumGoroutine())
}
