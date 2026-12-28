package doublecrawl_test

import (
	"bytes"
	"compress/flate"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"reflect"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

// call is what the fake service saw: how many calls, and the last one.
type call struct {
	count   int
	body    []byte
	header  http.Header
	reqPath string
}

type received struct {
	mu   sync.Mutex
	last call
}

func (r *received) get() call {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.last
}

// fakeService answers every call with the given status, headers and body.
func fakeService(t *testing.T, status int, header http.Header, body []byte) (*httptest.Server, *received) {
	t.Helper()
	rec := &received{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		rec.mu.Lock()
		rec.last = call{rec.last.count + 1, b, r.Header.Clone(), r.URL.Path}
		rec.mu.Unlock()
		for name, values := range header {
			for _, v := range values {
				w.Header().Add(name, v)
			}
		}
		w.WriteHeader(status)
		_, _ = w.Write(body)
	}))
	t.Cleanup(srv.Close)
	return srv, rec
}

func delivered(extra ...string) http.Header {
	h := http.Header{"X-Dd-Answered-By": {"target"}, "X-Dd-Target-Outcome": {"delivered"}, "X-Dd-Request-Id": {"rid"}}
	for i := 0; i+1 < len(extra); i += 2 {
		h.Add(extra[i], extra[i+1])
	}
	return h
}

func newClient(t *testing.T, srv *httptest.Server, opts ...doublecrawl.Option) *doublecrawl.Client {
	t.Helper()
	c, err := doublecrawl.New(append([]doublecrawl.Option{doublecrawl.WithAPIKey(testKey), doublecrawl.WithBaseURL(srv.URL)}, opts...)...)
	if err != nil {
		t.Fatal(err)
	}
	return c
}

func expectValidation(t *testing.T, url string, opts *doublecrawl.FetchOptions) error {
	t.Helper()
	srv, rec := fakeService(t, 200, delivered(), nil)
	_, err := newClient(t, srv).Fetch(context.Background(), url, opts)
	if !errors.Is(err, doublecrawl.ErrValidation) {
		t.Fatalf("want validation error, got %v", err)
	}
	if n := rec.get().count; n != 0 {
		t.Fatalf("%d requests sent, want none", n)
	}
	return err
}

func TestValidationRejectsURL(t *testing.T) {
	for _, u := range []string{"ftp://example.com/", "example.com/path", "https://", "/relative", "::", "https://:80/", "https://user@/x", "https:///path",
		"https://example.com/a b", "https://u:p w@example.com/", "https://example.com/\tx", "https://example.com/\x00", "https://example.com/\x7f", " https://example.com/",
		"https://e.com:abc/", "https://e.com:0/", "https://e.com:70000/", "https://e.com:+80/", "https://e.com:123456/", "https://[::1]:0/", "https://[::1]x/"} {
		expectValidation(t, u, nil)
	}
}

// TestLenientURLSentUnchanged checks that any http or https URL with a host passes
// validation, whatever its path, query or fragment, and goes out as given.
func TestLenientURLSentUnchanged(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	c := newClient(t, srv)
	for _, u := range []string{"https://example.com/żółw", "https://żółw.example/ä?q=ü", "HTTPS://example.com/",
		"https://example.com/%zz", "https://example.com/50%-off#a%", "http://[::1]:8080/x",
		"https://example.com:/", "https://example.com:1/", "https://example.com:65535/"} {
		if _, err := c.Fetch(context.Background(), u, nil); err != nil {
			t.Fatalf("%s: %v", u, err)
		}
		var sent struct{ URL string }
		if err := json.Unmarshal(rec.get().body, &sent); err != nil || sent.URL != u {
			t.Errorf("sent url %q, want %q (%v)", sent.URL, u, err)
		}
	}
}

func TestValidationRejectsHeaderName(t *testing.T) {
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Header: http.Header{"Bad Name": {"x"}}})
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Header: http.Header{"": {"x"}}})
}

