// Added by Penguin Remote contributors in 2026. See REMOTE_CHANGES.md.
// Copyright 2026 Prism Shadow and Penguin Remote contributors
// SPDX-License-Identifier: Apache-2.0

package client

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"time"

	libnet "github.com/fatedier/golib/net"
	"golang.org/x/net/proxy"

	netpkg "github.com/fatedier/frp/pkg/util/net"
)

// The SOCKS dialer combines two stages. Its forward dialer sees only the
// underlying TCP connection, before any SOCKS greeting or authentication.
type socksForwardDialer struct {
	*net.Dialer
	connectedAt time.Time
}

func (d *socksForwardDialer) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	conn, err := d.Dialer.DialContext(ctx, network, address)
	if err == nil {
		d.connectedAt = time.Now()
	}
	return conn, err
}

// One deadline covers resolution, TCP, proxy negotiation and explicit TLS.
// The connector retains the session context, never the temporary dial context.
func (c *defaultConnectorImpl) dialTCP(config *tls.Config, kind, addr string, auth *libnet.ProxyAuth) (_ net.Conn, result error) {
	ctx, cancel := context.WithTimeout(c.ctx, time.Duration(c.cfg.Transport.DialServerTimeout)*time.Second)
	defer cancel()
	// Closing a stalled raw socket can surface as net.ErrClosed. Preserve
	// the underlying timeout or cancellation for the diagnostic classifier.
	defer func() {
		if result != nil && ctx.Err() != nil {
			result = &stageError{failureStage(result, "dial"), ctx.Err()}
		}
	}()
	target := net.JoinHostPort(c.cfg.ServerAddr, strconv.Itoa(c.cfg.ServerPort))
	dialer := &net.Dialer{KeepAlive: time.Duration(c.cfg.Transport.DialServerKeepAlive) * time.Second}
	start := time.Now()
	trace := traceFrom(c.ctx)
	var raw net.Conn
	var err error
	if kind == "socks5" {
		var creds *proxy.Auth
		if auth != nil {
			creds = &proxy.Auth{User: auth.Username, Password: auth.Passwd}
		}
		forward := &socksForwardDialer{Dialer: dialer}
		d, e := proxy.SOCKS5("tcp", addr, creds, forward)
		if e != nil {
			return nil, &stageError{"proxy", e}
		}
		raw, err = d.(proxy.ContextDialer).DialContext(ctx, "tcp", target)
		if !forward.connectedAt.IsZero() {
			trace.emit("stage_completed", "dial", nil, forward.connectedAt.Sub(start))
			if err != nil {
				return nil, &stageError{"proxy", err}
			}
			trace.emit("stage_completed", "proxy", nil, time.Since(forward.connectedAt))
		}
	} else {
		if kind == "" {
			addr = target
		}
		raw, err = dialer.DialContext(ctx, "tcp", addr)
	}
	if err != nil {
		if kind != "" {
			return nil, &stageError{"proxy_dial", err}
		}
		return nil, &stageError{"dial", err}
	}
	if kind != "socks5" {
		trace.emit("stage_completed", "dial", nil, time.Since(start))
	}
	success := false
	stop := context.AfterFunc(ctx, func() { raw.Close() })
	defer func() {
		stop()
		if !success {
			raw.Close()
		}
	}()
	deadline, _ := ctx.Deadline()
	if err = raw.SetDeadline(deadline); err != nil {
		return nil, &stageError{"dial", err}
	}
	conn := raw
	if kind == "http" || kind == "https" {
		start = time.Now()
		if kind == "https" {
			host, _, e := net.SplitHostPort(addr)
			if e != nil {
				return nil, &stageError{"proxy", e}
			}
			secure := tls.Client(raw, &tls.Config{ServerName: host})
			if err = secure.HandshakeContext(ctx); err != nil {
				return nil, &stageError{"proxy_tls", err}
			}
			conn = secure
		}
		// Attach local counters only to the authenticated desktop bridge.
		// Never send them to an environment proxy or frps.
		var localTrace *attemptTrace
		if c.cfg.Transport.ProxyAuthPassword != "" {
			localTrace = trace
		}
		if err = connectHTTP(conn, target, auth, localTrace); err != nil {
			return nil, &stageError{"proxy", err}
		}
		trace.emit("stage_completed", "proxy", nil, time.Since(start))
	}
	if config != nil {
		start = time.Now()
		disabled := c.cfg.Transport.TLS.DisableCustomTLSFirstByte
		if disabled == nil || !*disabled {
			if _, err = conn.Write([]byte{byte(netpkg.FRPTLSHeadByte)}); err != nil {
				return nil, &stageError{"tls", err}
			}
		}
		secure := tls.Client(conn, config)
		if err = secure.HandshakeContext(ctx); err != nil {
			return nil, &stageError{"tls", err}
		}
		conn = secure
		trace.emit("stage_completed", "tls", nil, time.Since(start))
	}
	if !stop() || ctx.Err() != nil {
		return nil, &stageError{"dial", ctx.Err()}
	}
	if err = conn.SetDeadline(time.Time{}); err != nil {
		return nil, &stageError{"dial", err}
	}
	success = true
	return conn, nil
}

func connectHTTP(conn net.Conn, target string, auth *libnet.ProxyAuth, trace *attemptTrace) error {
	req := &http.Request{Method: http.MethodConnect, URL: &url.URL{Opaque: target}, Host: target, Header: make(http.Header)}
	if trace != nil {
		req.Header.Set("X-Penguin-Tunnel", strconv.FormatUint(trace.id, 10)+"."+strconv.FormatUint(trace.work, 10))
	}
	if auth != nil {
		req.Header.Set("Proxy-Authorization", "Basic "+base64.StdEncoding.EncodeToString([]byte(auth.Username+":"+auth.Passwd)))
	}
	if err := req.Write(conn); err != nil {
		return err
	}
	// FRP is client-first. No server data can precede our TLS hello.
	resp, err := http.ReadResponse(bufio.NewReader(io.LimitReader(conn, 32<<10)), req)
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		return errors.New("CONNECT refused")
	}
	return nil
}
