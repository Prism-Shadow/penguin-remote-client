package harnessapi

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

type Completion struct {
	EventID      string `json:"eventId"`
	SessionID    string `json:"sessionId"`
	SessionTitle string `json:"sessionTitle"`
}

type stateEvent struct {
	Type         string `json:"type"`
	SessionID    string `json:"sessionId"`
	State        string `json:"state"`
	LastActiveAt string `json:"lastActiveAt"`
}

// WatchCompletions follows the authenticated user stream independently of the tunnel.
// Readiness is advertised only while a snapshot-backed user stream is connected.
func (c *Client) WatchCompletions(ctx context.Context, deviceID string, report func(context.Context, Completion) error, capabilities ...func(context.Context, bool)) {
	states := map[string]stateEvent{}
	completed := map[string]string{}
	cursor := ""
	accept := func(event stateEvent) {
		if event.Type != "session_state" || event.SessionID == "" || event.LastActiveAt == "" {
			return
		}
		if event.State != "running" && event.State != "compacting" && event.State != "idle" {
			return
		}
		old, known := states[event.SessionID]
		if known && event.LastActiveAt < old.LastActiveAt {
			return
		}
		states[event.SessionID] = event
		if !known || old.State == "idle" || event.State != "idle" || completed[event.SessionID] == event.LastActiveAt {
			return
		}
		completed[event.SessionID] = event.LastActiveAt
		id := fmt.Sprintf("%x", sha256.Sum256([]byte(deviceID+"\x00"+event.SessionID+"\x00"+event.LastActiveAt)))
		// Reporting runs separately so an unavailable backend cannot stall the event stream.
		go c.reportCompletion(ctx, event.SessionID, id, report)
	}
	announce := func(ready bool) {
		if len(capabilities) == 0 || capabilities[0] == nil {
			return
		}
		call, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		capabilities[0](call, ready)
	}
	// Observe existing runs before opening the stream as well. The subsequent
	// snapshot on hello reconciles any run that completed while opening SSE.
	if snapshot, err := c.completionSnapshot(ctx); err == nil {
		for _, state := range snapshot {
			if state.State != "idle" {
				accept(state)
			}
		}
	}
	needsSnapshot := true
	for ctx.Err() == nil {
		var stopReady context.CancelFunc
		var readyDone chan struct{}
		stopCapability := func() {
			if stopReady != nil {
				stopReady()
				<-readyDone
				stopReady = nil
				announce(false)
			}
		}
		_ = c.watchStates(ctx, &cursor, func(event stateEvent) error {
			if event.Type == "resync_required" {
				needsSnapshot = true
				stopCapability()
				return nil
			}
			if event.Type == "hello" {
				if needsSnapshot {
					snapshot, err := c.completionSnapshot(ctx)
					if err != nil {
						return err
					}
					for _, state := range snapshot {
						// Seed pre-existing active sessions. On resync, an idle
						// snapshot can also resolve a previously observed run.
						if _, known := states[state.SessionID]; known || state.State != "idle" {
							accept(state)
						}
					}
					needsSnapshot = false
				}
				if stopReady == nil {
					var readyCtx context.Context
					readyCtx, stopReady = context.WithCancel(ctx)
					readyDone = make(chan struct{})
					go func() {
						defer close(readyDone)
						ticker := time.NewTicker(30 * time.Second)
						defer ticker.Stop()
						for {
							announce(true)
							select {
							case <-readyCtx.Done():
								return
							case <-ticker.C:
							}
						}
					}()
				}
				return nil
			}
			accept(event)
			return nil
		})
		stopCapability()
		select {
		case <-ctx.Done():
			return
		case <-time.After(2 * time.Second):
		}
	}
}

func (c *Client) watchStates(ctx context.Context, cursor *string, accept func(stateEvent) error) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	heartbeat := time.AfterFunc(70*time.Second, cancel)
	defer heartbeat.Stop()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint("/api/events"), nil)
	if err != nil {
		return err
	}
	token := c.currentAPIToken()
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Accept", "text/event-stream")
	if *cursor != "" {
		req.Header.Set("Last-Event-ID", *cursor)
	}
	client := *c.httpClient
	client.Timeout = 0
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusUnauthorized && c.tokenSource != nil {
		_, _ = c.refreshAPIToken(ctx, token)
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("Harness events HTTP %d", resp.StatusCode)
	}
	scanner := bufio.NewScanner(resp.Body)
	scanner.Buffer(make([]byte, 4096), 1<<20)
	var data, id string
	for scanner.Scan() {
		heartbeat.Reset(70 * time.Second)
		line := scanner.Text()
		switch {
		case line == "":
			var event stateEvent
			if json.Unmarshal([]byte(data), &event) == nil {
				if err := accept(event); err != nil {
					return err
				}
			}
			if id != "" {
				*cursor = id
			}
			data, id = "", ""
		case strings.HasPrefix(line, "id:"):
			id = strings.TrimSpace(strings.TrimPrefix(line, "id:"))
		case strings.HasPrefix(line, "data:"):
			data += strings.TrimSpace(strings.TrimPrefix(line, "data:")) + "\n"
			if len(data) > 1<<20 {
				return fmt.Errorf("Harness event too large")
			}
		}
	}
	return scanner.Err()
}