func TestValidationRejectsSessionID(t *testing.T) {
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{SessionID: "has spaces"})
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{SessionID: strings.Repeat("a", 129)})
}

func TestValidationRejectsRequestID(t *testing.T) {
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{RequestID: "has/slash"})
}

func TestValidationRejectsCountry(t *testing.T) {
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Country: "DEU"})
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Country: "d1"})
}

func TestValidationRejectsRedirect(t *testing.T) {
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Redirect: "never"})
}

func TestValidationRejectsFormatAndContent(t *testing.T) {
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Format: "pdf"})
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Format: "markdown", Content: "some"})
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Content: "main"})
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Format: "raw", Content: "main"})
}

func TestValidationRejectsTimeout(t *testing.T) {
	err := expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Timeout: 10 * time.Second})
	if !strings.Contains(err.Error(), "85 s") {
		t.Errorf("message %q does not explain the 85 s service budget", err)
	}
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Timeout: 90*time.Second - time.Millisecond})
}

func TestTimeoutOfExactly90Accepted(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	c := newClient(t, srv, doublecrawl.WithTimeout(90*time.Second))
	if _, err := c.Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	if _, err := c.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Timeout: 90 * time.Second}); err != nil {
		t.Fatal(err)
	}
	if n := rec.get().count; n != 2 {
		t.Errorf("%d requests, want 2", n)
	}
}

func TestRequestBodyShape(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	c := newClient(t, srv)
	_, err := c.Fetch(context.Background(), "https://example.com/a", &doublecrawl.FetchOptions{
		Method:   "post",
		Header:   http.Header{"Content-Type": {"text/plain"}},
		Body:     []byte("hello"),
		Country:  "DE",
		Redirect: "manual",
	})
	if err != nil {
		t.Fatal(err)
	}
	got := rec.get()
	want := `{"url":"https://example.com/a","method":"POST","headers":{"Content-Type":["text/plain"]},"body":"aGVsbG8=","country":"de","redirect":"manual"}`
	if string(got.body) != want {
		t.Errorf("body\n got %s\nwant %s", got.body, want)
	}
	if got.reqPath != "/request" || got.header.Get("Content-Type") != "application/json" {
		t.Errorf("path %q, content type %q", got.reqPath, got.header.Get("Content-Type"))
	}
	if id := got.header.Get("X-DD-Request-Id"); len(id) != 32 {
		t.Errorf("generated request id %q is not 32 hex", id)
	}

	if _, err := c.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Format: "markdown", Content: "main"}); err != nil {
		t.Fatal(err)
	}
	if want := `{"url":"https://example.com/","method":"GET","headers":{},"format":"markdown","content":"main"}`; string(rec.get().body) != want {
		t.Errorf("markdown body\n got %s\nwant %s", rec.get().body, want)
	}

	if _, err := c.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Redirect: "follow"}); err != nil {
		t.Fatal(err)
	}
	got = rec.get()
	if want := `{"url":"https://example.com/","method":"GET","headers":{}}`; string(got.body) != want {
		t.Errorf("minimal body\n got %s\nwant %s", got.body, want)
	}
	if got.header.Get("X-DD-Session-Id") != "" {
		t.Errorf("session header sent without a session")
	}
}

func TestTextReplacesInvalidUTF8(t *testing.T) {
	srv, _ := fakeService(t, 200, delivered(), []byte("caf\xe9"))
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if got := page.Text(); got != "caf�" {
		t.Errorf("text %q", got)
	}
}

func TestBinaryBodyBytesExact(t *testing.T) {
	body := make([]byte, 256)
	for i := range body {
		body[i] = byte(i)
	}
	srv, _ := fakeService(t, 200, delivered("Content-Type", "image/png"), body)
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(page.Body, body) {
		t.Errorf("body differs from the bytes sent")
	}
}

