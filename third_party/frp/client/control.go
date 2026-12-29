// Modified by Penguin Remote contributors in 2026. See REMOTE_CHANGES.md.
// Copyright 2026 Prism Shadow and Penguin Remote contributors
// SPDX-License-Identifier: Apache-2.0

// Copyright 2017 fatedier, fatedier@gmail.com
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package client

import (
	"context"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/fatedier/frp/client/proxy"
	"github.com/fatedier/frp/client/visitor"
	"github.com/fatedier/frp/pkg/auth"
	v1 "github.com/fatedier/frp/pkg/config/v1"
	"github.com/fatedier/frp/pkg/msg"
	"github.com/fatedier/frp/pkg/naming"
	"github.com/fatedier/frp/pkg/transport"
	"github.com/fatedier/frp/pkg/util/diagnostics"
	"github.com/fatedier/frp/pkg/util/wait"
	"github.com/fatedier/frp/pkg/util/xlog"
	"github.com/fatedier/frp/pkg/vnet"
)

type SessionContext struct {
	ProtocolError func(string, string)
	// The client common configuration.
	Common *v1.ClientCommonConfig

	// Unique ID obtained from frps.
	// It should be attached to the login message when reconnecting.
	RunID string
	// Underlying control connection. Once conn is closed, the msgDispatcher and the entire Control will exit.
	Conn *msg.Conn
	// Auth runtime used for login, heartbeats, and encryption.
	Auth *auth.ClientAuth
	// Connector is used to create message connections to frps.
	Connector MessageConnector
	// Virtual net controller
	VnetController *vnet.Controller
	// UDPPacketCodec is immutable for the lifetime of this negotiated session.
	UDPPacketCodec string
}

type Control struct {
	// service context
	ctx context.Context
	xl  *xlog.Logger

	// session context
	sessionCtx *SessionContext

	// manage all proxies
	pm *proxy.Manager

	// manage all visitors
	vm *visitor.Manager

	doneCh           chan struct{}
	cancel           context.CancelFunc
	workLifetime     context.Context
	closing          atomic.Bool
	closeOnce        sync.Once
	pending          sync.WaitGroup
	trace            *attemptTrace
	registeredAt     atomic.Pointer[time.Time]
	registrationSent atomic.Pointer[time.Time]
	everRegistered   *atomic.Bool
	gotPong          atomic.Bool
	lastScheduled    atomic.Pointer[time.Time]
	lastWritten      atomic.Pointer[time.Time]
	started          time.Time
	ready            bool
	closedAt         time.Time

	// of time.Time, last time got the Pong message
	lastPong atomic.Value

	// The role of msgTransporter is similar to HTTP2.
	// It allows multiple messages to be sent simultaneously on the same control connection.
	// The server's response messages will be dispatched to the corresponding waiting goroutines based on the laneKey and message type.
	msgTransporter transport.MessageTransporter

	// msgDispatcher is a wrapper for control connection.
	// It provides a channel for sending messages, and you can register handlers to process messages based on their respective types.
	msgDispatcher *msg.Dispatcher
}

func NewControl(ctx context.Context, sessionCtx *SessionContext) (*Control, error) {
	// new xlog instance
	ctl := &Control{
		ctx:        ctx,
		trace:      traceFrom(ctx),
		started:    time.Now(),
		xl:         xlog.FromContextSafe(ctx),
		sessionCtx: sessionCtx,
		doneCh:     make(chan struct{}),
	}
	ctl.lastPong.Store(time.Now())

	ctl.msgDispatcher = msg.NewDispatcher(&diagnosticControlReadWriter{ReadWriter: sessionCtx.Conn, xl: ctl.xl, ctl: ctl})
	ctl.registerMsgHandlers()
	ctl.msgTransporter = transport.NewMessageTransporter(ctl.msgDispatcher)

	ctl.pm = proxy.NewManager(
		ctl.ctx,
		sessionCtx.Common,
		sessionCtx.Auth.EncryptionKey(),
		ctl.msgTransporter,
		sessionCtx.VnetController,
		sessionCtx.UDPPacketCodec,
	)
	ctl.vm = visitor.NewManager(ctl.ctx, sessionCtx.RunID, sessionCtx.Common,
		ctl.connectServer, ctl.msgTransporter, sessionCtx.VnetController, sessionCtx.UDPPacketCodec)
	return ctl, nil
}

func (ctl *Control) Run(proxyCfgs []v1.ProxyConfigurer, visitorCfgs []v1.VisitorConfigurer) {
	// start all proxies
	ctl.pm.UpdateAll(proxyCfgs)

	// start all visitors
	ctl.vm.UpdateAll(visitorCfgs)
	go ctl.worker()
}

