// Added by Penguin Remote contributors in 2026. See REMOTE_CHANGES.md.
// Copyright 2026 Prism Shadow and Penguin Remote contributors
// SPDX-License-Identifier: Apache-2.0

package client

import (
	"context"
	"io"
	"net"
	"sync"
	"syscall"
	"testing"
	"testing/synctest"
	"time"

	"github.com/stretchr/testify/require"

	v1 "github.com/fatedier/frp/pkg/config/v1"
	"github.com/fatedier/frp/pkg/msg"
)

func workTestControl(t *testing.T, observe func(TunnelEvent)) *Control {
	t.Helper()
	ctx, cancel := context.WithCancel(t.Context())
	if observe != nil {
		ctx = context.WithValue(ctx, traceKey{}, &attemptTrace{id: 17, observe: observe})
	}
	a, b := net.Pipe()
	d := newTestControlSessionDialer(t, "v1", nil, nil)
	ctl, err := NewControl(ctx, &SessionContext{
		Common: d.common, Auth: d.auth, Conn: msg.NewConn(a, msg.NewV1ReadWriter(a)),
	})
	require.NoError(t, err)
	ctl.cancel = cancel
	t.Cleanup(func() {
		ctl.Close()
		b.Close()
	})
	return ctl
}

func failedWork(ctl *Control, err error) {
	ctl.sessionCtx.Connector = newMessageConnector(&failingConnector{err: err}, "v1")
	ctl.handleReqWorkConn(&msg.ReqWorkConn{})
}

// Return a pooled socket after NewWorkConn. The caller controls assignment.
func pooledWork(t *testing.T, ctl *Control) net.Conn {
	t.Helper()
	work, peer := net.Pipe()
	t.Cleanup(func() { peer.Close() })
	ctl.sessionCtx.Connector = newMessageConnector(&testConnector{conn: work}, "v1")
	go ctl.handleReqWorkConn(&msg.ReqWorkConn{})
	require.NoError(t, msg.NewV1ReadWriter(peer).ReadMsgInto(&msg.NewWorkConn{}))
	synctest.Wait()
	return peer
}

func registerWorkProxy(t *testing.T, ctl *Control) <-chan net.Conn {
	t.Helper()
	delivered := make(chan net.Conn, 1)
	ctl.SetInWorkConnCallback(func(_ *v1.ProxyBaseConfig, c net.Conn, _ *msg.StartWorkConn) bool {
		delivered <- c
		return false
	})
	cfg := &v1.HTTPProxyConfig{ProxyBaseConfig: v1.ProxyBaseConfig{Name: "slot", Type: "http"}}
	ctl.pm.UpdateAll([]v1.ProxyConfigurer{cfg})
	synctest.Wait()
	require.NoError(t, ctl.pm.StartProxy("slot", "", ""))
	return delivered
}

func TestWorkHealthWindowAndGeneration(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctl := workTestControl(t, nil) // no diagnostic observer
		svr := &Service{ctl: ctl}
		health := func() DataPlaneHealth {
			_, _, h := svr.ProxyHealth("slot")
			return h
		}
		require.Equal(t, DataPlaneHealth{Status: "unknown"}, health())
		time.Sleep(24 * time.Hour)
		require.Equal(t, DataPlaneHealth{Status: "unknown"}, health())
		failedWork(ctl, syscall.ECONNREFUSED)
		require.Equal(t, DataPlaneHealth{Status: "unknown", ConsecutiveWorkFailures: 1}, health())
		time.Sleep(20 * time.Second)
		failedWork(ctl, syscall.ECONNRESET)
		time.Sleep(11 * time.Second)
		failedWork(ctl, context.DeadlineExceeded)
		require.Equal(t, DataPlaneHealth{Status: "unknown", ConsecutiveWorkFailures: 2}, health())
		time.Sleep(19 * time.Second)
		failedWork(ctl, syscall.ECONNREFUSED)
		require.Equal(t, DataPlaneHealth{Status: "degraded", ConsecutiveWorkFailures: 3}, health())
		time.Sleep(time.Hour)
		ctl.handlePong(&msg.Pong{})
		require.True(t, ctl.healthy())
		require.Equal(t, "degraded", health().Status)
		svr.ctl = workTestControl(t, nil)
		failedWork(ctl, syscall.ECONNRESET)
		ctl.Close()
		require.Equal(t, DataPlaneHealth{Status: "unknown"}, health())
		svr.ctl = ctl
		require.Equal(t, DataPlaneHealth{Status: "unknown"}, health())
		svr.ctl = nil
		require.Equal(t, DataPlaneHealth{Status: "unknown"}, health())
	})
}

