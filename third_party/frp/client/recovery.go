// Added by Penguin Remote contributors in 2026. See REMOTE_CHANGES.md.
// Copyright 2026 Prism Shadow and Penguin Remote contributors
// SPDX-License-Identifier: Apache-2.0

package client

import (
	"context"
	"errors"
	"sync/atomic"
	"time"

	"github.com/fatedier/frp/pkg/util/diagnostics"
)

// Only constant labels and classified errors cross the observer boundary.
type TunnelEvent struct {
	Event        string
	Attempt      uint64
	Work         uint64
	WorkFailures int
	Transition   uint64
	Retry        int
	Stage        string
	Reason       string
	Duration     time.Duration
	PongAge      *time.Duration
	Connection   uint64
	ScheduledAge *int64
	WrittenAge   *int64
}

func ageSince(t *time.Time) *int64 {
	if t == nil {
		return nil
	}
	ms := time.Since(*t).Milliseconds()
	return &ms
}

type traceKey struct{}

var attemptSequence, workSequence atomic.Uint64

type attemptTrace struct {
	id, work uint64
	observe  func(TunnelEvent)
	retries  int
	outage   time.Time
}

func traceFrom(ctx context.Context) *attemptTrace {
	t, _ := ctx.Value(traceKey{}).(*attemptTrace)
	return t
}
func (t *attemptTrace) emit(name, stage string, err error, d time.Duration) {
	if t == nil || t.observe == nil {
		return
	}
	t.observe(TunnelEvent{Event: name, Attempt: t.id, Work: t.work, Retry: t.retries, Stage: stage, Reason: diagnostics.Reason(err), Duration: d})
}

type stageError struct {
	stage string
	error
}

func (e *stageError) Unwrap() error { return e.error }
func failureStage(err error, fallback string) string {
	var e *stageError
	if errors.As(err, &e) {
		return e.stage
	}
	return fallback
}
