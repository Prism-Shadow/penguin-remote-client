// Added by Penguin Remote contributors in 2026. See REMOTE_CHANGES.md.
// Copyright 2026 Prism Shadow and Penguin Remote contributors
// SPDX-License-Identifier: Apache-2.0

package client

import (
	"context"
	"errors"
	"sync"
	"time"

	"github.com/fatedier/frp/pkg/util/diagnostics"
)

const (
	workFailureWindow     = 30 * time.Second
	workFailureThreshold  = 3
	maxPendingTransitions = 32
)

// DataPlaneHealth describes FRP handoffs only. No application traffic is inspected.
type DataPlaneHealth struct {
	Status                  string
	ConsecutiveWorkFailures int
}

// Owned by one Control. Only the pre-degradation window needs timestamps.
// Once degraded, count failures until a handoff, even across idle periods.
type workHealth struct {
	mu          sync.Mutex
	lastSuccess uint64
	recent      [workFailureThreshold]time.Time
	failures    int
	degradedAt  time.Time
	transition  uint64
	pending     []workTransition
}

type workTransition struct {
	event   TunnelEvent
	observe func(TunnelEvent)
}

// Publish in the same critical section as the state change. A single
// short-lived drainer calls observers outside the lock, even on re-entry.
func (h *workHealth) enqueueLocked(trace *attemptTrace, e TunnelEvent) {
	if trace == nil || trace.observe == nil {
		return
	}
	h.transition++
	e.Transition = h.transition
	e.Attempt, e.Retry = trace.id, trace.retries
	start := h.pending == nil
	if len(h.pending) == maxPendingTransitions {
		// Retain the latest state under backpressure. Sequence gaps are visible.
		h.pending = h.pending[1:]
	}
	h.pending = append(h.pending, workTransition{event: e, observe: trace.observe})
	if start {
		go h.drain()
	}
}

func (h *workHealth) drain() {
	for {
		h.mu.Lock()
		if len(h.pending) == 0 {
			h.pending = nil
			h.mu.Unlock()
			return
		}
		next := h.pending[0]
		h.pending = h.pending[1:]
		h.mu.Unlock()
		next.observe(next.event)
	}
}

func (h *workHealth) expire(now time.Time) {
	for h.failures > 0 && now.Sub(h.recent[0]) > workFailureWindow {
		copy(h.recent[:], h.recent[1:])
		h.failures--
	}
}

func (h *workHealth) snapshot() DataPlaneHealth {
	h.mu.Lock()
	defer h.mu.Unlock()
	status := "unknown"
	if !h.degradedAt.IsZero() {
		status = "degraded"
	} else {
		h.expire(time.Now())
		if h.lastSuccess != 0 {
			status = "healthy"
		}
	}
	return DataPlaneHealth{Status: status, ConsecutiveWorkFailures: h.failures}
}

func (h *workHealth) failLocked(work uint64) bool {
	if work <= h.lastSuccess {
		return false
	}
	if !h.degradedAt.IsZero() {
		h.failures++
		return false
	}
	now := time.Now()
	h.expire(now)
	h.recent[h.failures] = now
	h.failures++
	if h.failures == workFailureThreshold {
		h.degradedAt = now
		return true
	}
	return false
}

func (ctl *Control) workFailed(work uint64, trace *attemptTrace, started time.Time, stage string, err error) {
	if ctl.closing.Load() || ctl.ctx.Err() != nil || errors.Is(err, context.Canceled) {
		return
	}
	// After NewWorkConn, the peer can retire a pooled socket without ever
	// assigning it. A read failure there is not evidence of a failed dial.
	switch stage {
	case "dial", "proxy_dial", "proxy", "proxy_tls", "tls", "write":
		reason := diagnostics.Reason(err)
		if reason == "other" && (stage == "tls" || stage == "proxy_tls") {
			reason = "tls_failed"
		}
		h := &ctl.workHealth
		h.mu.Lock()
		if err != nil && h.failLocked(work) {
			h.enqueueLocked(trace, TunnelEvent{
				Event: "data_plane_degraded", Work: work,
				Stage: stage, Reason: reason, WorkFailures: workFailureThreshold,
			})
		}
		h.mu.Unlock()
	}
	trace.emit("work_failed", stage, err, time.Since(started))
}

func (ctl *Control) workEstablished(work uint64, trace *attemptTrace, started time.Time) {
	if ctl.closing.Load() || ctl.ctx.Err() != nil {
		return
	}
	h := &ctl.workHealth
	h.mu.Lock()
	// The assigned socket may have been pooled before newer dials began.
	// Discard all outstanding failures up to the actual handoff, not just its ID.
	h.lastSuccess = max(work, workSequence.Load())
	if !h.degradedAt.IsZero() {
		h.enqueueLocked(trace, TunnelEvent{
			Event: "data_plane_recovered", Work: work,
			WorkFailures: h.failures, Duration: time.Since(h.degradedAt),
		})
		h.degradedAt = time.Time{}
	}
	h.failures = 0
	h.mu.Unlock()
	trace.emit("work_established", "", nil, time.Since(started))
}