func (ctl *Control) SetInWorkConnCallback(cb func(*v1.ProxyBaseConfig, net.Conn, *msg.StartWorkConn) bool) {
	ctl.pm.SetInWorkConnCallback(cb)
}

func (ctl *Control) handleReqWorkConn(_ msg.Message) {
	started := time.Now()
	var trace *attemptTrace
	if ctl.trace != nil {
		t := *ctl.trace
		t.work = workSequence.Add(1)
		trace = &t
	}
	trace.emit("work_requested", "", nil, 0)
	trace.emit("work_dial_started", "", nil, 0)
	var workConn *msg.Conn
	var err error
	if connector, ok := ctl.sessionCtx.Connector.(*messageConnector); ok {
		workConn, err = connector.connectWork(trace)
	} else {
		workConn, err = ctl.connectServer()
	}
	if err != nil {
		if ctl.ctx.Err() == nil {
			trace.emit("work_failed", failureStage(err, "dial"), err, time.Since(started))
		}
		return
	}
	tracked := &trackedWorkConn{Conn: workConn.Conn, trace: trace, started: started}
	workConn.Conn = tracked
	closeSocket := func() { _ = tracked.Conn.Close() }
	tracked.stop = context.AfterFunc(ctl.ctx, closeSocket)
	fail := func(stage string, err error) {
		if ctl.ctx.Err() == nil {
			trace.emit("work_failed", stage, err, time.Since(started))
		}
		workConn.Close()
	}
	if err = workConn.SetDeadline(time.Now().Add(10 * time.Second)); err != nil {
		fail("deadline", err)
		return
	}
	if ctl.ctx.Err() != nil {
		fail("dial", ctl.ctx.Err())
		return
	}
	m := &msg.NewWorkConn{RunID: ctl.sessionCtx.RunID}
	if err = ctl.sessionCtx.Auth.Setter.SetNewWorkConn(m); err != nil {
		fail("auth", err)
		return
	}
	if err = workConn.WriteMsg(m); err != nil {
		fail("write", err)
		return
	}
	// A pooled work socket may legitimately sit idle until the next request.
	// Only its setup/write is timed. Session cancellation still interrupts Read.
	if err = workConn.SetDeadline(time.Time{}); err != nil {
		fail("deadline", err)
		return
	}
	if ctl.ctx.Err() != nil {
		fail("start", ctl.ctx.Err())
		return
	}
	trace.emit("work_ready", "", nil, time.Since(started))
	var startMsg msg.StartWorkConn
	if err = workConn.ReadMsgInto(&startMsg); err != nil {
		fail("start", err)
		return
	}
	if ctl.ctx.Err() != nil {
		fail("start", ctl.ctx.Err())
		return
	}
	if startMsg.Error != "" {
		if ctl.sessionCtx.ProtocolError != nil {
			ctl.sessionCtx.ProtocolError("NewWorkConn", startMsg.Error)
		}
		fail("rejected", nil)
		return
	}
	// Until StartWorkConn this is a pool entry owned by the control.
	// Once assigned, a separate TCP stream can outlive a control reconnect.
	// Keep it bound to the access intent so stop and revocation still close it.
	if ctl.workLifetime != nil {
		if !tracked.stop() || ctl.ctx.Err() != nil {
			workConn.Close()
			return
		}
		tracked.stop = context.AfterFunc(ctl.workLifetime, closeSocket)
		if ctl.workLifetime.Err() != nil {
			workConn.Close()
			return
		}
	}
	trace.emit("work_established", "", nil, time.Since(started))
	startMsg.ProxyName = naming.StripUserPrefix(ctl.sessionCtx.Common.User, startMsg.ProxyName)
	ctl.pm.HandleWorkConn(startMsg.ProxyName, workConn, &startMsg)
}

type trackedWorkConn struct {
	net.Conn
	trace   *attemptTrace
	started time.Time
	stop    func() bool
	once    sync.Once
}

func (c *trackedWorkConn) Close() error {
	c.once.Do(func() { c.stop(); c.trace.emit("work_closed", "", nil, time.Since(c.started)) })
	return c.Conn.Close()
}

