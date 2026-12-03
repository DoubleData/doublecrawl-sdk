package doublecrawl

import (
	"context"
	"fmt"
	"net/http"
	"slices"
	"sync"
	"time"
)

const (
	// queueWait is the longest a call waits in the queue for a usable node.
	queueWait = 10 * time.Second
	// queueMax is the most calls of one client waiting in the queue; past it a call fails at once.
	queueMax = 1000
	// floorMargin keeps what follows a wait clear of the attempt floor by more than timer jitter.
	floorMargin = 50 * time.Millisecond
)

// How a send failed, in Error.failure: never connected, dropped after connecting,
// or out of time. Empty for an answer and for a cancellation.
const (
	failureConnect = "connect"
	failureReset   = "reset"
	failureTimeout = "timeout"
)

// answer is the service's whole HTTP answer to one send.
type answer struct {
	resp *http.Response
	body []byte
}

type routeOptions struct {
	host       string
	fixed      []string
	lookup     func(host string) []string
	fetchNodes func(ip string) (ips []string, notServed, ok bool)
	// now and afterFunc are the clock; default time.Now and time.AfterFunc.
	now       func() time.Time
	afterFunc func(d time.Duration, f func()) (stop func() bool)
}

type routeCall struct {
	// sessionID picks the node order; empty for none.
	sessionID string
	// deadline is when the whole call ends.
	deadline time.Time
	// firstSend: the call's first send is exempt from the attempt floor.
	firstSend bool
	// previous is the error the retry policy re-sends after: the cause of an
	// unavailable error before any node was tried.
	previous  *Error
	requestID string
}

// route picks a node per send, fails over when a node was never reached, and
// queues calls while none is usable. Safe for concurrent use.
type route struct {
	nodes     *nodeSet
	sel       *selector
	now       func() time.Time
	afterFunc func(time.Duration, func()) func() bool

	mu          sync.Mutex
	waiters     map[chan struct{}]struct{} // emptied by a release
	waiting     int                        // the queue's length for the cap: drops only when a waiter leaves
	releaseAt   time.Time                  // zero: no release timer
	releaseStop func() bool
	releaseGen  int
}

func newRoute(o routeOptions) *route {
	if o.now == nil {
		o.now = time.Now
	}
	if o.afterFunc == nil {
		o.afterFunc = func(d time.Duration, f func()) func() bool { return time.AfterFunc(d, f).Stop }
	}
	r := &route{now: o.now, afterFunc: o.afterFunc, waiters: map[chan struct{}]struct{}{}}
	r.nodes = newNodeSet(nodeSetOptions{
		host:       o.host,
		fixed:      o.fixed,
		lookup:     o.lookup,
		fetchNodes: o.fetchNodes,
		now:        o.now,
		onChange: func() {
			r.sel.prune()
			r.releaseAll()
		},
		// A node that answers /nodes is reachable: its connect ejection ends, and queued calls may go.
		onReached: func(ip string) {
			if r.sel.reachable(ip) {
				r.releaseAll()
			}
		},
		askOrder: func(ips []string) []string {
			usable := r.sel.order(nil)
			out := slices.Clone(usable)
			for _, ip := range ips {
				if !slices.Contains(usable, ip) {
					out = append(out, ip)
				}
			}
			return out
		},
	})
	r.sel = newSelector(r.nodes.current, o.now)
	return r
}

// send sends through the nodes in order; by hostname (ip "") while the set is empty.
func (r *route) send(ctx context.Context, call routeCall, attempt func(ip string) (*answer, *Error)) (*answer, *Error) {
	// Only the first calls wait, for the first lookup, which is bounded by the connect timeout.
	if !r.nodes.refreshed() && len(r.nodes.current()) == 0 {
		select {
		case <-r.nodes.refresh(false):
		case <-ctx.Done():
			return nil, transportError(ctx.Err(), 0, call.requestID)
		}
	}
	r.refresh()
	// Discovery never fails a call: with no node known, by hostname.
	if len(r.nodes.current()) == 0 {
		return attempt("")
	}
	var session *string
	if call.sessionID != "" {
		session = &call.sessionID
	}
	exempt, last := call.firstSend, call.previous
	if last != nil && last.failure == "" {
		last = nil // an answer of the service, not a node's error
	}
	order := r.sel.order(session)
	for {
		tried := make([]string, 0, len(order))
		for _, ip := range order {
			if !exempt && call.deadline.Sub(r.now()) < minTimeout {
				return nil, r.unavailable(belowFloor, last, call.requestID)
			}
			exempt = false
			tried = append(tried, ip)
			a, err := attempt(ip)
			if err == nil {
				r.sel.succeeded(ip)
				return a, nil
			}
			switch err.failure {
			case failureConnect:
				// Never reached: the next node gets the same request, nothing of it was seen.
				r.eject(ip, ejectConnect)
				last = err
				continue
			case failureReset:
				r.eject(ip, ejectReset)
			case failureTimeout:
				if r.sel.timedOut(ip) {
					r.refresh()
				}
			}
			return nil, err
		}
		// A send after a wait is never the call's first: the floor applies.
		exempt = false
		var err *Error
		if order, err = r.wait(ctx, call, session, tried, last); err != nil {
			return nil, err
		}
	}
}

