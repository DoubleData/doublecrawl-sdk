package doublecrawl

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

const (
	nodeA = "10.0.0.1"
	nodeB = "10.0.0.2"
	nodeC = "10.0.0.3"
)

// t0 is the fake clock's start.
var t0 = time.UnixMilli(1_000_000)

// fakeClock is a clock whose timers fire only when a test advances it.
type fakeClock struct {
	mu     sync.Mutex
	t      time.Time
	next   int
	timers map[int]fakeTimer
}

type fakeTimer struct {
	at time.Time
	f  func()
}

func newFakeClock() *fakeClock { return &fakeClock{t: t0, timers: map[int]fakeTimer{}} }

func (c *fakeClock) now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *fakeClock) afterFunc(d time.Duration, f func()) func() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.next++
	id := c.next
	c.timers[id] = fakeTimer{c.t.Add(d), f}
	return func() bool {
		c.mu.Lock()
		defer c.mu.Unlock()
		_, ok := c.timers[id]
		delete(c.timers, id)
		return ok
	}
}

// advance moves the clock by d, firing the timers due on the way in order.
func (c *fakeClock) advance(d time.Duration) {
	c.mu.Lock()
	target := c.t.Add(d)
	for {
		id, first := 0, fakeTimer{}
		for i, tm := range c.timers {
			if !tm.at.After(target) && (id == 0 || tm.at.Before(first.at) || tm.at.Equal(first.at) && i < id) {
				id, first = i, tm
			}
		}
		if id == 0 {
			c.t = target
			c.mu.Unlock()
			return
		}
		delete(c.timers, id)
		c.t = first.at
		c.mu.Unlock()
		first.f()
		c.mu.Lock()
	}
}

func (c *fakeClock) pending() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return len(c.timers)
}

// eventually fails the test unless cond holds within a second of real time.
func eventually(t *testing.T, what string, cond func() bool) {
	t.Helper()
	for end := time.Now().Add(time.Second); !cond(); time.Sleep(time.Millisecond) {
		if time.Now().After(end) {
			t.Fatalf("timed out waiting for %s", what)
		}
	}
}

// still fails the test when cond stops holding within a short real-time while.
func still(t *testing.T, what string, cond func() bool) {
	t.Helper()
	for end := time.Now().Add(30 * time.Millisecond); time.Now().Before(end); time.Sleep(time.Millisecond) {
		if !cond() {
			t.Fatalf("%s no longer holds", what)
		}
	}
}

func fail(kind string) *Error {
	if kind == failureTimeout {
		return &Error{Kind: KindTimeout, Message: kind, failure: kind}
	}
	return &Error{Kind: KindConnection, Message: kind, failure: kind}
}

// fakeAttempt answers 200 from every node unless plan returns a failure kind for
// the n-th attempt (0-based) to ip.
type fakeAttempt struct {
	mu    sync.Mutex
	tried []string
	plan  func(ip string, n int) string
}

func (f *fakeAttempt) attempt(ip string) (*answer, *Error) {
	f.mu.Lock()
	f.tried = append(f.tried, ip)
	n := len(f.tried) - 1
	f.mu.Unlock()
	if f.plan != nil {
		if kind := f.plan(ip, n); kind != "" {
			return nil, fail(kind)
		}
	}
	return &answer{resp: &http.Response{StatusCode: 200, Header: http.Header{"Ip": {ip}}}}, nil
}

func (f *fakeAttempt) got() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return slices.Clone(f.tried)
}

func (f *fakeAttempt) count() int { return len(f.got()) }

func testRoute(clock *fakeClock, o routeOptions) *route {
	if o.host == "" {
		o.host = "api.test"
	}
	if o.fixed == nil && o.lookup == nil {
		o.fixed = []string{nodeA, nodeB, nodeC}
	}
	o.now, o.afterFunc = clock.now, clock.afterFunc
	return newRoute(o)
}

func callFor(clock *fakeClock, session string) routeCall {
	return routeCall{sessionID: session, deadline: clock.now().Add(95 * time.Second), firstSend: true, requestID: "rid"}
}

// rendezvousFirst returns the order a session tries ips in.
func rendezvousFirst(session string, ips ...string) []string {
	if len(ips) == 0 {
		ips = []string{nodeA, nodeB, nodeC}
	}
	return arrange(slices.Clone(ips), &session)
}

// sessionOn returns a session whose first node among ips is ip.
func sessionOn(ip string, ips ...string) string {
	for i := 0; ; i++ {
		if s := fmt.Sprint(i); rendezvousFirst(s, ips...)[0] == ip {
			return s
		}
	}
}

type result struct {
	a   *answer
	err *Error
}

func goSend(ctx context.Context, r *route, call routeCall, f *fakeAttempt) chan result {
	out := make(chan result, 1)
	go func() {
		a, err := r.send(ctx, call, f.attempt)
		out <- result{a, err}
	}()
	return out
}

