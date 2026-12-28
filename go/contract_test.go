package doublecrawl_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"os"
	"reflect"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

type contractCase struct {
	Name    string `json:"name"`
	Request struct {
		Method  string            `json:"method"`
		Path    string            `json:"path"`
		Token   bool              `json:"token"`
		Headers map[string]string `json:"headers"`
		Body    string            `json:"body"`
	} `json:"request"`
	Response struct {
		Status     int         `json:"status"`
		Headers    [][2]string `json:"headers"`
		BodyBase64 string      `json:"bodyBase64"`
	} `json:"response"`
	Expect struct {
		AnsweredBy    string  `json:"answeredBy"`
		RequestID     *string `json:"requestId"`
		TargetOutcome string  `json:"targetOutcome"`
		BodyText      *string `json:"bodyText"`
		Code          string  `json:"code"`
		SessionID     *string `json:"sessionId"`
		SessionState  *string `json:"sessionState"`
		FinalURL      *string `json:"finalUrl"`
		Redirects     *int    `json:"redirects"`
		RetryAfterMs  *int64  `json:"retryAfterMs"`
		Format        *string `json:"format"`
		FormatReason  *string `json:"formatReason"`
	} `json:"expect"`
}

var idPattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)

const testKey = "ddr_test_key_123"