func TestMultiValueHeadersSentInOrder(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	header := http.Header{"Accept": {"text/html", "application/json"}, "Cookie": {"a=1", "b=2"}}
	if _, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Header: header}); err != nil {
		t.Fatal(err)
	}
	var sent struct {
		Headers http.Header `json:"headers"`
	}
	if err := json.Unmarshal(rec.get().body, &sent); err != nil {
		t.Fatal(err)
	}
	if strings.Join(sent.Headers["Accept"], ",") != "text/html,application/json" || strings.Join(sent.Headers["Cookie"], ",") != "a=1,b=2" {
		t.Errorf("headers %v", sent.Headers)
	}
}

func TestHeaderOrderSent(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	c := newClient(t, srv)
	header := http.Header{"X-Zeta": {"z"}, "Cookie": {"a=1", "b=2"}, "Accept": {"text/html"}}
	order := []string{"X-Zeta", "Cookie", "Accept"}
	if _, err := c.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Header: header, HeaderOrder: order}); err != nil {
		t.Fatal(err)
	}
	var sent map[string]json.RawMessage
	if err := json.Unmarshal(rec.get().body, &sent); err != nil {
		t.Fatal(err)
	}
	if got := string(sent["headerOrder"]); got != `["X-Zeta","Cookie","Accept"]` {
		t.Errorf("headerOrder %s", got)
	}

	// No order given, none sent: an http.Header has no order to send.
	if _, err := c.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Header: header}); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(rec.get().body), "headerOrder") {
		t.Errorf("headerOrder sent without HeaderOrder: %s", rec.get().body)
	}
	if _, err := c.Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(rec.get().body), "headerOrder") {
		t.Errorf("headerOrder sent without headers: %s", rec.get().body)
	}
}

func TestValidationRejectsHeaderOrder(t *testing.T) {
	header := http.Header{"Accept": {"a"}}
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Header: header, HeaderOrder: []string{"Bad Name"}})
	expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Header: header, HeaderOrder: []string{""}})
	err := expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Header: header, HeaderOrder: []string{"Accept", "X-A", "accept"}})
	if !strings.Contains(err.Error(), "twice") {
		t.Errorf("error %q does not name the duplicate", err)
	}
	long := make([]string, 65)
	for i := range long {
		long[i] = fmt.Sprintf("X-H%d", i)
	}
	err = expectValidation(t, "https://example.com/", &doublecrawl.FetchOptions{Header: header, HeaderOrder: long})
	if !strings.Contains(err.Error(), "64") {
		t.Errorf("error %q does not name the limit", err)
	}
	srv, _ := fakeService(t, 200, delivered(), nil)
	if _, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Header: header, HeaderOrder: long[:64]}); err != nil {
		t.Errorf("64 names: %v", err)
	}
}

func TestNoAcceptEncodingByDefault(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	if _, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	got := rec.get()
	if strings.Contains(strings.ToLower(string(got.body)), "accept-encoding") {
		t.Errorf("target headers carry Accept-Encoding: %s", got.body)
	}
	if enc := got.header.Get("Accept-Encoding"); enc != "identity" {
		t.Errorf("service request sent Accept-Encoding %q, want identity", enc)
	}
}

func TestGzipDecodedAndHeadersCleaned(t *testing.T) {
	var buf bytes.Buffer
	zw := gzip.NewWriter(&buf)
	_, _ = zw.Write([]byte("hello gzip"))
	_ = zw.Close()
	srv, _ := fakeService(t, 200, delivered("Content-Encoding", "gzip", "Content-Type", "text/plain"), buf.Bytes())
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if page.Text() != "hello gzip" {
		t.Errorf("text %q", page.Text())
	}
	if page.Header.Get("Content-Encoding") != "" || page.Header.Get("Content-Length") != "" {
		t.Errorf("encoding headers kept: %v", page.Header)
	}
	if page.Header.Get("Content-Type") != "text/plain" {
		t.Errorf("other headers dropped: %v", page.Header)
	}
}

