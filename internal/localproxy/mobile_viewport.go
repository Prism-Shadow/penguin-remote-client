package localproxy

import (
	"bytes"
	"html"
	"io"
	"mime"
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

const mobileDocumentLimit = 2 << 20

var htmlMetaTagPattern = regexp.MustCompile(`(?is)<meta\b[^>]*>`)

func isMobileBrowser(userAgent string) bool {
	ua := strings.ToLower(userAgent)
	for _, marker := range []string{"iphone", "ipad", "ipod", "android", "mobile", "windows phone"} {
		if strings.Contains(ua, marker) {
			return true
		}
	}
	return false
}

func isMobileHTMLDocument(request *http.Request) bool {
	if request == nil || !isMobileBrowser(request.UserAgent()) ||
		!strings.Contains(request.Header.Get("Accept"), "text/html") {
		return false
	}
	// Only Fetch Metadata can reliably identify the top-level document. When
	// WebKit omits it, the native app applies its own main-frame-only viewport rule.
	destination := strings.TrimSpace(request.Header.Get("Sec-Fetch-Dest"))
	return strings.EqualFold(destination, "document")
}

func constrainMobileDocumentViewport(response *http.Response) {
	if response == nil || response.Request == nil || response.Request.Method != http.MethodGet ||
		response.StatusCode != http.StatusOK || response.Header.Get("Content-Range") != "" ||
		response.Header.Get("Content-Encoding") != "" || hasNoTransform(response.Header) {
		return
	}
	mediaType, _, err := mime.ParseMediaType(response.Header.Get("Content-Type"))
	if err != nil || mediaType != "text/html" || (response.ContentLength > mobileDocumentLimit) {
		return
	}

	body, err := io.ReadAll(io.LimitReader(response.Body, mobileDocumentLimit+1))
	if err != nil || int64(len(body)) > mobileDocumentLimit {
		response.Body = &prefixedResponseBody{
			Reader: io.MultiReader(bytes.NewReader(body), response.Body),
			closer: response.Body,
		}
		return
	}
	updated, changed := constrainViewportMeta(body)
	if !changed {
		_ = response.Body.Close()
		response.Body = io.NopCloser(bytes.NewReader(body))
		return
	}
	_ = response.Body.Close()
	response.Body = io.NopCloser(bytes.NewReader(updated))
	response.ContentLength = int64(len(updated))
	response.Header.Set("Content-Length", strconv.Itoa(len(updated)))
	response.Header.Del("ETag")
	response.Header.Del("Content-MD5")
	response.Header.Del("Digest")
	varyMobileDocumentRequest(response.Header)
}

type prefixedResponseBody struct {
	io.Reader
	closer io.Closer
}

func (body *prefixedResponseBody) Close() error { return body.closer.Close() }

func constrainViewportMeta(document []byte) ([]byte, bool) {
	source := string(document)
	for _, index := range htmlMetaTagPattern.FindAllStringIndex(source, -1) {
		tag := source[index[0]:index[1]]
		if !strings.EqualFold(metaAttribute(tag, "name"), "viewport") {
			continue
		}
		contentRange := metaAttributeRange(tag, "content")
		if contentRange == nil {
			return document, false
		}
		content := html.UnescapeString(tag[contentRange[0]:contentRange[1]])
		parts := strings.Split(content, ",")
		kept := make([]string, 0, len(parts)+2)
		for _, part := range parts {
			key := strings.ToLower(strings.TrimSpace(strings.SplitN(part, "=", 2)[0]))
			if key != "minimum-scale" && key != "maximum-scale" && key != "user-scalable" {
				kept = append(kept, strings.TrimSpace(part))
			}
		}
		kept = append(kept, "minimum-scale=1", "maximum-scale=1", "user-scalable=no")
		updatedTag := tag[:contentRange[0]] + html.EscapeString(strings.Join(kept, ", ")) + tag[contentRange[1]:]
		return []byte(source[:index[0]] + updatedTag + source[index[1]:]), true
	}

	viewport := `<meta name="viewport" content="width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=1, user-scalable=no">`
	lower := strings.ToLower(source)
	if headEnd := strings.Index(lower, "</head>"); headEnd >= 0 {
		return []byte(source[:headEnd] + viewport + source[headEnd:]), true
	}
	if headStart := strings.Index(lower, "<head"); headStart >= 0 {
		if tagEnd := strings.IndexByte(source[headStart:], '>'); tagEnd >= 0 {
			insertAt := headStart + tagEnd + 1
			return []byte(source[:insertAt] + viewport + source[insertAt:]), true
		}
	}
	return []byte(viewport + source), true
}

func metaAttribute(tag, name string) string {
	rangeInTag := metaAttributeRange(tag, name)
	if rangeInTag == nil {
		return ""
	}
	return html.UnescapeString(tag[rangeInTag[0]:rangeInTag[1]])
}

func metaAttributeRange(tag, name string) []int {
	pattern := regexp.MustCompile(`(?i)(^|\s)` + regexp.QuoteMeta(name) + `\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)`)
	indices := pattern.FindStringSubmatchIndex(tag)
	if indices == nil {
		return nil
	}
	start, end := indices[4], indices[5]
	if start < 0 {
		return nil
	}
	if end-start >= 2 && (tag[start] == '"' || tag[start] == '\'') {
		start++
		end--
	}
	return []int{start, end}
}

func varyMobileDocumentRequest(header http.Header) {
	for _, name := range []string{"User-Agent", "Accept", "Sec-Fetch-Dest"} {
		found := false
		for _, value := range header.Values("Vary") {
			for _, existing := range strings.Split(value, ",") {
				if existing = strings.TrimSpace(existing); existing == "*" || strings.EqualFold(existing, name) {
					found = true
					break
				}
			}
			if found {
				break
			}
		}
		if !found {
			header.Add("Vary", name)
		}
	}
}
