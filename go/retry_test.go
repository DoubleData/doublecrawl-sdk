package doublecrawl_test

import (
	"context"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

// answer is one reply of a fake server, sent after delay; hangup closes the
// connection without an answer instead.
type answer struct {
	status int
	header http.Header
	body   []byte
	delay  time.Duration
	hangup bool
}

// seen is one call a fake server received.
type seen struct {
	url    *url.URL
	header http.Header
}

type calls struct {
	mu   sync.Mutex
	list []seen
}

func (c *calls) get() []seen {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]seen(nil), c.list...)
}

// ids lists the X-DD-Request-Id of every call.
func (c *calls) ids() []string {
	var ids []string
	for _, s := range c.get() {
		ids = append(ids, s.header.Get("X-DD-Request-Id"))
	}
	return ids
}

// sequence answers the n-th call with answers[n], repeating the last one.
func sequence(t *testing.T, answers ...answer) (*httptest.Server, *calls) {
	t.Helper()
	rec := &calls{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rec.mu.Lock()
		rec.list = append(rec.list, seen{r.URL, r.Header.Clone()})
		a := answers[min(len(rec.list), len(answers))-1]
		rec.mu.Unlock()
		select {
		case <-time.After(a.delay):
		case <-r.Context().Done():
			return
		}
		if a.hangup {
			conn, _, err := w.(http.Hijacker).Hijack()
			if err == nil {
				_ = conn.Close()
			}
			return
		}
		for name, values := range a.header {
			w.Header()[name] = values
		}
		w.WriteHeader(a.status)
		_, _ = w.Write(a.body)
	}))
	t.Cleanup(srv.Close)
	return srv, rec
}

func internalError() answer {
	return answer{
		status: 500,
		header: http.Header{"X-Dd-Answered-By": {"double-router"}},
		body:   []byte(`{"code":"internal_error","error":"internal error","requestId":"x"}`),
	}
}

func deliveredAnswer() answer { return answer{status: 200, header: delivered(), body: []byte("ok")} }

func TestRetryInternalErrorGetOnce(t *testing.T) {
	for _, method := range []string{"GET", "HEAD"} {
		srv, rec := sequence(t, internalError(), deliveredAnswer())
		page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Method: method, RequestID: "rid"})
		if err != nil {
			t.Fatalf("%s: %v", method, err)
		}
		if page.Status != 200 {
			t.Errorf("%s: status %d", method, page.Status)
		}
		if ids := rec.ids(); strings.Join(ids, " ") != "rid rid.r1" {
			t.Errorf("%s: request ids %v, want [rid rid.r1]", method, ids)
		}
	}
}

func TestRetryAnyService500Get(t *testing.T) {
	for _, body := range []string{`{"code":"unknown"}`, `{"code":"something_new"}`, `not json`} {
		first := internalError()
		first.body = []byte(body)
		srv, rec := sequence(t, first, deliveredAnswer())
		if _, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil); err != nil {
			t.Errorf("%s: %v", body, err)
		}
		if n := len(rec.ids()); n != 2 {
			t.Errorf("%s: %d requests, want 2", body, n)
		}
	}
}

func TestNoRetryInternalErrorPost(t *testing.T) {
	srv, rec := sequence(t, internalError(), deliveredAnswer())
	_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Method: "POST"})
	if !errors.Is(err, doublecrawl.ErrServer) {
		t.Errorf("want server error, got %v", err)
	}
	if n := len(rec.ids()); n != 1 {
		t.Errorf("%d requests, want 1", n)
	}
}

func TestNoRetryRotatedSession(t *testing.T) {
	rotated := internalError()
	rotated.header = http.Header{"X-Dd-Answered-By": {"double-router"}, "X-Dd-Session-State": {"rotated"}}
	untried := answer{
		status: 502,
		header: http.Header{"X-Dd-Answered-By": {"double-router"}, "X-Dd-Session-State": {"rotated"}, "X-Dd-Retry-After-Ms": {"0"}},
		body:   []byte(`{"code":"target_unreached"}`),
	}
	for name, first := range map[string]answer{"500 internal_error": rotated, "502 with X-DD-Retry-After-Ms 0": untried} {
		for _, method := range []string{"GET", "POST"} {
			srv, rec := sequence(t, first, deliveredAnswer())
			_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Method: method, SessionID: "s1"})
			if !errors.Is(err, doublecrawl.ErrAPI) {
				t.Errorf("%s, %s: want API error, got %v", name, method, err)
			}
			if n := len(rec.ids()); n != 1 {
				t.Errorf("%s, %s: %d requests, want 1", name, method, n)
			}
		}
	}
}