func receive(t *testing.T, ch chan result) result {
	t.Helper()
	select {
	case r := <-ch:
		return r
	case <-time.After(2 * time.Second):
		t.Fatal("the call did not end")
		return result{}
	}
}

func ipOf(a *answer) string { return a.resp.Header.Get("Ip") }

func TestRouteS1SessionPinsANode(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{})
	f := &fakeAttempt{}
	for range 5 {
		if _, err := r.send(context.Background(), callFor(clock, "abc"), f.attempt); err != nil {
			t.Fatal(err)
		}
	}
	first := rendezvousFirst("abc")[0]
	if got := f.got(); !slices.Equal(got, []string{first, first, first, first, first}) {
		t.Errorf("tried %v, want %s every time", got, first)
	}
}

// S2 refused connect, S3 connect timeout, S4 TLS handshake failure: all are connect failures.
func TestRouteS2S3S4ConnectFailsOver(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{})
	order := rendezvousFirst("abc")
	f := &fakeAttempt{plan: func(ip string, _ int) string {
		if ip == order[0] {
			return failureConnect
		}
		return ""
	}}
	a, err := r.send(context.Background(), callFor(clock, "abc"), f.attempt)
	if err != nil || ipOf(a) != order[1] {
		t.Fatalf("got %v %v, want an answer from %s", a, err, order[1])
	}
	if _, err := r.send(context.Background(), callFor(clock, "abc"), f.attempt); err != nil {
		t.Fatal(err)
	}
	if got := f.got(); !slices.Equal(got, []string{order[0], order[1], order[1]}) {
		t.Errorf("tried %v", got)
	}
}

func TestRouteS5ResetGoesToTheRetryPolicy(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{})
	order := rendezvousFirst("abc")
	f := &fakeAttempt{plan: func(_ string, n int) string {
		if n == 0 {
			return failureReset
		}
		return ""
	}}
	if _, err := r.send(context.Background(), callFor(clock, "abc"), f.attempt); err == nil || err.failure != failureReset {
		t.Fatalf("got %v, want the reset", err)
	}
	if got := f.got(); !slices.Equal(got, order[:1]) {
		t.Fatalf("tried %v, want no failover", got)
	}
	if _, err := r.send(context.Background(), callFor(clock, "abc"), f.attempt); err != nil {
		t.Fatal(err)
	}
	if got := f.got(); got[1] != order[1] {
		t.Errorf("tried %v, want the ejected node left out", got)
	}
}

func TestRouteS6BlackHoleWindow(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA, nodeB}})
	onA, onB := sessionOn(nodeA, nodeA, nodeB), sessionOn(nodeB, nodeA, nodeB)
	f := &fakeAttempt{plan: func(_ string, n int) string {
		if n == 1 || n == 3 {
			return failureTimeout
		}
		return ""
	}}
	call := func(session string) *Error {
		_, err := r.send(context.Background(), callFor(clock, session), f.attempt)
		return err
	}
	_ = call(onB)
	if err := call(onA); err == nil || err.Kind != KindTimeout {
		t.Fatalf("got %v, want the timeout", err)
	}
	_ = call(onA) // A is a black hole: to B
	clock.advance(9 * time.Second)
	if err := call(onB); err == nil || err.Kind != KindTimeout {
		t.Fatalf("got %v, want the timeout", err)
	}
	_ = call(onB) // B succeeded 9 s before: still used
	if got := f.got(); !slices.Equal(got, []string{nodeB, nodeA, nodeB, nodeB, nodeB}) {
		t.Errorf("tried %v", got)
	}
}

func TestRouteS7AnyHTTPAnswerIsASuccess(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA, nodeB}})
	status := map[string]int{nodeA: 200, nodeB: 502}
	answers := func(ip string) (*answer, *Error) { return &answer{resp: &http.Response{StatusCode: status[ip]}}, nil }
	timeout := func(string) (*answer, *Error) { return nil, fail(failureTimeout) }
	onA, onB := sessionOn(nodeA, nodeA, nodeB), sessionOn(nodeB, nodeA, nodeB)
	for _, session := range []string{onA, onB} {
		if _, err := r.send(context.Background(), callFor(clock, session), answers); err != nil {
			t.Fatal(err)
		}
	}
	// Both succeeded: a timeout within 10 s ejects neither.
	clock.advance(5 * time.Second)
	for _, session := range []string{onA, onB} {
		_, _ = r.send(context.Background(), callFor(clock, session), timeout)
	}
	for ip, session := range map[string]string{nodeA: onA, nodeB: onB} {
		a, err := r.send(context.Background(), callFor(clock, session), answers)
		if err != nil || a.resp.StatusCode != status[ip] {
			t.Errorf("session on %s: got %v %v", ip, a, err)
		}
	}
}