func TestBodyDecodingPast16MiBKeptAsSent(t *testing.T) {
	var buf bytes.Buffer
	zw := gzip.NewWriter(&buf)
	_, _ = zw.Write(make([]byte, 16<<20+1))
	_ = zw.Close()
	srv, _ := fakeService(t, 200, delivered("Content-Encoding", "gzip"), buf.Bytes())
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(page.Body, buf.Bytes()) {
		t.Errorf("body decoded: %d bytes", len(page.Body))
	}
	if page.Header.Get("Content-Encoding") != "gzip" {
		t.Errorf("encoding header dropped: %v", page.Header)
	}
}

func TestCheckOutcome(t *testing.T) {
	for outcome, want := range map[string]error{"delivered": nil, "absent": doublecrawl.ErrAbsent, "refused": doublecrawl.ErrRefused, "request_error": doublecrawl.ErrRefused} {
		srv, _ := fakeService(t, 200, http.Header{"X-Dd-Answered-By": {"target"}, "X-Dd-Target-Outcome": {outcome}}, nil)
		page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
		if err != nil {
			t.Fatal(err)
		}
		err = page.CheckOutcome()
		if want == nil {
			if err != nil {
				t.Errorf("%s: %v", outcome, err)
			}
			continue
		}
		var e *doublecrawl.Error
		if !errors.Is(err, want) || !errors.As(err, &e) || e.Page != page {
			t.Errorf("%s: got %v, want %v carrying the page", outcome, err, want)
		}
	}
}

func TestErrorTextHasNoKey(t *testing.T) {
	srv, _ := fakeService(t, 401, http.Header{"X-Dd-Answered-By": {"double-router"}, "X-Dd-Request-Id": {"rid"}},
		[]byte(`{"code":"unauthorized","error":"unknown bearer token `+testKey+`","requestId":"rid"}`))
	_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	var e *doublecrawl.Error
	if !errors.As(err, &e) || !errors.Is(err, doublecrawl.ErrAuthentication) {
		t.Fatalf("want authentication error, got %v", err)
	}
	if strings.Contains(err.Error(), testKey) || strings.Contains(e.Message, testKey) {
		t.Errorf("error text leaks the key: %q", err)
	}
	if e.RequestID != "rid" {
		t.Errorf("request id %q", e.RequestID)
	}
}

func TestPrintedClientHasNoKey(t *testing.T) {
	c, err := doublecrawl.New(doublecrawl.WithAPIKey(testKey), doublecrawl.WithBillingKey(testBillingKey))
	if err != nil {
		t.Fatal(err)
	}
	for _, verb := range []string{"%v", "%+v", "%#v", "%s"} {
		for _, v := range []any{c, *c, c.Billing(), *c.Billing()} {
			if out := fmt.Sprintf(verb, v); strings.Contains(out, testKey) || strings.Contains(out, testBillingKey) {
				t.Errorf("%s prints a key: %s", verb, out)
			}
		}
	}
}

func TestMissingAPIKeyConfigurationError(t *testing.T) {
	t.Setenv("DOUBLECRAWL_API_KEY", "")
	srv, rec := fakeService(t, 200, delivered(), nil)
	c, err := doublecrawl.New(doublecrawl.WithBaseURL(srv.URL))
	if err != nil {
		t.Fatalf("New must not fail without a key: %v", err)
	}
	_, err = c.Fetch(context.Background(), "https://example.com/", nil)
	if !errors.Is(err, doublecrawl.ErrConfiguration) {
		t.Errorf("want configuration error, got %v", err)
	}
	if rec.get().count != 0 {
		t.Errorf("request sent without a key")
	}
}

func TestEnvAPIKeyUsed(t *testing.T) {
	t.Setenv("DOUBLECRAWL_API_KEY", "ddr_from_env")
	srv, rec := fakeService(t, 200, delivered(), nil)
	c, err := doublecrawl.New(doublecrawl.WithBaseURL(srv.URL))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := c.Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	if got := rec.get().header.Get("Authorization"); got != "Bearer ddr_from_env" {
		t.Errorf("Authorization %q", got)
	}
}

func TestUserAgent(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	if _, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	if got := rec.get().header.Get("User-Agent"); got != "doublecrawl-sdk-go/"+doublecrawl.Version {
		t.Errorf("User-Agent %q", got)
	}
}