func TestRetryTargetUnreachedNow(t *testing.T) {
	ran := 0
	for _, c := range loadCases(t) {
		if !strings.HasPrefix(c.Name, "now:") {
			continue
		}
		ran++
		srv, rec := sequence(t, caseAnswer(t, c), deliveredAnswer())
		page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Method: "POST"})
		if err != nil || page.Outcome != "delivered" {
			t.Errorf("%s: want delivered page, got %v", c.Name, err)
		}
		if n := len(rec.ids()); n != 2 {
			t.Errorf("%s: %d requests, want 2", c.Name, n)
		}
	}
	if ran == 0 {
		t.Fatal("no now: case in the fixtures")
	}
}

func TestNoRetryLaterCases(t *testing.T) {
	ran := 0
	for _, c := range loadCases(t) {
		if !strings.HasPrefix(c.Name, "later:") {
			continue
		}
		ran++
		srv, rec := sequence(t, caseAnswer(t, c), deliveredAnswer())
		page, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", nil)
		if n := len(rec.ids()); n != 1 {
			t.Errorf("%s: %d requests, want 1", c.Name, n)
		}
		var got *time.Duration
		var e *doublecrawl.Error
		switch {
		case errors.As(err, &e):
			got = e.RetryAfter
		case err == nil:
			got = page.RetryAfter
		default:
			t.Fatalf("%s: %v", c.Name, err)
		}
		if want := expectedRetryAfter(c); got == nil || want == nil || *got != *want {
			t.Errorf("%s: retry after %v, want %v", c.Name, got, want)
		}
	}
	if ran == 0 {
		t.Fatal("no later: case in the fixtures")
	}
}

// countingTransport counts the calls that reach the network.
type countingTransport struct{ calls atomic.Int32 }

func (c *countingTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	c.calls.Add(1)
	return http.DefaultTransport.RoundTrip(r)
}

func TestRetryConnectionRefused(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	closedURL := "http://" + ln.Addr().String()
	_ = ln.Close()
	transport := &countingTransport{}
	c, err := doublecrawl.New(doublecrawl.WithAPIKey(testKey), doublecrawl.WithBaseURL(closedURL),
		doublecrawl.WithMaxRetries(2), doublecrawl.WithHTTPClient(&http.Client{Transport: transport}))
	if err != nil {
		t.Fatal(err)
	}
	_, err = c.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Method: "POST", RequestID: "rid"})
	var e *doublecrawl.Error
	if !errors.As(err, &e) || !errors.Is(err, doublecrawl.ErrConnection) || e.RequestID != "rid.r2" {
		t.Errorf("want connection error with request id rid.r2, got %v", err)
	}
	if n := transport.calls.Load(); n != 3 {
		t.Errorf("%d attempts, want 3", n)
	}
}

func TestNoRetryWhenUnderFloor(t *testing.T) {
	slow := internalError()
	slow.delay = 6 * time.Second
	srv, rec := sequence(t, slow, deliveredAnswer())
	_, err := newClient(t, srv, doublecrawl.WithTimeout(95*time.Second)).Fetch(context.Background(), "https://example.com/", nil)
	if !errors.Is(err, doublecrawl.ErrServer) {
		t.Errorf("want server error, got %v", err)
	}
	if n := len(rec.ids()); n != 1 {
		t.Errorf("%d requests, want 1", n)
	}
}

func TestRetryIDCutTo128(t *testing.T) {
	srv, rec := sequence(t, internalError(), deliveredAnswer())
	base := strings.Repeat("a", 128)
	if _, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{RequestID: base}); err != nil {
		t.Fatal(err)
	}
	ids := rec.ids()
	if len(ids) != 2 || ids[0] != base || len(ids[1]) > 128 || !strings.HasSuffix(ids[1], ".r1") {
		t.Errorf("request ids %v", ids)
	}
}