func TestRouteS8QueueUntilABackoffEnds(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA, nodeB}})
	f := &fakeAttempt{plan: func(string, int) string {
		if clock.now().Before(t0.Add(5 * time.Second)) {
			return failureConnect
		}
		return ""
	}}
	// The default 95 s timeout leaves under 5 s for the queue: a longer one.
	call := callFor(clock, "")
	call.deadline = t0.Add(200 * time.Second)
	out := goSend(context.Background(), r, call, f)
	eventually(t, "two attempts and a queued call", func() bool { return f.count() == 2 && clock.pending() == 2 })
	clock.advance(4999 * time.Millisecond)
	still(t, "two attempts", func() bool { return f.count() == 2 })
	clock.advance(time.Millisecond)
	if res := receive(t, out); res.err != nil {
		t.Fatal(res.err)
	}
	if n := f.count(); n != 3 {
		t.Errorf("%d attempts, want 3", n)
	}
}

func TestRouteS9QueueFull(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA}})
	var refuse atomic.Bool
	refuse.Store(true)
	f := &fakeAttempt{plan: func(string, int) string {
		if refuse.Load() {
			return failureConnect
		}
		return ""
	}}
	waiting := make([]chan result, queueMax)
	for i := range waiting {
		waiting[i] = goSend(context.Background(), r, callFor(clock, ""), f)
	}
	eventually(t, "a full queue", func() bool {
		r.mu.Lock()
		defer r.mu.Unlock()
		return r.waiting == queueMax
	})
	_, err := r.send(context.Background(), callFor(clock, ""), f.attempt)
	if err == nil || err.Kind != KindUnavailable || err.Message != "could not connect to api.test: 1000 calls already wait for one; retry later" {
		t.Fatalf("got %v, want unavailable at once", err)
	}
	if !errors.Is(err, ErrConnection) || !errors.Is(err, ErrUnavailable) {
		t.Errorf("%v does not match ErrConnection and ErrUnavailable", err)
	}
	refuse.Store(false)
	clock.advance(5 * time.Second)
	for _, w := range waiting {
		if res := receive(t, w); res.err != nil {
			t.Fatal(res.err)
		}
	}
}

func TestRouteS10WaitRunsOutConnectEjectedTriedAgain(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA, nodeB}})
	f := &fakeAttempt{plan: func(_ string, n int) string {
		if n < 6 {
			return failureConnect
		}
		return ""
	}}
	call := callFor(clock, "")
	call.deadline = t0.Add(200 * time.Second)
	out := goSend(context.Background(), r, call, f)
	queued := func(n int) func() bool { return func() bool { return f.count() == n && clock.pending() == 2 } }
	eventually(t, "two attempts", queued(2))
	clock.advance(5 * time.Second) // the 5 s backoff ends; both fail again: 10 s
	eventually(t, "four attempts", queued(4))
	clock.advance(10 * time.Second) // both fail again: 20 s, longer than the wait
	eventually(t, "six attempts", queued(6))
	clock.advance(9999 * time.Millisecond)
	still(t, "six attempts", func() bool { return f.count() == 6 })
	clock.advance(time.Millisecond) // the 10 s wait runs out, the backoffs still run
	if res := receive(t, out); res.err != nil {
		t.Fatal(res.err)
	}
	if n := f.count(); n != 7 {
		t.Errorf("%d attempts, want 7", n)
	}
}

func TestRouteS11WaitCannotStartUnderTheFloor(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA, nodeB}})
	f := &fakeAttempt{plan: func(string, int) string { return failureConnect }}
	call := callFor(clock, "")
	call.deadline = t0.Add(90_040 * time.Millisecond)
	_, err := r.send(context.Background(), call, f.attempt)
	if err == nil || err.Kind != KindUnavailable {
		t.Fatalf("got %v, want unavailable", err)
	}
	var cause *Error
	if !errors.As(err.Unwrap(), &cause) || cause.failure != failureConnect {
		t.Errorf("cause %v, want the last connect failure", err.Unwrap())
	}
	if n := f.count(); n != 2 {
		t.Errorf("%d attempts, want 2", n)
	}
}