func TestMissingAnsweredByIsConnectionError(t *testing.T) {
	srv, _ := fakeService(t, 503, nil, []byte("bad gateway"))
	_, err := newClient(t, srv, doublecrawl.WithMaxRetries(0)).Fetch(context.Background(), "https://example.com/", nil)
	var e *doublecrawl.Error
	if !errors.As(err, &e) || e.Kind != doublecrawl.KindConnection || e.Status != 503 {
		t.Errorf("want connection error with status 503, got %v", err)
	}
}

func TestServiceRetryAfterFallsBackToSeconds(t *testing.T) {
	srv, _ := fakeService(t, 429, http.Header{"X-Dd-Answered-By": {"double-router"}, "Retry-After": {"7"}}, []byte("not json"))
	_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	var e *doublecrawl.Error
	if !errors.As(err, &e) || !errors.Is(err, doublecrawl.ErrRateLimit) {
		t.Fatalf("want rate limit error, got %v", err)
	}
	if e.Code != "unknown" || e.RetryAfter == nil || *e.RetryAfter != 7*time.Second {
		t.Errorf("code %q, retry after %v", e.Code, e.RetryAfter)
	}
}

func TestNilHeaderValueSentAsEmptyList(t *testing.T) {
	srv, rec := fakeService(t, 200, delivered(), nil)
	header := http.Header{"X-Empty": nil, "Accept": {"text/html"}}
	if _, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Header: header}); err != nil {
		t.Fatal(err)
	}
	if body := rec.get().body; !strings.Contains(string(body), `"headers":{"Accept":["text/html"],"X-Empty":[]}`) {
		t.Errorf("body %s", body)
	}
	if header["X-Empty"] != nil {
		t.Errorf("caller's header map was changed")
	}
}

func TestSentinelErrorText(t *testing.T) {
	if got := doublecrawl.ErrRateLimit.Error(); got != "doublecrawl: rate_limit" {
		t.Errorf("sentinel text %q", got)
	}
}

func TestConnectionErrorCarriesRequestID(t *testing.T) {
	srv, _ := fakeService(t, 200, delivered(), nil)
	c := newClient(t, srv, doublecrawl.WithMaxRetries(0))
	srv.Close()
	_, err := c.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{RequestID: "sent-id"})
	var e *doublecrawl.Error
	if !errors.As(err, &e) || !errors.Is(err, doublecrawl.ErrConnection) || e.RequestID != "sent-id" {
		t.Errorf("want connection error with the sent request id, got %v", err)
	}
}

func TestInvalidClientOptionsConfigurationError(t *testing.T) {
	for _, opt := range []doublecrawl.Option{
		doublecrawl.WithTimeout(89 * time.Second),
		doublecrawl.WithTimeout(90*time.Second - time.Millisecond),
		doublecrawl.WithBillingTimeout(0),
		doublecrawl.WithMaxRetries(-1),
		doublecrawl.WithBaseURL("https://:80/"),
		doublecrawl.WithBaseURL("https://e.com:abc/"),
		doublecrawl.WithBaseURL("https://api.example.com?x=1"),
		doublecrawl.WithBillingBaseURL("https://app.example.com/api/v1#v"),
		doublecrawl.WithBaseURL("https://e.com:0/"),
		doublecrawl.WithBillingBaseURL("https://e.com:70000/api/v1"),
		doublecrawl.WithBaseURL("https://api.example.com\n"),
		doublecrawl.WithBillingBaseURL("https://app.example.com/api v1"),
		doublecrawl.WithBaseURL("ftp://x"),
		doublecrawl.WithBaseURL("https://"),
		doublecrawl.WithBillingBaseURL("ftp://x"),
		doublecrawl.WithBillingBaseURL("/api/v1"),
	} {
		if _, err := doublecrawl.New(opt); !errors.Is(err, doublecrawl.ErrConfiguration) {
			t.Errorf("want configuration error, got %v", err)
		}
	}
}

