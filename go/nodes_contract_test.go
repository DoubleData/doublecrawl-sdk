package doublecrawl

import (
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"os"
	"reflect"
	"slices"
	"testing"
	"time"
)

type nodesContract struct {
	Constants  map[string]json.RawMessage `json:"constants"`
	Rendezvous []struct {
		Name      string   `json:"name"`
		SessionID string   `json:"sessionId"`
		IPs       []string `json:"ips"`
		Order     []string `json:"order"`
	} `json:"rendezvous"`
	Answers []struct {
		Name    string      `json:"name"`
		Status  int         `json:"status"`
		Headers [][2]string `json:"headers"`
		Body    string      `json:"body"`
		Result  struct {
			Nodes     []string `json:"nodes"`
			NotServed bool     `json:"notServed"`
			Invalid   bool     `json:"invalid"`
		} `json:"result"`
	} `json:"answers"`
	Merge []struct {
		Name    string     `json:"name"`
		Start   []string   `json:"start"`
		Answers [][]string `json:"answers"`
		Sets    [][]string `json:"sets"`
	} `json:"merge"`
	Health []struct {
		Name   string `json:"name"`
		IPs    []string
		Events []struct {
			At         int64    `json:"at"`
			Op         string   `json:"op"`
			IP         string   `json:"ip"`
			IPs        []string `json:"ips"`
			Reason     string   `json:"reason"`
			Returns    bool     `json:"returns"`
			Usable     []string `json:"usable"`
			NextExpiry *int64   `json:"nextExpiry"`
		} `json:"events"`
	} `json:"health"`
}

// loadNodesContract reads contract/nodes.json; the published module does not carry it, so tests skip there.
func loadNodesContract(t *testing.T) nodesContract {
	t.Helper()
	raw, err := os.ReadFile("../contract/nodes.json")
	if errors.Is(err, fs.ErrNotExist) {
		t.Skip("contract fixtures live in the repository, not in the module")
	}
	if err != nil {
		t.Fatal(err)
	}
	var c nodesContract
	if err := json.Unmarshal(raw, &c); err != nil {
		t.Fatal(err)
	}
	return c
}

func TestNodesContractConstants(t *testing.T) {
	c := loadNodesContract(t)
	ms := func(d time.Duration) int64 { return d.Milliseconds() }
	backoff := make([]int64, len(backoffs))
	for i, d := range backoffs {
		backoff[i] = ms(d)
	}
	want := map[string]any{
		"steadyRefreshMs":       ms(steadyRefresh),
		"urgentRefreshMs":       ms(urgentRefresh),
		"absencesBeforeDrop":    int64(absencesBeforeDrop),
		"backoffMs":             backoff,
		"blackHoleWindowMs":     ms(blackHoleWindow),
		"queueWaitMs":           ms(queueWait),
		"queueMax":              int64(queueMax),
		"nodesTimeoutMs":        ms(nodesTimeout),
		"nodesConnectTimeoutMs": ms(nodesConnectTimeout),
		"connectTimeoutMs":      ms(connectTimeout),
		"maxNodes":              int64(maxNodes),
		"floorMarginMs":         ms(floorMargin),
	}
	for name, w := range want {
		got := reflect.New(reflect.TypeOf(w))
		if err := json.Unmarshal(c.Constants[name], got.Interface()); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if !reflect.DeepEqual(got.Elem().Interface(), w) {
			t.Errorf("%s: contract %v, SDK %v", name, got.Elem().Interface(), w)
		}
	}
}

func TestNodesContractRendezvous(t *testing.T) {
	for _, r := range loadNodesContract(t).Rendezvous {
		t.Run(r.Name, func(t *testing.T) {
			s := newSelector(func() []string { return r.IPs }, time.Now)
			if got := s.order(&r.SessionID); !reflect.DeepEqual(got, r.Order) {
				t.Errorf("got %v, want %v", got, r.Order)
			}
		})
	}
}

func TestNodesContractAnswers(t *testing.T) {
	for _, a := range loadNodesContract(t).Answers {
		t.Run(a.Name, func(t *testing.T) {
			header := http.Header{}
			for _, h := range a.Headers {
				header.Add(h[0], h[1])
			}
			ips, notServed, ok := readNodesAnswer(a.Status, header, []byte(a.Body))
			switch {
			case a.Result.Invalid:
				if ok {
					t.Errorf("got %v (not served %v), want invalid", ips, notServed)
				}
			case a.Result.NotServed:
				if !ok || !notServed {
					t.Errorf("got ok %v, not served %v, want not served", ok, notServed)
				}
			default:
				if !ok || notServed || !slices.Equal(ips, a.Result.Nodes) {
					t.Errorf("got %v (ok %v, not served %v), want %v", ips, ok, notServed, a.Result.Nodes)
				}
			}
		})
	}
}

func TestNodesContractMerge(t *testing.T) {
	for _, m := range loadNodesContract(t).Merge {
		t.Run(m.Name, func(t *testing.T) {
			set := newNodeSet(nodeSetOptions{host: "api.test", fixed: m.Start})
			for i, answer := range m.Answers {
				set.merge(answer)
				if got := sorted(set.current()); !slices.Equal(got, m.Sets[i]) {
					t.Errorf("after answer %d: got %v, want %v", i, got, m.Sets[i])
				}
			}
		})
	}
}

func TestNodesContractHealth(t *testing.T) {
	for _, h := range loadNodesContract(t).Health {
		t.Run(h.Name, func(t *testing.T) {
			set := h.IPs
			var now time.Time
			s := newSelector(func() []string { return set }, func() time.Time { return now })
			for _, e := range h.Events {
				now = time.UnixMilli(e.At)
				check := func(got bool) {
					if got != e.Returns {
						t.Errorf("at %d %s %s: got %v, want %v", e.At, e.Op, e.IP, got, e.Returns)
					}
				}
				switch e.Op {
				case "eject":
					check(s.eject(e.IP, e.Reason))
				case "success":
					s.succeeded(e.IP)
				case "timeout":
					check(s.timedOut(e.IP))
				case "reachable":
					check(s.reachable(e.IP))
				case "prune":
					set = e.IPs
					s.prune()
				case "check":
					if got := sorted(s.order(nil)); !slices.Equal(got, e.Usable) {
						t.Errorf("at %d usable: got %v, want %v", e.At, got, e.Usable)
					}
					at, ok := s.nextExpiry()
					var got *int64
					if ok {
						ms := at.UnixMilli()
						got = &ms
					}
					if !reflect.DeepEqual(got, e.NextExpiry) {
						t.Errorf("at %d nextExpiry: got %v, want %v", e.At, deref(got), deref(e.NextExpiry))
					}
				default:
					t.Fatalf("unknown op %q", e.Op)
				}
			}
		})
	}
}

func sorted(ips []string) []string {
	out := slices.Clone(ips)
	slices.Sort(out)
	return out
}

func deref(p *int64) any {
	if p == nil {
		return nil
	}
	return *p
}