func TestWorkHealthStagesAndHandoff(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var mu sync.Mutex
		var stages []string
		var transitions []TunnelEvent
		ctl := workTestControl(t, func(e TunnelEvent) {
			mu.Lock()
			defer mu.Unlock()
			switch e.Event {
			case "work_failed":
				stages = append(stages, e.Stage)
			case "data_plane_degraded", "data_plane_recovered":
				transitions = append(transitions, e)
			}
		})
		var rejected int
		ctl.sessionCtx.ProtocolError = func(op, code string) {
			if op == "NewWorkConn" && code == "penguin_remote:grant_superseded:stop" {
				rejected++
			}
		}
		// A burst of idle retirements and explicit denials are neutral.
		var idle []net.Conn
		for range 3 {
			idle = append(idle, pooledWork(t, ctl))
		}
		time.Sleep(61 * time.Second)
		for _, c := range idle {
			c.Close()
		}
		synctest.Wait()
		for range 3 {
			peer := pooledWork(t, ctl)
			require.NoError(t, msg.NewV1ReadWriter(peer).WriteMsg(&msg.StartWorkConn{Error: "penguin_remote:grant_superseded:stop"}))
			synctest.Wait()
		}
		require.Equal(t, 3, rejected)
		failedWork(ctl, &stageError{"tls", context.Canceled})
		failedWork(ctl, &stageError{"config", io.EOF})
		require.Equal(t, DataPlaneHealth{Status: "unknown"}, ctl.workHealth.snapshot())

		for _, stage := range []string{"dial", "proxy_dial", "proxy", "proxy_tls", "tls"} {
			failedWork(ctl, &stageError{stage, context.DeadlineExceeded})
		}
		a, b := net.Pipe()
		defer b.Close()
		ctl.sessionCtx.Connector = newMessageConnector(&testConnector{conn: failureWriter{a}}, "v1")
		ctl.handleReqWorkConn(&msg.ReqWorkConn{})
		require.Equal(t, []string{"dial", "proxy_dial", "proxy", "proxy_tls", "tls", "write"}, stages[len(stages)-6:])
		require.Equal(t, DataPlaneHealth{Status: "degraded", ConsecutiveWorkFailures: 6}, ctl.workHealth.snapshot())
		synctest.Wait()
		require.Len(t, transitions, 1)
		require.Equal(t, "data_plane_degraded", transitions[0].Event)
		require.Equal(t, "proxy", transitions[0].Stage)
		require.Equal(t, "timeout", transitions[0].Reason)
		require.Equal(t, 3, transitions[0].WorkFailures)
		require.Equal(t, uint64(17), transitions[0].Attempt)
		require.NotZero(t, transitions[0].Work)

		peer := pooledWork(t, ctl)
		require.NoError(t, msg.NewV1ReadWriter(peer).WriteMsg(&msg.StartWorkConn{ProxyName: "missing"}))
		synctest.Wait()
		require.Equal(t, "degraded", ctl.workHealth.snapshot().Status)

		delivered := registerWorkProxy(t, ctl)
		peer = pooledWork(t, ctl)
		time.Sleep(time.Minute)
		ctl.handlePong(&msg.Pong{})
		require.Equal(t, "degraded", ctl.workHealth.snapshot().Status)
		require.NoError(t, msg.NewV1ReadWriter(peer).WriteMsg(&msg.StartWorkConn{ProxyName: "slot"}))
		stream := <-delivered
		stream.Close()
		synctest.Wait()
		require.Equal(t, DataPlaneHealth{Status: "healthy"}, ctl.workHealth.snapshot())
		require.Len(t, transitions, 2)
		require.Equal(t, "data_plane_recovered", transitions[1].Event)
		require.Equal(t, 6, transitions[1].WorkFailures)
		require.Equal(t, time.Minute, transitions[1].Duration)
		require.Greater(t, transitions[1].Work, transitions[0].Work)
	})
}

type delayedDial struct {
	release chan struct{}
}

func (d delayedDial) Connect() (*msg.Conn, error) {
	<-d.release
	return nil, syscall.ECONNRESET
}
func (delayedDial) Close() error { return nil }

