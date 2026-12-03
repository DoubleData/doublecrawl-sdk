package doublecrawl

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net"
	"net/http"
	"os"
	"strings"
	"syscall"
	"testing"
)

type adviceRow struct {
	Name  string `json:"name"`
	Input struct {
		Transport *struct {
			Kind   string `json:"kind"`
			Status int    `json:"status"`
		} `json:"transport"`
		Service *struct {
			Status       int         `json:"status"`
			Code         string      `json:"code"`
			APIOutcome   string      `json:"apiOutcome"`
			SessionState string      `json:"sessionState"`
			Headers      [][2]string `json:"headers"`
		} `json:"service"`
		Target *struct {
			Status  int         `json:"status"`
			Headers [][2]string `json:"headers"`
		} `json:"target"`
	} `json:"input"`
	Advice struct {
		When string `json:"when"`
		Why  string `json:"why"`
	} `json:"advice"`
}

const adviceNoNode = "no router node usable"

// adviceExceptions are the rows of contract/retry-advice.json this SDK does not
// follow, each with why.
var adviceExceptions = map[string]string{
	adviceNoNode: "differs from contract: nothing was written, retried at once",
	"a refusal on the pin, session continued":                   "differs from client: a target's answer is returned as a page, never retried",
	"a relayed 429 on the pin, session continued":               "differs from client: a target's answer is returned as a page, never retried",
	"a confined request error, relayed as a refusal on the pin": "differs from client: a target's answer is returned as a page, never retried",
	"a refusal on the pin with a time: now carries none":        "differs from client: a target's answer is returned as a page, never retried",
}

// adviceAnswer is what the transport gives back for a row: an answer, or an error.
func adviceAnswer(row adviceRow) (*http.Response, error) {
	header := http.Header{}
	status := 0
	switch in := row.Input; {
	case in.Transport != nil:
		switch in.Transport.Kind {
		case "connect":
			return nil, &net.OpError{Op: "dial", Net: "tcp", Err: os.NewSyscallError("connect", syscall.ECONNREFUSED)}
		case "reset":
			return nil, &net.OpError{Op: "read", Net: "tcp", Err: os.NewSyscallError("read", syscall.ECONNRESET)}
		case "timeout":
			return nil, context.DeadlineExceeded
		case "aborted":
			return nil, context.Canceled // Do sees the cancelled ctx first
		}
		status = in.Transport.Status // not-api: an answer without X-DD-Answered-By
	case in.Service != nil:
		s := in.Service
		status = s.Status
		header.Set("X-DD-Answered-By", "double-router")
		if s.SessionState != "" {
			header.Set("X-DD-Session-State", s.SessionState)
		}
		if s.APIOutcome != "" {
			header.Set("X-DD-Api-Outcome", s.APIOutcome)
		}
		for _, h := range s.Headers {
			header.Add(h[0], h[1])
		}
		body, _ := json.Marshal(map[string]string{"code": s.Code})
		return &http.Response{StatusCode: status, Header: header, Body: io.NopCloser(strings.NewReader(string(body)))}, nil
	case in.Target != nil:
		status = in.Target.Status
		for _, h := range in.Target.Headers {
			header.Add(h[0], h[1])
		}
	}
	return &http.Response{StatusCode: status, Header: header, Body: http.NoBody}, nil
}

// TestRetryAdvice replays contract/retry-advice.json. The SDK retries only part of
// what the advice calls "now": a GET is retried exactly when the advice is "now"
// and not for a rotated session, a POST only on a refused connection or the
// service's untried-room 502.
func TestRetryAdvice(t *testing.T) {
	names := map[string]bool{}
	for _, row := range adviceRows(t) {
		names[row.Name] = true
		if _, ok := adviceExceptions[row.Name]; ok {
			continue
		}
		for _, method := range []string{"GET", "POST"} {
			refused := row.Input.Transport != nil && row.Input.Transport.Kind == "connect"
			want := row.Advice.When == "now" && row.Advice.Why != "session_rotated" || refused
			if method == "POST" {
				want = refused || row.Advice.Why == "untried_room"
			}
			if got := adviceRetried(t, row, method); got != want {
				t.Errorf("%s, %s: retried %v, want %v (advice %s/%s)", row.Name, method, got, want, row.Advice.When, row.Advice.Why)
			}
		}
	}
	for name := range adviceExceptions {
		if !names[name] {
			t.Errorf("exception %q names no row", name)
		}
	}
}

// TestRetryAdviceNoRouterNode: the allowlisted row is still advised "later"; the
// SDK sends it again at once for both methods.
func TestRetryAdviceNoRouterNode(t *testing.T) {
	for _, row := range adviceRows(t) {
		if row.Name != adviceNoNode {
			continue
		}
		if row.Input.Transport == nil || row.Input.Transport.Kind != "unavailable" || row.Input.Service != nil || row.Input.Target != nil {
			t.Fatalf("%s: input changed", row.Name)
		}
		if row.Advice.When != "later" || row.Advice.Why != "unavailable" {
			t.Fatalf("%s: advice %s/%s, want later/unavailable", row.Name, row.Advice.When, row.Advice.Why)
		}
		for _, method := range []string{"GET", "POST"} {
			if !adviceRetried(t, row, method) {
				t.Errorf("%s, %s: not retried", row.Name, method)
			}
		}
		return
	}
	t.Fatalf("no row %q", adviceNoNode)
}

func adviceRows(t *testing.T) []adviceRow {
	t.Helper()
	raw, err := os.ReadFile("../contract/retry-advice.json")
	if errors.Is(err, fs.ErrNotExist) {
		t.Skip("contract fixtures live in the repository, not in the module")
	}
	if err != nil {
		t.Fatal(err)
	}
	var file struct{ Rows []adviceRow }
	if err := json.Unmarshal(raw, &file); err != nil {
		t.Fatal(err)
	}
	return file.Rows
}

// adviceRetried sends one attempt that meets the row's answer and reports whether
// Fetch would send it again.
func adviceRetried(t *testing.T, row adviceRow, method string) bool {
	t.Helper()
	opts := []Option{WithAPIKey("ddr_test_key"), WithBaseURL("http://router.invalid"),
		WithHTTPClient(&http.Client{Transport: roundTripFunc(func(*http.Request) (*http.Response, error) { return adviceAnswer(row) })})}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if row.Input.Transport != nil {
		switch row.Input.Transport.Kind {
		case "aborted":
			cancel()
		case "unavailable":
			// The one node refuses; with the 90 s floor left there is no wait for it.
			refuse := func(context.Context, string, string) (net.Conn, error) {
				return nil, &net.OpError{Op: "dial", Net: "tcp", Err: os.NewSyscallError("connect", syscall.ECONNREFUSED)}
			}
			opts = append(opts, WithNodes("192.0.2.1"), WithHTTPClient(&http.Client{Transport: &http.Transport{DialContext: refuse}}))
			ctx, cancel = context.WithTimeout(context.Background(), minTimeout)
			defer cancel()
		}
	}
	c, err := New(opts...)
	if err != nil {
		t.Fatal(err)
	}
	payload, _ := json.Marshal(wireRequest{URL: "https://example.com/", Method: method})
	_, e := c.send(ctx, payload, "rid", "", true, nil)
	if row.Input.Transport != nil && row.Input.Transport.Kind == "unavailable" && (e == nil || e.Kind != KindUnavailable) {
		t.Fatalf("%s: got %v, want an unavailable error", row.Name, e)
	}
	// Fetch retries when retryFetch says so and the pause before it is not cut short.
	return e != nil && retryFetch(method, e) && ctx.Err() == nil
}