func TestEmptyAPIKeyFallsBackToEnv(t *testing.T) {
	t.Setenv("DOUBLECRAWL_API_KEY", "ddr_from_env")
	srv, rec := fakeService(t, 200, delivered(), nil)
	if _, err := newClient(t, srv, doublecrawl.WithAPIKey("")).Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	if got := rec.get().header.Get("Authorization"); got != "Bearer ddr_from_env" {
		t.Errorf("Authorization %q", got)
	}
}

func TestSetCookieValuesKeptSeparate(t *testing.T) {
	srv, _ := fakeService(t, 200, delivered("Set-Cookie", "a=1; Path=/", "Set-Cookie", "b=2, c=3"), nil)
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if got := page.Header.Values("Set-Cookie"); !reflect.DeepEqual(got, []string{"a=1; Path=/", "b=2, c=3"}) {
		t.Errorf("Set-Cookie %q", got)
	}
}

func TestRawDeflateDecoded(t *testing.T) {
	var buf bytes.Buffer
	fw, _ := flate.NewWriter(&buf, flate.DefaultCompression)
	_, _ = fw.Write([]byte("hello deflate"))
	_ = fw.Close()
	srv, _ := fakeService(t, 200, delivered("Content-Encoding", "deflate"), buf.Bytes())
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if page.Text() != "hello deflate" || page.Header.Get("Content-Encoding") != "" {
		t.Errorf("text %q, Content-Encoding %q", page.Text(), page.Header.Get("Content-Encoding"))
	}
}

func TestTextReplacesEachInvalidByte(t *testing.T) {
	page := &doublecrawl.Page{Body: []byte("a\xff\xfeb")}
	if got := page.Text(); got != "a\uFFFD\uFFFDb" {
		t.Errorf("text %q", got)
	}
}

func TestRedirectsNilWhenNotReported(t *testing.T) {
	srv, _ := fakeService(t, 200, delivered(), nil)
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if page.Redirects != nil {
		t.Errorf("redirects %d, want nil", *page.Redirects)
	}
	srv, _ = fakeService(t, 200, delivered("X-DD-Redirects", "0"), nil)
	if page, err = newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	if page.Redirects == nil || *page.Redirects != 0 {
		t.Errorf("redirects %v, want 0", page.Redirects)
	}
}

func TestPageFormatFields(t *testing.T) {
	srv, _ := fakeService(t, 200, delivered(), nil)
	page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if page.Format != "" || page.FormatReason != "" {
		t.Errorf("format %q, reason %q, want both empty", page.Format, page.FormatReason)
	}
	srv, _ = fakeService(t, 200, delivered("X-DD-Format", "raw", "X-DD-Format-Reason", "not_html"), nil)
	if page, err = newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Fatal(err)
	}
	if page.Format != "raw" || page.FormatReason != "not_html" {
		t.Errorf("format %q, reason %q, want raw, not_html", page.Format, page.FormatReason)
	}
}

func TestOtherStatusIsAPIKind(t *testing.T) {
	srv, _ := fakeService(t, 409, http.Header{"X-Dd-Answered-By": {"double-router"}}, []byte(`{"code":"conflict","error":"conflict","requestId":"x"}`))
	_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
	var e *doublecrawl.Error
	if !errors.As(err, &e) || e.Kind != doublecrawl.KindAPI || !errors.Is(err, doublecrawl.ErrAPI) {
		t.Errorf("want KindAPI, got %v", err)
	}
}

func TestFetchTimeoutIsConnectionError(t *testing.T) {
	srv, _ := sequence(t, answer{status: 200, header: delivered(), delay: 5 * time.Second})
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	_, err := newClient(t, srv).Fetch(ctx, "https://example.com/", nil)
	if !errors.Is(err, doublecrawl.ErrTimeout) || !errors.Is(err, doublecrawl.ErrConnection) {
		t.Errorf("want a timeout that is also a connection error, got %v", err)
	}
}