func (ctl *Control) handleNewProxyResp(m msg.Message) {
	xl := ctl.xl
	inMsg := m.(*msg.NewProxyResp)
	if inMsg.Error != "" && ctl.sessionCtx.ProtocolError != nil {
		ctl.sessionCtx.ProtocolError("NewProxy", inMsg.Error)
	}
	// Server will return NewProxyResp message to each NewProxy message.
	// Start a new proxy handler if no error got
	proxyName := naming.StripUserPrefix(ctl.sessionCtx.Common.User, inMsg.ProxyName)
	err := ctl.pm.StartProxy(proxyName, inMsg.RemoteAddr, inMsg.Error)
	sent := ctl.registrationSent.Swap(nil)
	elapsed := time.Since(ctl.started)
	if sent != nil {
		elapsed = time.Since(*sent)
	}
	if err != nil {
		ctl.trace.emit("proxy_failed", "registration", err, elapsed)
		xl.Warnf("[%s] start error: %v", proxyName, err)
	} else {
		now := time.Now()
		if ctl.registeredAt.CompareAndSwap(nil, &now) {

			ctl.trace.emit("proxy_registered", "registration", nil, elapsed)
			ctl.markReady()
		}
		xl.Infof("[%s] start proxy success", proxyName)
	}
}

func (ctl *Control) handleNatHoleResp(m msg.Message) {
	xl := ctl.xl
	inMsg := m.(*msg.NatHoleResp)

	// Dispatch the NatHoleResp message to the related proxy.
	ok := ctl.msgTransporter.DispatchWithType(inMsg, msg.TypeNameNatHoleResp, inMsg.TransactionID)
	if !ok {
		xl.Tracef("dispatch NatHoleResp message to related proxy error")
	}
}

func (ctl *Control) handlePong(m msg.Message) {
	xl := ctl.xl
	inMsg := m.(*msg.Pong)

	if inMsg.Error != "" {
		if ctl.sessionCtx.ProtocolError != nil {
			ctl.sessionCtx.ProtocolError("Ping", inMsg.Error)
		}
		ctl.trace.emit("heartbeat_rejected", "rejected", nil, 0)
		xl.Errorf("pong message contains error: %s", inMsg.Error)
		ctl.closeSession()
		return
	}
	ctl.lastPong.Store(time.Now())
	ctl.gotPong.Store(true)
	ctl.trace.emit("heartbeat_pong_received", "", nil, 0)
	ctl.markReady()
	xl.Debugf("receive heartbeat from server")
}

// closeSession closes the control connection.
func (ctl *Control) closeSession() {
	ctl.closeOnce.Do(func() {
		ctl.closedAt = time.Now()
		side := "transport"
		if ctl.closing.Swap(true) || ctl.ctx.Err() != nil {
			side = "local"
		}
		if ctl.trace != nil && ctl.trace.observe != nil {
			event := TunnelEvent{Event: "control_closed", Stage: side, Attempt: ctl.trace.id, Duration: time.Since(ctl.started)}
			if ctl.gotPong.Load() {
				age := time.Since(ctl.lastPong.Load().(time.Time))
				event.PongAge = &age
			}
			event.ScheduledAge = ageSince(ctl.lastScheduled.Load())
			event.WrittenAge = ageSince(ctl.lastWritten.Load())
			ctl.trace.observe(event)
		}
		if ctl.cancel != nil {
			ctl.cancel()
		}
		ctl.sessionCtx.Conn.Close()
		if ctl.sessionCtx.Connector != nil {
			ctl.sessionCtx.Connector.Close()
		}
	})
}

// Responses are serialized by the dispatcher. A registration alone
// cannot establish that a bidirectional heartbeat has succeeded.
func (ctl *Control) markReady() {
	if ctl.ready || ctl.registeredAt.Load() == nil || !ctl.healthy() {
		return
	}
	ctl.ready = true
	if ctl.everRegistered != nil {
		ctl.everRegistered.Store(true)
	}
	if ctl.trace != nil && !ctl.trace.outage.IsZero() {
		ctl.trace.emit("recovery_completed", "", nil, time.Since(ctl.trace.outage))
	}
}

func (ctl *Control) heartbeatExpired() bool {
	t := ctl.sessionCtx.Common.Transport
	return t.HeartbeatInterval > 0 && t.HeartbeatTimeout > 0 && time.Since(ctl.lastPong.Load().(time.Time)) >= time.Duration(t.HeartbeatTimeout)*time.Second
}

func (ctl *Control) healthy() bool {
	return !ctl.closing.Load() && ctl.ctx.Err() == nil && !ctl.heartbeatExpired() && (ctl.gotPong.Load() || ctl.sessionCtx.Common.Transport.HeartbeatInterval <= 0)
}

func (ctl *Control) Close() error {
	return ctl.GracefulClose(0)
}

