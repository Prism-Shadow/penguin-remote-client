// Added by Penguin Remote contributors in 2026. See REMOTE_CHANGES.md.
// Copyright 2026 Prism Shadow and Penguin Remote contributors
// SPDX-License-Identifier: Apache-2.0

package client

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fatedier/frp/pkg/config/source"
	v1 "github.com/fatedier/frp/pkg/config/v1"
	"github.com/fatedier/frp/pkg/msg"
	"github.com/stretchr/testify/require"
)

func TestRetryWindows(t *testing.T) {
	for i, base := range []time.Duration{1, 2, 4, 8, 8, 8, 8} {
		for range 100 {
			d := retryDelay(i+1, false)
			if d < base*time.Second || d >= base*time.Second*3/2 {
				t.Fatal(d)
			}
		}
	}
	require.Equal(t, 7, resetAfterStable(7, 59*time.Second))
	require.Zero(t, resetAfterStable(7, time.Minute))
	d := retryDelay(1, true)
	require.GreaterOrEqual(t, d, 200*time.Millisecond)
	require.Less(t, d, 600*time.Millisecond)
}

func TestLoginDeadlineAndCancellation(t *testing.T) {
	for _, mode := range []string{"login_read", "login_write", "cancel"} {
		t.Run(mode, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, b := net.Pipe()
				defer b.Close()
				conn := &trackingConn{Conn: a}
				connector := &testConnector{conn: conn}
				dialer := newTestControlSessionDialer(t, "v1", connector, nil)
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				dialer.ctx = ctx
				if mode != "login_write" {
					go func() { _ = msg.NewV1ReadWriter(b).ReadMsgInto(&msg.Login{}) }()
				}
				if mode == "cancel" {
					time.AfterFunc(time.Second, cancel)
				}
				start := time.Now()
				_, err := dialer.Dial("")
				require.Error(t, err)
				if mode == "cancel" {
					require.Equal(t, time.Second, time.Since(start))
				} else {
					require.Equal(t, 10*time.Second, time.Since(start))
					require.Equal(t, mode, failureStage(err, ""))
				}
				require.True(t, conn.closed.Load() && connector.closed.Load())
			})
		})
	}
}

func TestStalledTransport(t *testing.T) {
	for _, stage := range []string{"tls", "proxy", "cancel"} {
		t.Run(stage, func(t *testing.T) {
			listener, err := net.Listen("tcp", "127.0.0.1:0")
			require.NoError(t, err)
			defer listener.Close()
			done := make(chan error, 1)
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			go func() {
				conn, err := listener.Accept()
				if err != nil {
					done <- err
					return
				}
				defer conn.Close()
				conn.SetReadDeadline(time.Now().Add(3 * time.Second))
				if stage == "cancel" {
					cancel()
				}
				_, err = io.Copy(io.Discard, conn)
				done <- err
			}()
			cfg := &v1.ClientCommonConfig{ServerAddr: "127.0.0.1", ServerPort: listener.Addr().(*net.TCPAddr).Port}
			cfg.Transport.DialServerTimeout = 1
			kind := ""
			if stage == "proxy" {
				kind = "http"
			}
			start := time.Now()
			_, err = (&defaultConnectorImpl{ctx: ctx, cfg: cfg}).dialTCP(&tls.Config{ServerName: "localhost"}, kind, listener.Addr().String(), nil)
			require.Error(t, err)
			if stage == "cancel" {
				require.Less(t, time.Since(start), time.Second)
			} else {
				require.Equal(t, stage, failureStage(err, ""))
				require.Less(t, time.Since(start), 2*time.Second)
			}
			var ne net.Error
			if errors.As(<-done, &ne) && ne.Timeout() {
				t.Fatal("dial leaked socket")
			}
		})
	}
}

type failureWriter struct{ net.Conn }

func (failureWriter) Write([]byte) (int, error) { return 0, io.ErrClosedPipe }

func TestControlRecovery(t *testing.T) {
	for _, mode := range []string{"pong", "blocked_write", "failed_write", "registration", "peer_close", "work"} {
		t.Run(mode, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, b := net.Pipe()
				defer b.Close()
				if mode == "failed_write" {
					a = failureWriter{a}
				}
				d := newTestControlSessionDialer(t, "v1", nil, nil)
				d.common.Transport.HeartbeatInterval = 10
				d.common.Transport.HeartbeatTimeout = 30
				var mu sync.Mutex
				events := map[string]int{}
				trace := &attemptTrace{id: 1, observe: func(e TunnelEvent) { mu.Lock(); defer mu.Unlock(); events[e.Event]++ }}
				ctx, cancel := context.WithCancel(context.WithValue(t.Context(), traceKey{}, trace))
				defer cancel()
				ctl, err := NewControl(ctx, &SessionContext{Common: d.common, Auth: d.auth, Conn: msg.NewConn(a, msg.NewV1ReadWriter(a)), Connector: &gracefulCloseTestConnector{conn: b}})
				require.NoError(t, err)
				ctl.cancel = cancel
				start := time.Now()
				ctl.Run(nil, nil)
				require.False(t, ctl.healthy())
				rw := msg.NewV1ReadWriter(b)
				if mode == "registration" {
					require.NoError(t, ctl.msgDispatcher.Send(&msg.NewProxy{}))
				}
				if mode == "peer_close" {
					b.Close()
				}
				if mode == "work" || mode == "pong" {
					for range 4 {
						require.NoError(t, rw.ReadMsgInto(&msg.Ping{}))
						require.NoError(t, rw.WriteMsg(&msg.Pong{}))
						synctest.Wait()
						require.True(t, ctl.healthy())
					}
					if mode == "work" {
						require.NoError(t, rw.WriteMsg(&msg.ReqWorkConn{}))
						synctest.Wait()
						require.True(t, ctl.healthy())
						b.Close()
					}
				}
				if mode == "pong" || mode == "registration" {
					go func() {
						for {
							if _, err := rw.ReadMsg(); err != nil {
								return
							}
						}
					}()
				}
				select {
				case <-ctl.Done():
				case <-time.After(70 * time.Second):
					t.Fatal("control stuck")
				}
				synctest.Wait()
				require.False(t, ctl.healthy())
				mu.Lock()
				defer mu.Unlock()
				require.Equal(t, 1, events["control_closed"])
				switch mode {
				case "pong":
					for _, e := range []string{"heartbeat_scheduled", "heartbeat_write_started", "heartbeat_write_completed", "heartbeat_pong_received"} {
						require.GreaterOrEqual(t, events[e], 4)
					}
					require.Equal(t, 1, events["application_heartbeat_timeout"])
					require.Equal(t, 60*time.Second, time.Since(start))
				case "blocked_write", "failed_write":
					require.Equal(t, 1, events["control_write_failed"])
					require.LessOrEqual(t, time.Since(start), 5*time.Second)
				case "registration":
					require.Equal(t, 1, events["proxy_failed"])
					require.Equal(t, 10*time.Second, time.Since(start))
				case "work":
					require.Equal(t, 1, events["work_failed"])
				case "peer_close":
					require.Equal(t, 1, events["control_read_failed"])
				}
			})
		})
	}
}