func (c *Client) completionSnapshot(ctx context.Context) ([]stateEvent, error) {
	var projects struct {
		Projects []struct {
			ID string `json:"projectId"`
		} `json:"projects"`
	}
	if err := c.snapshotJSON(ctx, "/api/projects", &projects); err != nil {
		return nil, err
	}
	var result []stateEvent
	for _, project := range projects.Projects {
		if project.ID == "" {
			return nil, fmt.Errorf("invalid Harness project snapshot")
		}
		base := "/api/projects/" + url.PathEscape(project.ID) + "/agents"
		var agents struct {
			Agents []struct {
				ID string `json:"agentId"`
			} `json:"agents"`
		}
		if err := c.snapshotJSON(ctx, base, &agents); err != nil {
			return nil, err
		}
		for _, agent := range agents.Agents {
			if agent.ID == "" {
				return nil, fmt.Errorf("invalid Harness Agent snapshot")
			}
			var sessions struct {
				Sessions []struct {
					ID           string `json:"sessionId"`
					Status       string `json:"status"`
					LastActiveAt string `json:"lastActiveAt"`
				} `json:"sessions"`
			}
			if err := c.snapshotJSON(ctx, base+"/"+url.PathEscape(agent.ID)+"/sessions", &sessions); err != nil {
				return nil, err
			}
			for _, row := range sessions.Sessions {
				result = append(result, stateEvent{Type: "session_state", SessionID: row.ID, State: row.Status, LastActiveAt: row.LastActiveAt})
			}
		}
	}
	return result, nil
}

func (c *Client) snapshotJSON(ctx context.Context, path string, out any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint(path), nil)
	if err != nil {
		return err
	}
	token := c.currentAPIToken()
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusUnauthorized && c.tokenSource != nil {
		_, _ = c.refreshAPIToken(ctx, token)
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("Harness snapshot HTTP %d", resp.StatusCode)
	}
	return json.NewDecoder(io.LimitReader(resp.Body, 32<<20)).Decode(out)
}

func (c *Client) reportCompletion(ctx context.Context, sessionID, eventID string, report func(context.Context, Completion) error) {
	ctx, cancel := context.WithTimeout(ctx, time.Hour)
	defer cancel()
	var completion Completion
	for delay := time.Second; ctx.Err() == nil; delay = min(delay*2, time.Minute) {
		if completion.EventID == "" {
			title, eligible, err := c.completionTitle(ctx, sessionID)
			if err == nil {
				if !eligible {
					return
				}
				completion = Completion{EventID: eventID, SessionID: sessionID, SessionTitle: title}
			}
		}
		if completion.EventID != "" && report(ctx, completion) == nil {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(delay):
		}
	}
}

func (c *Client) completionTitle(ctx context.Context, sessionID string) (string, bool, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.endpoint("/api/sessions/"+url.PathEscape(sessionID)), nil)
	if err != nil {
		return "", false, err
	}
	req.Header.Set("Authorization", "Bearer "+c.currentAPIToken())
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return "", false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusUnauthorized && c.tokenSource != nil {
		_, _ = c.refreshAPIToken(ctx, c.currentAPIToken())
	}
	if resp.StatusCode == http.StatusNotFound {
		return "", false, nil
	}
	if resp.StatusCode != http.StatusOK {
		return "", false, fmt.Errorf("Harness session HTTP %d", resp.StatusCode)
	}
	var result struct {
		Session struct {
			SessionID string `json:"sessionId"`
			Title     string `json:"title"`
			Source    string `json:"source"`
			Client    string `json:"client"`
			OrgID     string `json:"orgId"`
			Archived  bool   `json:"archived"`
		} `json:"session"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&result); err != nil {
		return "", false, err
	}
	s := result.Session
	if s.SessionID != sessionID || s.Archived || s.Source == "subagent" || s.Source == "company" || s.Client == "org" || s.OrgID != "" {
		return "", false, nil
	}
	title := strings.TrimSpace(s.Title)
	if title == "" {
		title = "新会话"
	}
	// The API limits titles by UTF-8 bytes, not characters.
	end := len(title)
	for index := range title {
		if index > 256 {
			break
		}
		end = index
	}
	if len(title) > 256 {
		title = title[:end]
	}
	return title, true, nil
}
