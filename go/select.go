package doublecrawl

import (
	"hash/fnv"
	"math/rand/v2"
	"slices"
	"strings"
	"sync"
	"time"
)

// Why a node was taken out of use: never reached, dropped after the request was
// written, or silent.
const (
	ejectConnect   = "connect"
	ejectReset     = "reset"
	ejectBlackHole = "black-hole"
)

var (
	// backoffs is the length of an ejection by consecutive-ejection streak; the last one repeats.
	backoffs = []time.Duration{5 * time.Second, 10 * time.Second, 20 * time.Second, 60 * time.Second}
	// blackHoleWindow: a timeout on a node that succeeded this recently is not a black hole.
	blackHoleWindow = 10 * time.Second
)

type health struct {
	streak      int
	until       time.Time
	reason      string
	lastSuccess time.Time // zero: none
}

// selector orders router nodes for a call (rendezvous hashing per session, else
// random) and tracks their health. Safe for concurrent use.
type selector struct {
	mu      sync.Mutex
	health  map[string]health
	current func() []string
	now     func() time.Time
}

func newSelector(current func() []string, now func() time.Time) *selector {
	return &selector{health: map[string]health{}, current: current, now: now}
}

// order returns the usable nodes in the order a call tries them; session nil means none.
func (s *selector) order(session *string) []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	return arrange(slices.DeleteFunc(slices.Clone(s.current()), func(ip string) bool { return !s.usable(ip, now) }), session)
}

// all returns every node, ejected ones too.
func (s *selector) all(session *string) []string {
	return arrange(slices.Clone(s.current()), session)
}

// probeable returns the usable nodes and those ejected only for never being
// reached: none of them can have acted on a call.
func (s *selector) probeable(session *string) []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	return arrange(slices.DeleteFunc(slices.Clone(s.current()), func(ip string) bool {
		return !s.usable(ip, now) && s.health[ip].reason != ejectConnect
	}), session)
}

// eject starts a backoff; it reports false, changing nothing, inside one already running.
func (s *selector) eject(ip, reason string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.ejectLocked(ip, reason)
}

func (s *selector) ejectLocked(ip, reason string) bool {
	now := s.now()
	h := s.health[ip]
	if h.until.After(now) {
		return false
	}
	h.streak++
	h.until = now.Add(backoffs[min(h.streak, len(backoffs))-1])
	h.reason = reason
	s.health[ip] = h
	return true
}

// succeeded ends any backoff and resets the streak, also inside a running backoff.
func (s *selector) succeeded(ip string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.health[ip] = health{lastSuccess: s.now()}
}

// reachable records that the node answered /nodes: it ends a connect ejection and
// resets its streak; other ejections stand. Not a success for timedOut. It reports
// whether it ended a running backoff.
func (s *selector) reachable(ip string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	h, ok := s.health[ip]
	if !ok || h.reason != ejectConnect {
		return false
	}
	running := h.until.After(s.now())
	h.streak, h.until, h.reason = 0, time.Time{}, ""
	s.health[ip] = h
	return running
}

// timedOut records a call to the node that timed out: it ejects the node as a black
// hole unless it succeeded in the last 10 s.
func (s *selector) timedOut(ip string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	last := s.health[ip].lastSuccess
	if !last.IsZero() && s.now().Sub(last) <= blackHoleWindow {
		return false
	}
	return s.ejectLocked(ip, ejectBlackHole)
}

// nextExpiry returns when the earliest running backoff ends; ok is false when none runs.
func (s *selector) nextExpiry() (at time.Time, ok bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	for _, ip := range s.current() {
		if until := s.health[ip].until; until.After(now) && (!ok || until.Before(at)) {
			at, ok = until, true
		}
	}
	return at, ok
}

// prune drops the state of nodes no longer in the set.
func (s *selector) prune() {
	s.mu.Lock()
	defer s.mu.Unlock()
	live := s.current()
	for ip := range s.health {
		if !slices.Contains(live, ip) {
			delete(s.health, ip)
		}
	}
}

func (s *selector) usable(ip string, now time.Time) bool {
	return !s.health[ip].until.After(now)
}

// arrange orders ips in place: by rendezvous weight for a session, descending, ties
// by IP ascending; at random without one.
func arrange(ips []string, session *string) []string {
	if session == nil {
		rand.Shuffle(len(ips), func(i, j int) { ips[i], ips[j] = ips[j], ips[i] })
		return ips
	}
	weights := make(map[string]uint64, len(ips))
	for _, ip := range ips {
		h := fnv.New64a()
		h.Write([]byte(*session + "\x00" + ip))
		weights[ip] = h.Sum64()
	}
	slices.SortFunc(ips, func(a, b string) int {
		switch wa, wb := weights[a], weights[b]; {
		case wa > wb:
			return -1
		case wa < wb:
			return 1
		}
		return strings.Compare(a, b)
	})
	return ips
}