func TestRouteS12NoDNSAnswerGoesByHostname(t *testing.T) {
	clock := newFakeClock()
	var lookups atomic.Int32
	r := testRoute(clock, routeOptions{lookup: func(string) []string { lookups.Add(1); return nil }})
	f := &fakeAttempt{}
	send := func() {
		t.Helper()
		if _, err := r.send(context.Background(), callFor(clock, ""), f.attempt); err != nil {
			t.Fatal(err)
		}
		<-r.nodes.refresh(false) // let a refresh the call started end
	}
	send()
	send()
	if n := lookups.Load(); n != 1 {
		t.Fatalf("%d lookups, want 1", n)
	}
	clock.advance(4999 * time.Millisecond)
	send()
	if n := lookups.Load(); n != 1 {
		t.Fatalf("%d lookups at 4.999 s, want 1", n)
	}
	clock.advance(time.Millisecond)
	send()
	eventually(t, "a second lookup", func() bool { return lookups.Load() == 2 })
	if got := f.got(); !slices.Equal(got, []string{"", "", "", ""}) {
		t.Errorf("tried %q, want by hostname every time", got)
	}
}

func TestRouteS13NodesNotServed(t *testing.T) {
	clock := newFakeClock()
	var lookups, asks atomic.Int32
	r := testRoute(clock, routeOptions{
		lookup:     func(string) []string { lookups.Add(1); return []string{nodeA, nodeB} },
		fetchNodes: func(string) ([]string, bool, bool) { asks.Add(1); return nil, true, true },
	})
	f := &fakeAttempt{plan: func(_ string, n int) string {
		if n == 1 || n == 2 {
			return failureReset
		}
		return ""
	}}
	call := func() {
		_, _ = r.send(context.Background(), callFor(clock, "abc"), f.attempt)
		<-r.nodes.refresh(false)
	}
	counts := func(wantAsks, wantLookups int32) {
		t.Helper()
		if a, l := asks.Load(), lookups.Load(); a != wantAsks || l != wantLookups {
			t.Fatalf("at %v: %d asks, %d lookups; want %d, %d", clock.now().Sub(t0), a, l, wantAsks, wantLookups)
		}
	}
	call()
	counts(0, 1)
	clock.advance(time.Second)
	call() // reset: the first node is ejected until 6 s
	clock.advance(4 * time.Second)
	call() // urgent refresh at 5 s: /nodes is not served, DNS is read; the second node is ejected until 10 s
	counts(1, 2)
	clock.advance(4 * time.Second)
	call() // a node is ejected, but /nodes is not served: no faster than 30 s
	counts(1, 2)
	clock.advance(26 * time.Second)
	call()
	counts(2, 3)
	for _, ip := range f.got() {
		if ip != nodeA && ip != nodeB {
			t.Errorf("tried %q", ip)
		}
	}
}

func TestRouteS14NodesBecomesTheSource(t *testing.T) {
	clock := newFakeClock()
	var lookups atomic.Int32
	var mu sync.Mutex
	answers := [][]string{{nodeA, nodeB, nodeC}, {nodeB, nodeC}, {nodeB, nodeC}, {nodeB, nodeC}}
	r := testRoute(clock, routeOptions{
		lookup: func(string) []string { lookups.Add(1); return []string{nodeA} },
		fetchNodes: func(string) ([]string, bool, bool) {
			mu.Lock()
			defer mu.Unlock()
			if len(answers) == 0 {
				return []string{nodeB, nodeC}, false, true
			}
			next := answers[0]
			answers = answers[1:]
			return next, false, true
		},
	})
	f := &fakeAttempt{}
	onA := sessionOn(nodeA)
	var notOnA string
	for i := 0; notOnA == ""; i++ {
		if s := fmt.Sprint(i); rendezvousFirst(s)[0] != nodeA {
			notOnA = s
		}
	}
	send := func(session string) {
		t.Helper()
		if _, err := r.send(context.Background(), callFor(clock, session), f.attempt); err != nil {
			t.Fatal(err)
		}
		<-r.nodes.refresh(false)
	}
	send(notOnA)
	for range 4 {
		clock.advance(30 * time.Second)
		send(onA)
	}
	if n := lookups.Load(); n != 1 {
		t.Errorf("%d lookups, want 1", n)
	}
	send(notOnA)
	// A was in the set until its 3rd absence, then left.
	want := []string{nodeA, nodeA, nodeA, nodeA, nodeA, rendezvousFirst(notOnA, nodeB, nodeC)[0]}
	if got := f.got(); !slices.Equal(got, want) {
		t.Errorf("tried %v, want %v", got, want)
	}
}