func TestNoRetryBareRetryAfterZero(t *testing.T) {
	srv, rec := sequence(t, answer{
		status: 502,
		header: http.Header{"X-Dd-Answered-By": {"double-router"}, "Retry-After": {"0"}},
		body:   []byte(`{"code":"target_unreached","error":"unreached","requestId":"x"}`),
	}, deliveredAnswer())
	_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Method: "POST"})
	if !errors.Is(err, doublecrawl.ErrTargetUnreached) {
		t.Errorf("want target unreached, got %v", err)
	}
	if n := len(rec.ids()); n != 1 {
		t.Errorf("%d requests, want 1", n)
	}
}

// TestRetryUnansweredIdempotentOnly pins the GET/HEAD guard on failures that may
// have reached the target.
func TestRetryUnansweredIdempotentOnly(t *testing.T) {
	for name, first := range map[string]answer{
		"503 without X-DD-Answered-By": {status: 503, body: []byte("bad gateway")},
		"reset":                        {hangup: true},
	} {
		for method, want := range map[string]int{"POST": 1, "GET": 2, "HEAD": 2} {
			srv, rec := sequence(t, first, deliveredAnswer())
			_, err := newClient(t, srv).Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{Method: method})
			if n := len(rec.ids()); n != want {
				t.Errorf("%s, %s: %d requests, want %d", name, method, n, want)
			}
			if want == 1 && !errors.Is(err, doublecrawl.ErrConnection) {
				t.Errorf("%s, %s: want connection error, got %v", name, method, err)
			}
		}
	}
}

// failFirst fails its first call with err and passes the rest to next.
type failFirst struct {
	err   error
	next  http.RoundTripper
	calls atomic.Int32
}

func (f *failFirst) RoundTrip(r *http.Request) (*http.Response, error) {
	if f.calls.Add(1) == 1 {
		return nil, f.err
	}
	return f.next.RoundTrip(r)
}

func TestRetryNonNetworkTransportFailureGet(t *testing.T) {
	srv, _ := sequence(t, deliveredAnswer())
	transport := &failFirst{err: errors.New("http2: client connection lost"), next: http.DefaultTransport}
	page, err := newClient(t, srv, doublecrawl.WithHTTPClient(&http.Client{Transport: transport})).
		Fetch(context.Background(), "https://example.com/", nil)
	if err != nil || page.Text() != "ok" {
		t.Errorf("want delivered page, got %v", err)
	}
	if n := transport.calls.Load(); n != 2 {
		t.Errorf("%d attempts, want 2", n)
	}
}

func TestNoRetryCertificateError(t *testing.T) {
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	srv.Config.ErrorLog = log.New(io.Discard, "", 0)
	srv.StartTLS()
	t.Cleanup(srv.Close)
	transport := &countingTransport{}
	_, err := newClient(t, srv, doublecrawl.WithHTTPClient(&http.Client{Transport: transport})).
		Fetch(context.Background(), "https://example.com/", nil)
	if !errors.Is(err, doublecrawl.ErrConnection) {
		t.Errorf("want connection error, got %v", err)
	}
	if n := transport.calls.Load(); n != 1 {
		t.Errorf("%d attempts, want 1", n)
	}
}

func TestNoRetrySchemeMismatch(t *testing.T) {
	srv, _ := sequence(t, deliveredAnswer())
	transport := &countingTransport{}
	_, err := newClient(t, srv, doublecrawl.WithBaseURL(strings.Replace(srv.URL, "http://", "https://", 1)),
		doublecrawl.WithHTTPClient(&http.Client{Transport: transport})).Fetch(context.Background(), "https://example.com/", nil)
	if !errors.Is(err, doublecrawl.ErrConnection) || !errors.Is(err, http.ErrSchemeMismatch) {
		t.Errorf("want connection error from a scheme mismatch, got %v", err)
	}
	if n := transport.calls.Load(); n != 1 {
		t.Errorf("%d attempts, want 1", n)
	}
}