func (ctl *Control) GracefulClose(d time.Duration) error {
	ctl.closing.Store(true)
	diagnostics.For("frpc").Record(diagnostics.Event{Event: "client_control_close_requested", Reason: "local_close"})
	ctl.pm.Close()
	ctl.vm.Close()

	if d > 0 {
		select {
		case <-time.After(d):
		case <-ctl.Done():
		}
	}

	ctl.closeSession()
	return nil
}

// Done returns a channel that will be closed after all resources are released
func (ctl *Control) Done() <-chan struct{} {
	return ctl.doneCh
}

// connectServer return a new connection to frps
func (ctl *Control) connectServer() (*msg.Conn, error) {
	return ctl.sessionCtx.Connector.Connect()
}

func (ctl *Control) registerMsgHandlers() {
	ctl.msgDispatcher.RegisterHandler(&msg.ReqWorkConn{}, func(m msg.Message) { ctl.pending.Go(func() { ctl.handleReqWorkConn(m) }) })
	ctl.msgDispatcher.RegisterHandler(&msg.NewProxyResp{}, ctl.handleNewProxyResp)
	ctl.msgDispatcher.RegisterHandler(&msg.NatHoleResp{}, ctl.handleNatHoleResp)
	ctl.msgDispatcher.RegisterHandler(&msg.Pong{}, ctl.handlePong)
}

// heartbeatWorker sends heartbeat to server and check heartbeat timeout.
func (ctl *Control) heartbeatWorker() {
	xl := ctl.xl

	if ctl.sessionCtx.Common.Transport.HeartbeatInterval > 0 {
		// Send heartbeat to server.
		sendHeartBeat := func() (bool, error) {
			now := time.Now()
			ctl.lastScheduled.Store(&now)
			ctl.trace.emit("heartbeat_scheduled", "", nil, 0)
			xl.Debugf("send heartbeat to server")
			pingMsg := &msg.Ping{}
			if err := ctl.sessionCtx.Auth.Setter.SetPing(pingMsg); err != nil {
				ctl.trace.emit("heartbeat_auth_failed", "auth", err, 0)
				xl.Warnf("error during ping authentication: %v, skip sending ping message", err)
				return false, err
			}
			if err := ctl.msgDispatcher.Send(pingMsg); err != nil {
				return true, err
			}
			return false, nil
		}

		go wait.BackoffUntil(sendHeartBeat,
			wait.NewFastBackoffManager(wait.FastBackoffOptions{
				Duration:           time.Duration(ctl.sessionCtx.Common.Transport.HeartbeatInterval) * time.Second,
				InitDurationIfFail: time.Second,
				Factor:             2.0,
				Jitter:             0.1,
				MaxDuration:        time.Duration(ctl.sessionCtx.Common.Transport.HeartbeatInterval) * time.Second,
			}),
			true, ctl.doneCh,
		)
	}

	// Check heartbeat timeout.
	if ctl.sessionCtx.Common.Transport.HeartbeatInterval > 0 && ctl.sessionCtx.Common.Transport.HeartbeatTimeout > 0 {
		go wait.Until(func() {
			if ctl.closing.Load() || ctl.ctx.Err() != nil {
				return
			}
			if sent := ctl.registrationSent.Load(); sent != nil && time.Since(*sent) >= 10*time.Second && ctl.registrationSent.CompareAndSwap(sent, nil) {
				ctl.closing.Store(true)
				ctl.trace.emit("proxy_failed", "registration", context.DeadlineExceeded, time.Since(*sent))
				ctl.closeSession()
				return
			}
			if ctl.heartbeatExpired() {
				ctl.closing.Store(true)
				ctl.trace.emit("application_heartbeat_timeout", "", context.DeadlineExceeded, time.Since(ctl.lastPong.Load().(time.Time)))
				xl.Warnf("heartbeat timeout")
				ctl.closeSession()
				return
			}
		}, time.Second, ctl.doneCh)
	}
}

func (ctl *Control) worker() {
	xl := ctl.xl
	ctl.msgDispatcher.Run()
	ctl.heartbeatWorker()

	<-ctl.msgDispatcher.Done()
	xl.Debugf("control message dispatcher exited")
	ctl.closeSession()

	ctl.pm.Close()
	ctl.vm.Close()
	ctl.pending.Wait()
	close(ctl.doneCh)
}

func (ctl *Control) UpdateAllConfigurer(proxyCfgs []v1.ProxyConfigurer, visitorCfgs []v1.VisitorConfigurer) error {
	ctl.vm.UpdateAll(visitorCfgs)
	ctl.pm.UpdateAll(proxyCfgs)
	return nil
}