func TestRouteS15NodesAnswerEndsAConnectEjection(t *testing.T) {
	clock := newFakeClock()
	var asked atomic.Value
	r := testRoute(clock, routeOptions{
		lookup:     func(string) []string { return []string{nodeA} },
		fetchNodes: func(ip string) ([]string, bool, bool) { asked.Store(ip); return []string{nodeA}, false, true },
	})
	f := &fakeAttempt{plan: func(_ string, n int) string {
		if n == 1 {
			return failureConnect
		}
		return ""
	}}
	if _, err := r.send(context.Background(), callFor(clock, ""), f.attempt); err != nil {
		t.Fatal(err)
	}
	<-r.nodes.refresh(false)
	clock.advance(3 * time.Second)
	queued := goSend(context.Background(), r, callFor(clock, ""), f) // A is ejected until 8 s
	eventually(t, "a queued call", func() bool { return f.count() == 2 && clock.pending() == 2 })
	clock.advance(2 * time.Second)
	second := goSend(context.Background(), r, callFor(clock, ""), f) // at 5 s: the urgent refresh asks A
	for _, ch := range []chan result{queued, second} {
		if res := receive(t, ch); res.err != nil || ipOf(res.a) != nodeA {
			t.Fatalf("got %v %v, want an answer from A", res.a, res.err)
		}
	}
	if ip, _ := asked.Load().(string); ip != nodeA {
		t.Errorf("asked %q, want A", ip)
	}
	if d := clock.now().Sub(t0); d != 5*time.Second {
		t.Errorf("released at %v, want 5 s", d)
	}
}

func TestRouteS16NoFailoverUnderTheFloor(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{})
	f := &fakeAttempt{plan: func(string, int) string { return failureConnect }}
	call := callFor(clock, "")
	call.deadline = t0.Add(89 * time.Second)
	_, err := r.send(context.Background(), call, f.attempt)
	var cause *Error
	if err == nil || err.Kind != KindUnavailable || !errors.As(err.Unwrap(), &cause) || cause.failure != failureConnect {
		t.Fatalf("got %v, want unavailable caused by the connect failure", err)
	}
	if n := f.count(); n != 1 {
		t.Fatalf("%d attempts, want 1 (the exempt first send)", n)
	}
	call.firstSend = false
	if _, err := r.send(context.Background(), call, f.attempt); err == nil || err.Kind != KindUnavailable {
		t.Fatalf("got %v, want unavailable", err)
	}
	if n := f.count(); n != 1 {
		t.Errorf("%d attempts, want no new one", n)
	}
}

func TestRouteS18ARetryIsANewSend(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{})
	order := rendezvousFirst("abc")
	f := &fakeAttempt{plan: func(ip string, n int) string {
		switch {
		case n == 0:
			return failureReset
		case ip == order[1]:
			return failureConnect
		}
		return ""
	}}
	call := callFor(clock, "abc")
	_, err := r.send(context.Background(), call, f.attempt)
	if err == nil || err.failure != failureReset {
		t.Fatalf("got %v, want the reset", err)
	}
	call.firstSend, call.previous = false, err
	a, err := r.send(context.Background(), call, f.attempt)
	if err != nil || ipOf(a) != order[2] {
		t.Fatalf("got %v %v, want an answer from %s", a, err, order[2])
	}
	if got := f.got(); !slices.Equal(got, order) {
		t.Errorf("tried %v, want %v", got, order)
	}
}

func TestRouteCancelEndsAQueuedCall(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA}})
	f := &fakeAttempt{plan: func(string, int) string { return failureConnect }}
	ctx, cancel := context.WithCancel(context.Background())
	out := goSend(ctx, r, callFor(clock, ""), f)
	eventually(t, "a queued call", func() bool { return f.count() == 1 && clock.pending() == 2 })
	cancel()
	if res := receive(t, out); res.err == nil || !errors.Is(res.err, context.Canceled) {
		t.Errorf("got %v, want the cancellation", res.err)
	}
	eventually(t, "an empty queue", func() bool {
		r.mu.Lock()
		defer r.mu.Unlock()
		return r.waiting == 0 && len(r.waiters) == 0
	})
}

// --- S17: when routing applies, through New and Fetch ---

func targetServer(t *testing.T) (*httptest.Server, chan string) {
	t.Helper()
	hosts := make(chan string, 10)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hosts <- r.Host
		w.Header().Set("X-DD-Answered-By", "target")
		_, _ = io.WriteString(w, "ok")
	}))
	t.Cleanup(srv.Close)
	return srv, hosts
}

func TestRouteS17GivenNodesRouteOverHTTP(t *testing.T) {
	srv, hosts := targetServer(t)
	port := srv.URL[strings.LastIndex(srv.URL, ":")+1:]
	c, err := New(WithAPIKey("k"), WithBaseURL("http://api.test:"+port), WithNodes("127.0.0.1"))
	if err != nil {
		t.Fatal(err)
	}
	page, err := c.Fetch(context.Background(), "https://example.com/", nil)
	if err != nil || page.Text() != "ok" {
		t.Fatalf("got %v", err)
	}
	if host := <-hosts; host != "api.test:"+port {
		t.Errorf("Host %q, want the base host", host)
	}
}