var belowFloor = fmt.Sprintf("less than %v of the call's timeout left", minTimeout)

func (r *route) unavailable(why string, last *Error, requestID string) *Error {
	msg := "could not connect to " + r.nodes.opts.host + ": " + why + "; retry later"
	e := &Error{Kind: KindUnavailable, Message: msg, RequestID: requestID}
	if last != nil {
		e.cause = last
	}
	return e
}

// wait waits for a backoff to end, the set to change or a node to answer /nodes,
// then returns every node; at once when a node the call's last pass did not try
// (tried) is usable. A wait that runs out with the floor left returns the
// nodes that never acted on a call; otherwise an unavailable error.
func (r *route) wait(ctx context.Context, call routeCall, session *string, tried []string, last *Error) ([]string, *Error) {
	until := min(call.deadline.Sub(r.now())-minTimeout-floorMargin, queueWait)
	if until <= 0 {
		return nil, r.unavailable(belowFloor, last, call.requestID)
	}
	released := make(chan struct{})
	r.mu.Lock()
	// A node joined or came back since this call's pass: releases happen under this
	// lock, so a later one cannot be missed. A node the pass tried waits for a release
	// even when another call's success made it usable again, or the call would go
	// round the nodes, opening connects, until its floor.
	if slices.ContainsFunc(r.sel.order(nil), func(ip string) bool { return !slices.Contains(tried, ip) }) {
		r.mu.Unlock()
		return r.sel.all(session), nil
	}
	if r.waiting >= queueMax {
		r.mu.Unlock()
		return nil, r.unavailable(fmt.Sprintf("%d calls already wait for one", queueMax), last, call.requestID)
	}
	r.waiting++
	r.waiters[released] = struct{}{}
	r.armReleaseLocked()
	r.mu.Unlock()
	defer func() {
		r.mu.Lock()
		r.waiting--
		delete(r.waiters, released)
		r.mu.Unlock()
	}()
	r.refresh()

	expired := make(chan struct{})
	stop := r.afterFunc(until, func() { close(expired) })
	defer stop()
	select {
	case <-released:
		return r.sel.all(session), nil
	case <-ctx.Done():
		return nil, transportError(ctx.Err(), 0, call.requestID)
	case <-expired:
	}
	if call.deadline.Sub(r.now()) >= minTimeout {
		if probe := r.sel.probeable(session); len(probe) > 0 {
			return probe, nil
		}
	}
	return nil, r.unavailable("none came back while the call waited", last, call.requestID)
}

// armReleaseLocked keeps one timer, for the earliest backoff end.
func (r *route) armReleaseLocked() {
	at, ok := r.sel.nextExpiry()
	if !ok || !r.releaseAt.IsZero() && !at.Before(r.releaseAt) {
		return
	}
	r.stopReleaseLocked()
	r.releaseAt = at
	gen := r.releaseGen
	r.releaseStop = r.afterFunc(max(0, at.Sub(r.now())), func() {
		r.mu.Lock()
		if gen != r.releaseGen { // replaced or stopped while it fired
			r.mu.Unlock()
			return
		}
		r.stopReleaseLocked()
		r.mu.Unlock()
		r.refresh()
		// Every node failed again meanwhile: wait for the next backoff end.
		if len(r.sel.order(nil)) > 0 {
			r.releaseAll()
		} else {
			r.mu.Lock()
			r.armReleaseLocked()
			r.mu.Unlock()
		}
	})
}

func (r *route) stopReleaseLocked() {
	if r.releaseStop != nil {
		r.releaseStop()
	}
	r.releaseStop, r.releaseAt = nil, time.Time{}
	r.releaseGen++
}

func (r *route) releaseAll() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.stopReleaseLocked()
	for ch := range r.waiters {
		close(ch)
		delete(r.waiters, ch)
	}
}

func (r *route) eject(ip, reason string) {
	if r.sel.eject(ip, reason) {
		r.refresh()
	}
}

// refresh starts a refresh when due; a call never waits for it, so discovery's
// latency and failures stay off it.
func (r *route) refresh() {
	_, ejected := r.sel.nextExpiry()
	r.mu.Lock()
	urgent := ejected || r.waiting > 0
	r.mu.Unlock()
	r.nodes.refresh(urgent)
}