// readContract reads a file of the repository's contract directory. The published
// module does not carry that directory, so its tests skip there.
func readContract(t *testing.T, name string) []byte {
	t.Helper()
	raw, err := os.ReadFile("../contract/" + name)
	if errors.Is(err, fs.ErrNotExist) {
		t.Skip("contract fixtures live in the repository, not in the module")
	}
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func loadCases(t *testing.T) []contractCase {
	t.Helper()
	raw := readContract(t, "fixtures.json")
	var fixtures struct {
		Cases []contractCase `json:"cases"`
	}
	if err := json.Unmarshal(raw, &fixtures); err != nil {
		t.Fatal(err)
	}
	return fixtures.Cases
}

// caseAnswer is the fake service's answer for c.
func caseAnswer(t *testing.T, c contractCase) answer {
	t.Helper()
	body, err := base64.StdEncoding.DecodeString(c.Response.BodyBase64)
	if err != nil {
		t.Fatal(err)
	}
	header := http.Header{}
	for _, h := range c.Response.Headers {
		header.Add(h[0], h[1])
	}
	return answer{status: c.Response.Status, header: header, body: body}
}

func TestContractReplay(t *testing.T) {
	ran := 0
	for _, c := range loadCases(t) {
		if c.Request.Path != "/request" || c.Request.Method != "POST" {
			continue
		}
		ran++
		t.Run(c.Name, func(t *testing.T) { replay(t, c) })
	}
	if ran == 0 {
		t.Fatal("no contract cases replayed")
	}
}

func replay(t *testing.T, c contractCase) {
	a := caseAnswer(t, c)
	responseBody := a.body
	srv, rec := fakeService(t, a.status, a.header, a.body)

	client, err := doublecrawl.New(doublecrawl.WithAPIKey(testKey), doublecrawl.WithBaseURL(srv.URL), doublecrawl.WithMaxRetries(0))
	if err != nil {
		t.Fatal(err)
	}

	target := "https://example.com/"
	opts := &doublecrawl.FetchOptions{}
	var caseBody map[string]any
	bodyIsTarget := json.Unmarshal([]byte(c.Request.Body), &caseBody) == nil && caseBody["expect"] == nil
	if bodyIsTarget {
		target = caseBody["url"].(string)
		opts.Method = caseBody["method"].(string)
		opts.Header = http.Header{}
		for name, values := range caseBody["headers"].(map[string]any) {
			for _, v := range values.([]any) {
				opts.Header[name] = append(opts.Header[name], v.(string))
			}
		}
	}
	// A format or content the SDK would refuse is left out, so the service's answer is replayed.
	format, _ := caseBody["format"].(string)
	content, _ := caseBody["content"].(string)
	formatValid := (format == "" || format == "raw" || format == "markdown") &&
		(content == "" || content == "full" || (content == "main" && format == "markdown"))
	if formatValid {
		opts.Format, opts.Content = format, content
	}
	idsValid := true
	if id := c.Request.Headers["X-DD-Request-Id"]; idPattern.MatchString(id) {
		opts.RequestID = id
	} else {
		idsValid = false
	}
	if sid, ok := c.Request.Headers["X-DD-Session-Id"]; ok {
		if idPattern.MatchString(sid) {
			opts.SessionID = sid
		} else {
			opts.SessionID = "replacement-session"
			idsValid = false
		}
	}

	page, err := client.Fetch(context.Background(), target, opts)

	if got := rec.get(); bodyIsTarget && idsValid && formatValid && c.Request.Token {
		var sent, want any
		if err := json.Unmarshal(got.body, &sent); err != nil {
			t.Fatalf("sent body is not JSON: %v", err)
		}
		_ = json.Unmarshal([]byte(c.Request.Body), &want)
		if !reflect.DeepEqual(sent, want) {
			t.Errorf("sent body %s, want %s", got.body, c.Request.Body)
		}
		if g := got.header.Get("X-DD-Request-Id"); g != c.Request.Headers["X-DD-Request-Id"] {
			t.Errorf("X-DD-Request-Id %q, want %q", g, c.Request.Headers["X-DD-Request-Id"])
		}
		if g := got.header.Get("X-DD-Session-Id"); g != c.Request.Headers["X-DD-Session-Id"] {
			t.Errorf("X-DD-Session-Id %q, want %q", g, c.Request.Headers["X-DD-Session-Id"])
		}
		if g := got.header.Get("Authorization"); g != "Bearer "+testKey {
			t.Errorf("Authorization %q", g)
		}
	}

	e := c.Expect
	var retryAfter *time.Duration
	var requestID string
	switch e.AnsweredBy {
	case "target":
		if err != nil {
			t.Fatalf("want page, got error %v", err)
		}
		if page.Outcome != e.TargetOutcome {
			t.Errorf("outcome %q, want %q", page.Outcome, e.TargetOutcome)
		}
		if enc := responseHeader(c, "Content-Encoding"); enc == "br" || enc == "zstd" {
			if !bytes.Equal(page.Body, responseBody) {
				t.Errorf("body %q, want the bytes as sent", page.Body)
			}
			if g := page.Header.Get("Content-Encoding"); g != enc {
				t.Errorf("Content-Encoding %q, want %q kept", g, enc)
			}
		} else if e.BodyText != nil && page.Text() != *e.BodyText {
			t.Errorf("text %q, want %q", page.Text(), *e.BodyText)
		}
		checkString(t, "session id", page.SessionID, e.SessionID)
		checkString(t, "session state", page.SessionState, e.SessionState)
		checkString(t, "final url", page.FinalURL, e.FinalURL)
		checkString(t, "format", page.Format, e.Format)
		checkString(t, "format reason", page.FormatReason, e.FormatReason)
		if e.Redirects != nil && (page.Redirects == nil || *page.Redirects != *e.Redirects) {
			t.Errorf("redirects %v, want %d", page.Redirects, *e.Redirects)
		}
		retryAfter, requestID = page.RetryAfter, page.RequestID
	case "double-router":
		var apiErr *doublecrawl.Error
		if !errors.As(err, &apiErr) {
			t.Fatalf("want *doublecrawl.Error, got %v (page %v)", err, page)
		}
		want, ok := expectedKind[statusCode{c.Response.Status, e.Code}]
		if !ok {
			t.Fatalf("no expected kind for status %d code %q", c.Response.Status, e.Code)
		}
		if apiErr.Kind != want {
			t.Errorf("kind %v, want %v", apiErr.Kind, want)
		}
		if !errors.Is(err, doublecrawl.ErrAPI) {
			t.Errorf("error is not ErrAPI")
		}
		if apiErr.Code != e.Code {
			t.Errorf("code %q, want %q", apiErr.Code, e.Code)
		}
		if apiErr.Status != c.Response.Status {
			t.Errorf("status %d, want %d", apiErr.Status, c.Response.Status)
		}
		retryAfter, requestID = apiErr.RetryAfter, apiErr.RequestID
	default:
		t.Fatalf("unknown answeredBy %q", e.AnsweredBy)
	}
	wantID := responseHeader(c, "X-DD-Request-Id")
	if e.RequestID != nil {
		wantID = *e.RequestID
	}
	if requestID == "" || requestID != wantID {
		t.Errorf("request id %q, want %q", requestID, wantID)
	}
	want := expectedRetryAfter(c)
	switch {
	case want == nil && retryAfter != nil:
		t.Errorf("retry after %v, want none", *retryAfter)
	case want != nil && (retryAfter == nil || *retryAfter != *want):
		t.Errorf("retry after %v, want %v", retryAfter, *want)
	}
}

// expectedRetryAfter is expect.retryAfterMs when given. Without it, a service answer
// yields its X-DD-Retry-After-Ms, else its Retry-After seconds; anything else yields none.
func expectedRetryAfter(c contractCase) *time.Duration {
	var d time.Duration
	if ms := c.Expect.RetryAfterMs; ms != nil {
		d = time.Duration(*ms) * time.Millisecond
		return &d
	}
	if c.Expect.AnsweredBy != "double-router" {
		return nil
	}
	if ms, err := strconv.ParseInt(responseHeader(c, "X-DD-Retry-After-Ms"), 10, 64); err == nil {
		d = time.Duration(ms) * time.Millisecond
		return &d
	}
	s, err := strconv.Atoi(responseHeader(c, "Retry-After"))
	if err != nil {
		return nil
	}
	d = time.Duration(s) * time.Second
	return &d
}

func responseHeader(c contractCase, name string) string {
	for _, h := range c.Response.Headers {
		if strings.EqualFold(h[0], name) {
			return h[1]
		}
	}
	return ""
}

func checkString(t *testing.T, what, got string, want *string) {
	t.Helper()
	if want != nil && got != *want {
		t.Errorf("%s %q, want %q", what, got, *want)
	}
}

type statusCode struct {
	status int
	code   string
}

// expectedKind maps every (status, code) pair in the fixtures to its error kind. It keeps
// 403 target_blocked for older routers, though the fixtures no longer carry it.
var expectedKind = map[statusCode]doublecrawl.Kind{
	{400, "invalid_request"}:           doublecrawl.KindBadRequest,
	{400, "target_not_allowed"}:        doublecrawl.KindBadRequest,
	{401, "unauthorized"}:              doublecrawl.KindAuthentication,
	{402, "cost_limit_exceeded"}:       doublecrawl.KindLimitReached,
	{402, "credits_exhausted"}:         doublecrawl.KindInsufficientCredits,
	{402, "key_limit_reached"}:         doublecrawl.KindLimitReached,
	{403, "requester_suspended"}:       doublecrawl.KindPermissionDenied,
	{403, "target_blocked"}:            doublecrawl.KindTargetBlocked,
	{413, "payload_too_large"}:         doublecrawl.KindBadRequest,
	{422, "no_route"}:                  doublecrawl.KindBadRequest,
	{429, "concurrency_limit_reached"}: doublecrawl.KindRateLimit,
	{429, "target_rate_limited"}:       doublecrawl.KindRateLimit,
	{500, "internal_error"}:            doublecrawl.KindServer,
	{502, "invalid_target_answer"}:     doublecrawl.KindServer,
	{502, "target_unreached"}:          doublecrawl.KindTargetUnreached,
	{502, "response_too_large"}:        doublecrawl.KindServer,
}