func TestRouteS17WhenRoutingApplies(t *testing.T) {
	proxy := &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(&url.URL{Scheme: "http", Host: "proxy.invalid:1"})}}
	noProxy := &http.Client{Transport: &http.Transport{Proxy: func(*http.Request) (*url.URL, error) { return nil, nil }}}
	other := &http.Client{Transport: roundTripFunc(http.DefaultTransport.RoundTrip)}
	for _, tc := range []struct {
		name  string
		opts  []Option
		route bool
	}{
		{"default", nil, true},
		{"empty nodes", []Option{WithNodes()}, false},
		{"http base", []Option{WithBaseURL("http://api.test")}, false},
		{"http base with nodes", []Option{WithBaseURL("http://api.test"), WithNodes("192.0.2.1")}, true},
		{"IP base", []Option{WithBaseURL("https://192.0.2.1")}, false},
		{"IPv6 base", []Option{WithBaseURL("https://[2001:db8::1]")}, false},
		{"localhost base", []Option{WithBaseURL("https://localhost:8443")}, false},
		{"IP base with nodes", []Option{WithBaseURL("https://192.0.2.1"), WithNodes("192.0.2.2")}, true},
		{"proxy", []Option{WithHTTPClient(proxy)}, false},
		{"proxy with nodes", []Option{WithHTTPClient(proxy), WithNodes("192.0.2.1")}, false},
		{"transport without a proxy", []Option{WithHTTPClient(noProxy)}, true},
		{"another RoundTripper", []Option{WithHTTPClient(other), WithNodes("192.0.2.1")}, false},
	} {
		c, err := New(tc.opts...)
		if err != nil {
			t.Fatalf("%s: %v", tc.name, err)
		}
		if got := c.route != nil; got != tc.route {
			t.Errorf("%s: routed %v, want %v", tc.name, got, tc.route)
		}
	}
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestWithNodesMustBeIPv4(t *testing.T) {
	for _, nodes := range [][]string{{"::1"}, {"01.2.3.4"}, {"x"}, {"192.0.2.1", " 192.0.2.2"}} {
		if _, err := New(WithNodes(nodes...)); !errors.Is(err, ErrConfiguration) {
			t.Errorf("%q: got %v, want a configuration error", nodes, err)
		}
	}
}

// --- one send to a node, over real sockets ---

// selfSigned returns a certificate valid only for the given name or IP.
func selfSigned(t *testing.T, host string) tls.Certificate {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: host},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	if ip := net.ParseIP(host); ip != nil {
		tmpl.IPAddresses = []net.IP{ip}
	} else {
		tmpl.DNSNames = []string{host}
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	leaf, _ := x509.ParseCertificate(der)
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: leaf}
}

// tlsServer answers with the SNI it got and the Host header.
func tlsServer(t *testing.T, cert *tls.Certificate) *httptest.Server {
	t.Helper()
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-DD-Answered-By", "target")
		_, _ = fmt.Fprintf(w, "%s %s", r.TLS.ServerName, r.Host)
	}))
	srv.Config.ErrorLog = log.New(io.Discard, "", 0)
	if cert != nil {
		srv.TLS = &tls.Config{Certificates: []tls.Certificate{*cert}}
	}
	srv.StartTLS()
	t.Cleanup(srv.Close)
	return srv
}

func portOf(srv *httptest.Server) string { return srv.URL[strings.LastIndex(srv.URL, ":")+1:] }

// sendTo makes one Fetch attempt of a client for base with hc to ip.
func sendTo(t *testing.T, base string, hc *http.Client, ip string, opts ...Option) (*Page, *Error) {
	t.Helper()
	c, err := New(append([]Option{WithAPIKey("k"), WithBaseURL(base), WithHTTPClient(hc), WithNodes("192.0.2.1")}, opts...)...)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	a, e := c.attempt(ctx, []byte("{}"), "rid", "", ip)
	if e != nil {
		return nil, e
	}
	return c.readAnswer(a, "rid")
}

func TestSendToNodeKeepsTheBaseHostForTLS(t *testing.T) {
	srv := tlsServer(t, nil) // httptest's certificate is for example.com, 127.0.0.1 and ::1
	port := portOf(srv)
	page, err := sendTo(t, "https://example.com:"+port, srv.Client(), "127.0.0.1")
	if err != nil {
		t.Fatal(err)
	}
	if got, want := page.Text(), "example.com example.com:"+port; got != want {
		t.Errorf("SNI and Host %q, want %q", got, want)
	}
	_, err = sendTo(t, "https://other.test:"+port, srv.Client(), "127.0.0.1")
	if err == nil || err.failure != failureConnect || !errors.Is(err, ErrConnection) {
		t.Errorf("got %v, want a connect failure for a certificate of another name", err)
	}
}

