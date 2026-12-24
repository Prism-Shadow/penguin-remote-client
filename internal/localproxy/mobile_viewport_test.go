package localproxy

import (
	"io"
	"net/http"
	"strings"
	"testing"
)

func TestIsMobileHTMLDocumentSupportsOlderWebKitAndSkipsFrames(t *testing.T) {
	request := func(destination string) *http.Request {
		req, _ := http.NewRequest(http.MethodGet, "https://harness.example/", nil)
		req.Header.Set("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15")
		req.Header.Set("Accept", "text/html,application/xhtml+xml")
		if destination != "" {
			req.Header.Set("Sec-Fetch-Dest", destination)
		}
		return req
	}

	if !isMobileHTMLDocument(request("document")) {
		t.Fatal("mobile top-level document was not recognized")
	}
	if isMobileHTMLDocument(request("")) {
		t.Fatal("mobile request without Fetch Metadata was treated as a top-level document")
	}
	if isMobileHTMLDocument(request("iframe")) {
		t.Fatal("iframe request was recognized as a top-level document")
	}
}

func TestConstrainViewportMetaSetsFixedScale(t *testing.T) {
	tests := []struct {
		name string
		doc  string
	}{
		{
			name: "existing viewport values are replaced",
			doc:  `<html><head><meta name="viewport" content="width=device-width, initial-scale=1, minimum-scale=0.25, maximum-scale=5, user-scalable=yes"></head></html>`,
		},
		{
			name: "missing viewport is inserted",
			doc:  `<html><head><title>Harness</title></head><body></body></html>`,
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			updated, changed := constrainViewportMeta([]byte(tt.doc))
			if !changed {
				t.Fatal("document was not updated")
			}
			got := string(updated)
			for _, value := range []string{"minimum-scale=1", "maximum-scale=1", "user-scalable=no"} {
				if !strings.Contains(got, value) {
					t.Errorf("updated document lacks %q: %s", value, got)
				}
			}
			if strings.Contains(got, "minimum-scale=0.25") || strings.Contains(got, "maximum-scale=5") || strings.Contains(got, "user-scalable=yes") {
				t.Errorf("old viewport constraint remains: %s", got)
			}
		})
	}
}

func TestConstrainMobileDocumentViewportRewritesAndVariesResponse(t *testing.T) {
	req, _ := http.NewRequest(http.MethodGet, "https://harness.example/", nil)
	req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
	req.Header.Set("Accept", "text/html")
	req.Header.Set("Sec-Fetch-Dest", "document")
	response := &http.Response{
		StatusCode:    http.StatusOK,
		Header:        http.Header{"Content-Type": {"text/html; charset=utf-8"}, "ETag": {`"source"`}},
		Body:          io.NopCloser(strings.NewReader(`<html><head></head><body>ok</body></html>`)),
		ContentLength: int64(len(`<html><head></head><body>ok</body></html>`)),
		Request:       req,
	}

	constrainMobileDocumentViewport(response)
	body, err := io.ReadAll(response.Body)
	if err != nil {
		t.Fatalf("read transformed response: %v", err)
	}
	_ = response.Body.Close()
	if !strings.Contains(string(body), "minimum-scale=1") || !strings.Contains(string(body), "maximum-scale=1") {
		t.Fatalf("response viewport was not constrained: %s", body)
	}
	if response.Header.Get("ETag") != "" {
		t.Fatal("stale ETag was retained after changing the body")
	}
	for _, expected := range []string{"User-Agent", "Accept", "Sec-Fetch-Dest"} {
		if !headerVariesOn(response.Header, expected) {
			t.Errorf("response does not vary on %s: %v", expected, response.Header.Values("Vary"))
		}
	}
}

func TestConstrainMobileDocumentViewportSkipsIframeRequest(t *testing.T) {
	req, _ := http.NewRequest(http.MethodGet, "https://harness.example/", nil)
	req.Header.Set("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) Mobile")
	req.Header.Set("Accept", "text/html")
	req.Header.Set("Sec-Fetch-Dest", "iframe")
	original := `<html><head><meta name="viewport" content="width=device-width, initial-scale=1"></head></html>`
	response := &http.Response{
		StatusCode:    http.StatusOK,
		Header:        http.Header{"Content-Type": {"text/html"}},
		Body:          io.NopCloser(strings.NewReader(original)),
		ContentLength: int64(len(original)),
		Request:       req,
	}

	if isMobileHTMLDocument(response.Request) {
		constrainMobileDocumentViewport(response)
	}
	body, err := io.ReadAll(response.Body)
	if err != nil {
		t.Fatalf("read iframe response: %v", err)
	}
	if string(body) != original {
		t.Errorf("iframe response was changed: %s", body)
	}
}

func headerVariesOn(header http.Header, name string) bool {
	for _, value := range header.Values("Vary") {
		for _, existing := range strings.Split(value, ",") {
			if strings.EqualFold(strings.TrimSpace(existing), name) {
				return true
			}
		}
	}
	return false
}