func TestLateWorkFailures(t *testing.T) {
	for _, result := range []string{"handoff", "older_pool_handoff", "cancel", "close"} {
		t.Run(result, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctl := workTestControl(t, nil)
				var peer net.Conn
				if result == "older_pool_handoff" {
					peer = pooledWork(t, ctl)
				}
				release := make(chan struct{})
				ctl.sessionCtx.Connector = delayedDial{release}
				for range 4 {
					go ctl.handleReqWorkConn(&msg.ReqWorkConn{})
				}
				synctest.Wait()
				want := "unknown"
				switch result {
				case "handoff", "older_pool_handoff":
					delivered := registerWorkProxy(t, ctl)
					if peer == nil {
						peer = pooledWork(t, ctl)
					}
					require.NoError(t, msg.NewV1ReadWriter(peer).WriteMsg(&msg.StartWorkConn{ProxyName: "slot"}))
					stream := <-delivered
					defer stream.Close()
					synctest.Wait()
					want = "healthy"
				case "cancel":
					ctl.cancel()
				case "close":
					ctl.Close()
				}
				close(release)
				synctest.Wait()
				require.Equal(t, DataPlaneHealth{Status: want}, ctl.workHealth.snapshot())
				if want == "healthy" {
					for range 3 {
						failedWork(ctl, syscall.ECONNRESET)
					}
					require.Equal(t, DataPlaneHealth{Status: "degraded", ConsecutiveWorkFailures: 3}, ctl.workHealth.snapshot())
				}
			})
		})
	}
}

func TestWorkTransitionOrder(t *testing.T) {
	for _, stall := range []string{"work_failed", "data_plane_degraded"} {
		t.Run(stall, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				paused, release := make(chan struct{}), make(chan struct{})
				var ctl *Control
				var mu sync.Mutex
				var events []string
				var armed bool
				ctl = workTestControl(t, func(e TunnelEvent) {
					if e.Event == stall && armed {
						close(paused)
						<-release
					}
					if e.Event == "data_plane_degraded" || e.Event == "data_plane_recovered" {
						_ = ctl.workHealth.snapshot() // observers can re-enter the status path
						mu.Lock()
						events = append(events, e.Event)
						mu.Unlock()
					}
				})
				delivered := registerWorkProxy(t, ctl)
				for range 2 {
					failedWork(ctl, syscall.ECONNRESET)
				}
				armed = true
				go failedWork(ctl, syscall.ECONNRESET)
				<-paused
				peer := pooledWork(t, ctl)
				require.NoError(t, msg.NewV1ReadWriter(peer).WriteMsg(&msg.StartWorkConn{ProxyName: "slot"}))
				stream := <-delivered
				defer stream.Close()
				synctest.Wait()
				h := ctl.workHealth.snapshot()
				close(release)
				synctest.Wait()
				require.Equal(t, DataPlaneHealth{Status: "healthy"}, h)
				require.Equal(t, []string{"data_plane_degraded", "data_plane_recovered"}, events)
			})
		})
	}
}

func TestWorkTransitionBackpressure(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		paused, release := make(chan struct{}), make(chan struct{})
		var h workHealth
		var received []uint64
		trace := &attemptTrace{observe: func(e TunnelEvent) {
			if e.Transition == 1 {
				close(paused)
				<-release
			}
			received = append(received, e.Transition)
		}}
		publish := func() {
			h.mu.Lock()
			h.enqueueLocked(trace, TunnelEvent{})
			h.mu.Unlock()
		}
		publish()
		<-paused
		for range maxPendingTransitions + 1 {
			publish()
		}
		close(release)
		synctest.Wait()
		require.Len(t, received, maxPendingTransitions+1)
		require.Equal(t, uint64(1), received[0])
		for i, seq := range received[1:] {
			require.Equal(t, uint64(i+3), seq)
		}
		require.Nil(t, h.pending)
	})
}

func TestSOCKSWorkFailureStage(t *testing.T) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	require.NoError(t, err)
	defer l.Close()
	address := l.Addr().String()
	greeting := make(chan [3]byte, 1)
	go func() {
		c, err := l.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		var b [3]byte
		c.SetDeadline(time.Now().Add(3 * time.Second))
		_, _ = io.ReadFull(c, b[:])
		greeting <- b
		_, _ = c.Write([]byte{5, 255})
	}()
	cfg := &v1.ClientCommonConfig{ServerAddr: "fixture.invalid", ServerPort: 443}
	cfg.Transport.DialServerTimeout = 3
	d := &defaultConnectorImpl{ctx: t.Context(), cfg: cfg}
	_, err = d.dialTCP(nil, "socks5", address, nil)
	require.Error(t, err)
	select {
	case got := <-greeting:
		require.Equal(t, [3]byte{5, 1, 0}, got)
	case <-time.After(time.Second):
		t.Fatal("missing SOCKS greeting")
	}
	require.Equal(t, "proxy", failureStage(err, ""))
	require.NoError(t, l.Close())
	_, err = d.dialTCP(nil, "socks5", address, nil)
	require.Error(t, err)
	require.Equal(t, "proxy_dial", failureStage(err, ""))
}