func TestHTTPClientTimeoutIgnored(t *testing.T) {
	srv, _ := sequence(t, answer{status: 200, header: delivered(), delay: 50 * time.Millisecond})
	c := newClient(t, srv, doublecrawl.WithHTTPClient(&http.Client{Timeout: time.Millisecond}))
	if _, err := c.Fetch(context.Background(), "https://example.com/", nil); err != nil {
		t.Errorf("the HTTP client's own timeout cut the call: %v", err)
	}
}

func TestFetchCancelDuringRetryWait(t *testing.T) {
	srv, _ := sequence(t, internalError(), deliveredAnswer())
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(200*time.Millisecond, cancel)
	_, err := newClient(t, srv).Fetch(ctx, "https://example.com/", nil)
	if !errors.Is(err, context.Canceled) || !errors.Is(err, doublecrawl.ErrConnection) {
		t.Errorf("want a cancelled connection error, got %v", err)
	}
}

func TestVersionMatchesChangelog(t *testing.T) {
	raw, err := os.ReadFile("CHANGELOG.md")
	if err != nil {
		t.Fatal(err)
	}
	heading := regexp.MustCompile(`(?m)^## \[?(\d+\.\d+\.\d+)`).FindSubmatch(raw)
	if heading == nil || string(heading[1]) != doublecrawl.Version {
		t.Errorf("first CHANGELOG heading %q, Version %q", heading, doublecrawl.Version)
	}
}

func TestKeysTrimmed(t *testing.T) {
	t.Setenv("DOUBLECRAWL_API_KEY", " ddr_from_env\n")
	for given, want := range map[string]string{" ddr_given\t": "Bearer ddr_given", "  ": "Bearer ddr_from_env"} {
		srv, rec := fakeService(t, 200, delivered(), nil)
		if _, err := newClient(t, srv, doublecrawl.WithAPIKey(given)).Fetch(context.Background(), "https://example.com/", nil); err != nil {
			t.Fatal(err)
		}
		if got := rec.get().header.Get("Authorization"); got != want {
			t.Errorf("key %q: Authorization %q, want %q", given, got, want)
		}
	}
}

func TestOutOfRangeRetryAfterIgnored(t *testing.T) {
	for _, header := range []http.Header{
		{"Retry-After": {"-5"}},
		{"Retry-After": {"9223372036854775807"}},
		{"X-Dd-Retry-After-Ms": {"-5"}},
		{"X-Dd-Retry-After-Ms": {"9223372036854775807"}},
	} {
		header.Set("X-Dd-Answered-By", "double-router")
		srv, _ := fakeService(t, 429, header, []byte(`{"code":"rate_limited","error":"slow down","requestId":"x"}`))
		_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
		var e *doublecrawl.Error
		if !errors.As(err, &e) || e.Kind != doublecrawl.KindRateLimit || e.RetryAfter != nil {
			t.Errorf("%v: want rate limit without retry after, got %v", header, err)
		}
	}
}

func TestKeyWithControlCharacterConfigurationError(t *testing.T) {
	for _, key := range []string{"ddr_secret\x01x", "ddr_secret\tx", "ddr_secret\x7fx"} {
		for name, opt := range map[string]doublecrawl.Option{"api key": doublecrawl.WithAPIKey(key), "billing key": doublecrawl.WithBillingKey(key)} {
			_, err := doublecrawl.New(opt)
			if !errors.Is(err, doublecrawl.ErrConfiguration) {
				t.Errorf("%s %q: want configuration error, got %v", name, key, err)
			} else if strings.Contains(err.Error(), "secret") {
				t.Errorf("%s %q: message shows the key: %v", name, key, err)
			}
		}
	}
	t.Setenv("DOUBLECRAWL_BILLING_KEY", "dcb_secret\x01x")
	if _, err := doublecrawl.New(); !errors.Is(err, doublecrawl.ErrConfiguration) || strings.Contains(err.Error(), "secret") {
		t.Errorf("billing key from the environment: want configuration error without the key, got %v", err)
	}
}