func TestSendToNodeChecksAnIPBaseNotTheNodeIP(t *testing.T) {
	forNode, forBase := selfSigned(t, "127.0.0.1"), selfSigned(t, "127.0.0.2")
	pool := x509.NewCertPool()
	pool.AddCert(forNode.Leaf)
	pool.AddCert(forBase.Leaf)
	hc := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: pool}}}

	wrong := tlsServer(t, &forNode) // valid for the node IP only
	if _, err := sendTo(t, "https://127.0.0.2:"+portOf(wrong), hc, "127.0.0.1"); err == nil || err.failure != failureConnect {
		t.Errorf("got %v, want a connect failure for the node IP's certificate", err)
	}
	right := tlsServer(t, &forBase)
	page, err := sendTo(t, "https://127.0.0.2:"+portOf(right), hc, "127.0.0.1")
	if err != nil {
		t.Fatal(err)
	}
	// No SNI for an IP address.
	if got, want := page.Text(), " 127.0.0.2:"+portOf(right); got != want {
		t.Errorf("SNI and Host %q, want %q", got, want)
	}
}

// heldListener accepts connections and never answers, not even a TLS handshake.
func heldListener(t *testing.T) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	var conns []net.Conn
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			mu.Lock()
			conns = append(conns, conn)
			mu.Unlock()
		}
	}()
	t.Cleanup(func() {
		_ = ln.Close()
		mu.Lock()
		defer mu.Unlock()
		for _, c := range conns {
			_ = c.Close()
		}
	})
	return ln.Addr().String()
}

func TestSendConnectTimeoutIsAConnectFailure(t *testing.T) {
	addr := heldListener(t)
	_, port, _ := net.SplitHostPort(addr)
	short := func(c *Client) { c.connectTimeout = 200 * time.Millisecond }
	for name, tc := range map[string]struct{ base, ip string }{
		"to a node, TLS never completes":   {"https://api.test:" + port, "127.0.0.1"},
		"by hostname, TLS never completes": {"https://" + addr, ""},
		"to a node, no TCP answer":         {"https://api.test:443", "10.255.255.1"},
	} {
		start := time.Now()
		_, err := sendTo(t, tc.base, &http.Client{}, tc.ip, short)
		if err == nil || err.Kind != KindConnection || err.failure != failureConnect {
			t.Errorf("%s: got %v, want a connect failure", name, err)
		}
		if d := time.Since(start); d > 2*time.Second {
			t.Errorf("%s: took %v, want the connect timeout", name, d)
		}
	}
}

func TestSendClassifiesRefusedResetAndTimeout(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	_, closedPort, _ := net.SplitHostPort(ln.Addr().String())
	_ = ln.Close()
	if _, err := sendTo(t, "http://api.test:"+closedPort, &http.Client{}, "127.0.0.1"); err == nil || err.failure != failureConnect || !errors.Is(err, ErrConnection) {
		t.Errorf("refused: got %v, want a connect failure", err)
	}

	hangup := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.ReadAll(r.Body)
		conn, _, _ := w.(http.Hijacker).Hijack()
		_ = conn.Close()
	}))
	defer hangup.Close()
	if _, err := sendTo(t, "http://api.test:"+portOf(hangup), &http.Client{}, "127.0.0.1"); err == nil || err.failure != failureReset {
		t.Errorf("dropped after the request: got %v, want a reset", err)
	}

	slow := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		_, _ = io.ReadAll(r.Body) // the server notices the client leave only once the body is read
		<-r.Context().Done()
	}))
	defer slow.Close()
	c, err := New(WithAPIKey("k"), WithBaseURL("http://api.test:"+portOf(slow)), WithNodes("127.0.0.1"))
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	if _, err := c.attempt(ctx, []byte("{}"), "rid", "", "127.0.0.1"); err == nil || err.failure != failureTimeout || err.Kind != KindTimeout {
		t.Errorf("deadline: got %v, want a timeout", err)
	}
}

// A node's connect and TLS handshake end with the connect limit, also after the
// request gave up: net/http dials on without the request's context.
func TestSendToNodeDialAndHandshakeEndWithTheLimit(t *testing.T) {
	short := func(c *Client) { c.connectTimeout = 200 * time.Millisecond }

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	closed := make(chan struct{})
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		_, _ = io.Copy(io.Discard, conn) // returns when the client drops the connection
		close(closed)
	}()
	_, port, _ := net.SplitHostPort(ln.Addr().String())
	if _, err := sendTo(t, "https://api.test:"+port, &http.Client{Transport: &http.Transport{}}, "127.0.0.1", short); err == nil || err.failure != failureConnect {
		t.Fatalf("got %v, want a connect failure", err)
	}
	select {
	case <-closed:
	case <-time.After(time.Second):
		t.Error("the TLS handshake outlived the connect limit")
	}

	dialEnded := make(chan time.Duration, 1)
	blocking := &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		start := time.Now()
		<-ctx.Done()
		dialEnded <- time.Since(start)
		return nil, ctx.Err()
	}}
	if _, err := sendTo(t, "https://api.test:443", &http.Client{Transport: blocking}, "192.0.2.1", short); err == nil || err.failure != failureConnect {
		t.Fatalf("got %v, want a connect failure", err)
	}
	select {
	case d := <-dialEnded:
		if d > time.Second {
			t.Errorf("the dial ran %v", d)
		}
	case <-time.After(time.Second):
		t.Error("the dial outlived the connect limit")
	}
}