// Retry time is virtual, including a sustained outage and cancellation
// while a delayed retry is pending.
func TestFailedLoginsUseOneCancelableBackoff(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		failExit := false
		var attempts []time.Time
		var scheduled []time.Duration
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		svr, err := NewService(ServiceOptions{
			Common:                 &v1.ClientCommonConfig{LoginFailExit: &failExit},
			ConfigSourceAggregator: source.NewAggregator(source.NewConfigSource()),
			ConnectorCreator: func(context.Context, *v1.ClientCommonConfig) Connector {
				attempts = append(attempts, time.Now())
				return &failingConnector{err: io.EOF}
			},
			Observe: func(e TunnelEvent) {
				if e.Event != "retry_scheduled" {
					return
				}
				scheduled = append(scheduled, e.Duration)
				if len(scheduled) == 20 {
					time.AfterFunc(time.Millisecond, cancel)
				}
			},
		})
		require.NoError(t, err)
		require.ErrorIs(t, svr.Run(ctx), context.Canceled)
		time.Sleep(time.Minute)
		require.Len(t, attempts, 20)
		for i := 1; i < len(attempts); i++ {
			require.Equal(t, scheduled[i-1], attempts[i].Sub(attempts[i-1]))
			require.Less(t, scheduled[i-1], 12*time.Second)
		}
	})
}

func TestLateControlCloseCannotClearReplacement(t *testing.T) {
	old := newGracefulCloseTestService().ctl
	current := newGracefulCloseTestService().ctl
	defer current.Close()
	svr := &Service{ctl: current}
	old.closeSession()
	old.Close()
	require.Same(t, current, svr.ctl)
	require.True(t, current.healthy())
	require.False(t, old.healthy())
}

// A pooled work socket belongs to the control until the server assigns
// it. After assignment only cancellation of the service may cut the stream.
func TestWorkConnectionOwnership(t *testing.T) {
	for _, assigned := range []bool{false, true} {
		name := "pooled"
		if assigned {
			name = "assigned"
		}
		t.Run(name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				service, stop := context.WithCancel(t.Context())
				defer stop()
				session, disconnect := context.WithCancel(service)
				defer disconnect()
				a, b := net.Pipe()
				defer b.Close()
				work, peer := net.Pipe()
				defer peer.Close()
				d := newTestControlSessionDialer(t, "v1", nil, nil)
				ctl, err := NewControl(session, &SessionContext{
					Common: d.common, Auth: d.auth, Conn: msg.NewConn(a, msg.NewV1ReadWriter(a)),
					Connector: newMessageConnector(&testConnector{conn: work}, "v1"),
				})
				require.NoError(t, err)
				ctl.cancel = disconnect
				ctl.workLifetime = service
				delivered := make(chan net.Conn, 1)
				ctl.SetInWorkConnCallback(func(_ *v1.ProxyBaseConfig, c net.Conn, _ *msg.StartWorkConn) bool { delivered <- c; return false })
				cfg := &v1.HTTPProxyConfig{ProxyBaseConfig: v1.ProxyBaseConfig{Name: "slot", Type: "http"}}
				ctl.pm.UpdateAll([]v1.ProxyConfigurer{cfg})
				synctest.Wait()
				require.NoError(t, ctl.pm.StartProxy("slot", "", ""))
				go ctl.handleReqWorkConn(&msg.ReqWorkConn{})
				rw := msg.NewV1ReadWriter(peer)
				require.NoError(t, rw.ReadMsgInto(&msg.NewWorkConn{}))
				var stream net.Conn
				if assigned {
					require.NoError(t, rw.WriteMsg(&msg.StartWorkConn{ProxyName: "slot"}))
					stream = <-delivered
					defer stream.Close()
				}
				ctl.closeSession()
				ctl.pm.Close()
				ctl.vm.Close()
				synctest.Wait()
				if assigned {
					go func() { _, _ = stream.Write([]byte("ok")) }()
					data := make([]byte, 2)
					_, err = io.ReadFull(peer, data)
					require.NoError(t, err)
					require.Equal(t, "ok", string(data))
					stop()
					synctest.Wait()
				}
				_ = peer.SetReadDeadline(time.Now().Add(time.Second))
				_, err = peer.Read(make([]byte, 1))
				require.ErrorIs(t, err, io.EOF)
			})
		})
	}
}
