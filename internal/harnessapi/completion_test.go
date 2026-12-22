package harnessapi

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestWatchCompletionsReconnectAndRetry(t *testing.T) {
	var streams atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer secret" {
			t.Errorf("missing token")
			w.WriteHeader(401)
			return
		}
		switch r.URL.Path {
		case "/api/projects":
			fmt.Fprint(w, `{"projects":[]}`)
		case "/api/events":
			w.Header().Set("Content-Type", "text/event-stream")
			if streams.Add(1) == 1 {
				fmt.Fprint(w, "id: first\ndata: {\"type\":\"session_state\",\"sessionId\":\"s1\",\"state\":\"idle\",\"lastActiveAt\":\"1\"}\n\n")
				fmt.Fprint(w, "id: second\ndata: {\"type\":\"session_state\",\"sessionId\":\"s1\",\"state\":\"running\",\"lastActiveAt\":\"2\"}\n\n")
			} else {
				if r.Header.Get("Last-Event-ID") != "second" {
					t.Errorf("wrong replay cursor: %s", r.Header.Get("Last-Event-ID"))
				}
				fmt.Fprint(w, "id: third\ndata: {\"type\":\"session_state\",\"sessionId\":\"s1\",\"state\":\"compacting\",\"lastActiveAt\":\"2\"}\n\n")
				fmt.Fprint(w, "id: fourth\ndata: {\"type\":\"session_state\",\"sessionId\":\"s1\",\"state\":\"idle\",\"lastActiveAt\":\"3\"}\n\n")
				fmt.Fprint(w, "id: fifth\ndata: {\"type\":\"session_state\",\"sessionId\":\"s1\",\"state\":\"idle\",\"lastActiveAt\":\"3\"}\n\n")
				w.(http.Flusher).Flush()
				<-r.Context().Done()
			}
		case "/api/sessions/s1":
			fmt.Fprint(w, `{"session":{"sessionId":"s1","title":"test title","source":"user"}}`)
		default:
			t.Errorf("unexpected request %s", r.URL.Path)
			w.WriteHeader(404)
		}
	}))
	defer server.Close()
	cli, err := NewClient(server.URL, "secret", nil)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	attempts := make(chan Completion, 4)
	var first Completion
	var reports atomic.Int32
	go cli.WatchCompletions(ctx, "d1", func(ctx context.Context, event Completion) error {
		attempts <- event
		if reports.Add(1) == 1 {
			return fmt.Errorf("temporary error")
		}
		return nil
	})
	select {
	case event := <-attempts:
		first = event
		if event.SessionID != "s1" || event.SessionTitle != "test title" || len(event.EventID) != 64 {
			t.Fatalf("bad completion: %+v", event)
		}
	case <-ctx.Done():
		t.Fatal("completion missing")
	}
	select {
	case event := <-attempts:
		if event != first {
			t.Fatal(event)
		}
	case <-ctx.Done():
		t.Fatal("retry missing")
	}
	select {
	case event := <-attempts:
		t.Fatalf("duplicate completion: %+v", event)
	case <-time.After(400 * time.Millisecond):
	}
}

func TestWatchCompletionsSnapshotAndResync(t *testing.T) {
	var streams atomic.Int32
	var snapshots atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/events":
			w.Header().Set("Content-Type", "text/event-stream")
			if streams.Add(1) == 1 {
				fmt.Fprint(w, "id: hello\ndata: {\"type\":\"hello\"}\n\n")
				fmt.Fprint(w, "id: complete\ndata: {\"type\":\"session_state\",\"sessionId\":\"active\",\"state\":\"idle\",\"lastActiveAt\":\"2\"}\n\n")
			} else {
				fmt.Fprint(w, "id: resync\ndata: {\"type\":\"resync_required\"}\n\nid: hello2\ndata: {\"type\":\"hello\"}\n\n")
				w.(http.Flusher).Flush()
				<-r.Context().Done()
			}
		case "/api/projects":
			fmt.Fprint(w, `{"projects":[{"projectId":"p1"}]}`)
		case "/api/projects/p1/agents":
			fmt.Fprint(w, `{"agents":[{"agentId":"a1"}]}`)
		case "/api/projects/p1/agents/a1/sessions":
			switch snapshots.Add(1) {
			case 1:
				fmt.Fprint(w, `{"sessions":[{"sessionId":"active","status":"running","lastActiveAt":"1"},{"sessionId":"other","status":"running","lastActiveAt":"1"},{"sessionId":"old","status":"idle","lastActiveAt":"1"}]}`)
			case 2:
				fmt.Fprint(w, `{"sessions":[{"sessionId":"active","status":"idle","lastActiveAt":"2"},{"sessionId":"other","status":"running","lastActiveAt":"1"},{"sessionId":"old","status":"idle","lastActiveAt":"1"}]}`)
			default:
				fmt.Fprint(w, `{"sessions":[{"sessionId":"active","status":"idle","lastActiveAt":"2"},{"sessionId":"other","status":"idle","lastActiveAt":"2"},{"sessionId":"old","status":"idle","lastActiveAt":"1"}]}`)
			}
		case "/api/sessions/active":
			fmt.Fprint(w, `{"session":{"sessionId":"active","title":"Active","source":"user"}}`)
		case "/api/sessions/other":
			fmt.Fprint(w, `{"session":{"sessionId":"other","title":"Other","source":"user"}}`)
		default:
			t.Errorf("unexpected route %s", r.URL.Path)
			w.WriteHeader(404)
		}
	}))
	defer server.Close()
	cli, err := NewClient(server.URL, "secret", nil)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	reports := make(chan Completion, 4)
	caps := make(chan bool, 8)
	go cli.WatchCompletions(ctx, "d1", func(_ context.Context, event Completion) error {
		reports <- event
		return nil
	}, func(_ context.Context, ready bool) { caps <- ready })
	for _, want := range []string{"active", "other"} {
		select {
		case report := <-reports:
			if report.SessionID != want {
				t.Fatalf("wanted %s, got %s", want, report.SessionID)
			}
		case <-ctx.Done():
			t.Fatalf("missing completion %s", want)
		}
	}
	select {
	case report := <-reports:
		t.Fatalf("unexpected completion %+v", report)
	case <-time.After(200 * time.Millisecond):
	}
	if snapshots.Load() != 3 {
		t.Fatalf("snapshot calls %d", snapshots.Load())
	}
	var ready bool
	for len(caps) > 0 {
		if <-caps {
			ready = true
		}
	}
	if !ready {
		t.Fatal("snapshot-backed stream never advertised readiness")
	}
}