// A RoundTripper that is not net/http's reports no connection: the connect limit
// must not cut its slow answers.
func TestSendSlowCustomRoundTripperIsNotCut(t *testing.T) {
	slow := roundTripFunc(func(r *http.Request) (*http.Response, error) {
		select {
		case <-time.After(300 * time.Millisecond):
		case <-r.Context().Done():
			return nil, r.Context().Err()
		}
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"X-Dd-Answered-By": {"target"}},
			Body:       io.NopCloser(strings.NewReader("ok")),
			Request:    r,
		}, nil
	})
	page, err := sendTo(t, "https://api.test", &http.Client{Transport: slow}, "", func(c *Client) { c.connectTimeout = 100 * time.Millisecond })
	if err != nil || page.Text() != "ok" {
		t.Fatalf("got %v, want the page", err)
	}
}

func TestRetryUnavailableFollowsItsLastNodeError(t *testing.T) {
	certErr := &url.Error{Op: "Post", URL: "https://api.test/request", Err: &tls.CertificateVerificationError{Err: errors.New("bad")}}
	connectTimeout := fmt.Errorf("%w within 5s", errNotConnected)
	for _, tc := range []struct {
		name   string
		cause  error
		method string
		want   bool
	}{
		{"no node tried", nil, "POST", true},
		{"refused", transportError(&net.OpError{Op: "dial", Err: os.NewSyscallError("connect", syscall.ECONNREFUSED)}, 0, "rid"), "POST", true},
		{"certificate rejected, GET", transportError(certErr, 0, "rid"), "GET", false},
		{"certificate rejected, POST", transportError(certErr, 0, "rid"), "POST", false},
		{"not connected in time, GET", transportError(connectTimeout, 0, "rid"), "GET", true},
		{"not connected in time, POST", transportError(connectTimeout, 0, "rid"), "POST", false},
	} {
		var last *Error
		if tc.cause != nil {
			last = tc.cause.(*Error)
		}
		if got := retryFetch(tc.method, (&route{nodes: &nodeSet{}}).unavailable("test", last, "rid")); got != tc.want {
			t.Errorf("%s: retried %v, want %v", tc.name, got, tc.want)
		}
	}
}

// With Transport nil, net/http uses http.DefaultTransport: when that was replaced
// by a RoundTripper that reports no connection, the connect limit must not cut it.
func TestSendSlowReplacedDefaultTransportIsNotCut(t *testing.T) {
	before := http.DefaultTransport
	t.Cleanup(func() { http.DefaultTransport = before })
	http.DefaultTransport = roundTripFunc(func(r *http.Request) (*http.Response, error) {
		select {
		case <-time.After(300 * time.Millisecond):
		case <-r.Context().Done():
			return nil, r.Context().Err()
		}
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"X-Dd-Answered-By": {"target"}},
			Body:       io.NopCloser(strings.NewReader("ok")),
			Request:    r,
		}, nil
	})
	page, err := sendTo(t, "https://api.test", &http.Client{}, "", func(c *Client) { c.connectTimeout = 100 * time.Millisecond })
	if err != nil || page.Text() != "ok" {
		t.Fatalf("got %v, want the page", err)
	}
}

// A node this call failed that another call's success makes usable again does not
// send the call round the nodes again at once: it waits for a backoff end.
func TestRouteQueueDoesNotSpinOnNodesThisPassTried(t *testing.T) {
	clock := newFakeClock()
	r := testRoute(clock, routeOptions{fixed: []string{nodeA, nodeB}})
	f := &fakeAttempt{}
	f.plan = func(ip string, n int) string {
		if ip == nodeB {
			r.sel.succeeded(nodeA) // another call's success on A, after this call failed it
		}
		if n < 50 {
			return failureConnect
		}
		return ""
	}
	call := callFor(clock, sessionOn(nodeA, nodeA, nodeB))
	call.deadline = t0.Add(200 * time.Second)
	ctx, cancel := context.WithCancel(context.Background())
	out := goSend(ctx, r, call, f)
	eventually(t, "two attempts", func() bool { return f.count() >= 2 })
	still(t, "two attempts", func() bool { return f.count() == 2 })
	clock.advance(5 * time.Second)
	eventually(t, "four attempts", func() bool { return f.count() >= 4 })
	still(t, "four attempts", func() bool { return f.count() == 4 })
	cancel()
	receive(t, out)
}
