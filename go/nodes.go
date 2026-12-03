package doublecrawl

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/netip"
	"slices"
	"sync"
	"time"
)

const (
	steadyRefresh      = 30 * time.Second
	urgentRefresh      = 5 * time.Second
	absencesBeforeDrop = 3
	// maxNodes is the most entries of a /nodes answer that are kept.
	maxNodes = 64
	// connectTimeout bounds every connect of a Fetch, and the DNS lookup of the API servers.
	connectTimeout = 5 * time.Second
	// Limits of a /nodes request: a hung node must not stall the refresh every call shares.
	nodesTimeout        = 5 * time.Second
	nodesConnectTimeout = 2 * time.Second
)

// isIPv4 reports whether s is an IPv4 address in dotted-quad form, without leading
// zeros or whitespace.
func isIPv4(s string) bool {
	addr, err := netip.ParseAddr(s)
	return err == nil && addr.Is4()
}

// readNodesAnswer reads a /nodes answer, untrusted input: {"nodes":[{"ip":"…"}, …]}
// with IPv4 entries only, duplicates folded, at most 64. The service's own 404 is
// notServed; anything else is not ok.
func readNodesAnswer(status int, header http.Header, body []byte) (ips []string, notServed, ok bool) {
	if status == http.StatusNotFound && header.Get("X-DD-Answered-By") == "double-router" {
		return nil, true, true
	}
	if status != http.StatusOK {
		return nil, false, false
	}
	// Maps, not a struct: encoding/json would match "NODES" or "IP" too.
	var answer map[string]json.RawMessage
	var entries []json.RawMessage
	if json.Unmarshal(body, &answer) != nil || answer == nil || json.Unmarshal(answer["nodes"], &entries) != nil || entries == nil {
		return nil, false, false
	}
	ips = []string{}
	for _, raw := range entries {
		var entry map[string]json.RawMessage
		var ip string
		if json.Unmarshal(raw, &entry) == nil && json.Unmarshal(entry["ip"], &ip) == nil && isIPv4(ip) && !slices.Contains(ips, ip) {
			ips = append(ips, ip)
		}
	}
	return ips[:min(len(ips), maxNodes)], false, true
}

type nodeSetOptions struct {
	// host is the base URL's host, resolved for its A records.
	host string
	// fixed is a fixed set (the nodes option): no discovery.
	fixed []string
	// lookup returns the host's A records; default: the system resolver within the connect timeout.
	lookup func(host string) []string
	// fetchNodes asks one node for /nodes; not ok, or an empty list, means ask the next.
	fetchNodes func(ip string) (ips []string, notServed, ok bool)
	now        func() time.Time
	// onChange is called when the set changed.
	onChange func()
	// onReached is called when a node answered /nodes (a list or not served).
	onReached func(ip string)
	// askOrder is the order nodes are asked for /nodes in.
	askOrder func(ips []string) []string
}

// nodeSet holds the API servers behind the base host: DNS until a node answers
// /nodes, then /nodes. Refreshed by calls, at most one refresh at a time.
type nodeSet struct {
	opts nodeSetOptions

	mu          sync.Mutex
	nodes       []string // replaced, never changed in place
	absences    map[string]int
	lastRefresh time.Time // zero: never refreshed
	notServed   bool
	inflight    chan struct{}
}

func newNodeSet(opts nodeSetOptions) *nodeSet {
	if opts.now == nil {
		opts.now = time.Now
	}
	if opts.lookup == nil {
		opts.lookup = lookupIPv4
	}
	return &nodeSet{opts: opts, nodes: slices.Clone(opts.fixed), absences: map[string]int{}}
}

func (s *nodeSet) current() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.nodes
}

// refreshed reports whether a refresh has completed.
func (s *nodeSet) refreshed() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return !s.lastRefresh.IsZero()
}

var closedChan = func() chan struct{} { c := make(chan struct{}); close(c); return c }()

// refresh starts a refresh in a goroutine when due: every 30 s, every 5 s when
// urgent (unless /nodes is not served) or while the set is empty. It returns a
// channel closed when the running refresh, if any, ends.
func (s *nodeSet) refresh(urgent bool) <-chan struct{} {
	if s.opts.fixed != nil {
		return closedChan
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.inflight != nil {
		return s.inflight
	}
	if !s.dueLocked(urgent) {
		return closedChan
	}
	done := make(chan struct{})
	s.inflight = done
	go func() {
		s.run()
		s.mu.Lock()
		s.lastRefresh, s.inflight = s.opts.now(), nil
		s.mu.Unlock()
		close(done)
	}()
	return done
}

// merge merges a non-empty answer: new IPs join at once, a known IP leaves after 3
// consecutive answers without it. An empty answer changes nothing. It reports
// whether the set changed.
func (s *nodeSet) merge(answer []string) bool {
	if len(answer) == 0 {
		return false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	var next []string
	for _, ip := range answer {
		if !slices.Contains(next, ip) {
			next = append(next, ip)
			delete(s.absences, ip)
		}
	}
	for _, ip := range s.nodes {
		if slices.Contains(next, ip) {
			continue
		}
		if missed := s.absences[ip] + 1; missed >= absencesBeforeDrop {
			delete(s.absences, ip)
		} else {
			s.absences[ip] = missed
			next = append(next, ip)
		}
	}
	changed := len(next) != len(s.nodes) || slices.ContainsFunc(next, func(ip string) bool { return !slices.Contains(s.nodes, ip) })
	s.nodes = next
	return changed
}

func (s *nodeSet) dueLocked(urgent bool) bool {
	if s.lastRefresh.IsZero() {
		return true
	}
	// A service without /nodes gains nothing from being asked faster.
	every := steadyRefresh
	if urgent && !s.notServed || len(s.nodes) == 0 {
		every = urgentRefresh
	}
	return s.opts.now().Sub(s.lastRefresh) >= every
}

func (s *nodeSet) run() {
	if len(s.current()) > 0 {
		ips, notServed, ok := s.ask()
		s.mu.Lock()
		if ok {
			s.notServed = notServed
		}
		s.mu.Unlock()
		if ok && !notServed {
			s.apply(ips)
			return
		}
	}
	s.apply(s.opts.lookup(s.opts.host))
}

// ask asks the nodes in turn until one answers a non-empty list or not served.
func (s *nodeSet) ask() (ips []string, notServed, ok bool) {
	if s.opts.fetchNodes == nil {
		return nil, false, false
	}
	order := s.current()
	if s.opts.askOrder != nil {
		order = s.opts.askOrder(order)
	}
	for _, ip := range order {
		ips, notServed, ok := s.opts.fetchNodes(ip)
		if !ok {
			continue
		}
		if s.opts.onReached != nil {
			s.opts.onReached(ip)
		}
		if notServed || len(ips) > 0 {
			return ips, notServed, true
		}
	}
	return nil, false, false
}

func (s *nodeSet) apply(answer []string) {
	if s.merge(answer) && s.opts.onChange != nil {
		s.opts.onChange()
	}
}

// lookupIPv4 returns the host's A records, within the connect timeout.
func lookupIPv4(host string) []string {
	ctx, cancel := context.WithTimeout(context.Background(), connectTimeout)
	defer cancel()
	addrs, _ := net.DefaultResolver.LookupNetIP(ctx, "ip4", host)
	var ips []string
	for _, a := range addrs {
		if a = a.Unmap(); a.Is4() && !slices.Contains(ips, a.String()) {
			ips = append(ips, a.String())
		}
	}
	return ips
}
