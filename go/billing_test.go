package doublecrawl_test

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

const testBillingKey = "dcb_test_key_456"

// billingAnswer reads a recorded Billing answer from contract/billing.
func billingAnswer(t *testing.T, name string) answer {
	t.Helper()
	raw := readContract(t, "billing/"+name+".json")
	var rec struct {
		Status  int             `json:"status"`
		Headers [][2]string     `json:"headers"`
		Body    json.RawMessage `json:"body"`
	}
	if err := json.Unmarshal(raw, &rec); err != nil {
		t.Fatal(err)
	}
	header := http.Header{}
	for _, h := range rec.Headers {
		header.Add(h[0], h[1])
	}
	return answer{status: rec.Status, header: header, body: rec.Body}
}

// fakeBilling serves answers in sequence to a client with the test billing key.
func fakeBilling(t *testing.T, answers ...answer) (*doublecrawl.Billing, *calls) {
	t.Helper()
	return fakeBillingWith(t, nil, answers...)
}

func fakeBillingWith(t *testing.T, opts []doublecrawl.Option, answers ...answer) (*doublecrawl.Billing, *calls) {
	t.Helper()
	srv, rec := sequence(t, answers...)
	c, err := doublecrawl.New(append([]doublecrawl.Option{doublecrawl.WithBillingKey(testBillingKey), doublecrawl.WithBillingBaseURL(srv.URL + "/api/v1/")}, opts...)...)
	if err != nil {
		t.Fatal(err)
	}
	return c.Billing(), rec
}

func checkCall(t *testing.T, rec *calls, path string) {
	t.Helper()
	got := rec.get()
	if len(got) != 1 || got[0].url.Path != path || got[0].header.Get("Authorization") != "Bearer "+testBillingKey {
		t.Errorf("calls %v, want one GET %s with the billing key", got, path)
	}
}

func at(s string) time.Time {
	v, err := time.Parse(time.RFC3339, s)
	if err != nil {
		panic(err)
	}
	return v
}

func day(s string) time.Time {
	v, err := time.Parse(time.DateOnly, s)
	if err != nil {
		panic(err)
	}
	return v
}

func TestBillingBalance(t *testing.T) {
	b, rec := fakeBilling(t, billingAnswer(t, "balance"))
	got, err := b.Balance(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	checkCall(t, rec, "/api/v1/balance")
	if got.Total != 600 || len(got.Lots) != 2 {
		t.Fatalf("balance %+v", got)
	}
	lot := got.Lots[0]
	if lot.ID != "139672ad-e90f-4a9c-8db4-af3a4fbc4287" || lot.Source != "bonus_2fa" || lot.Amount != 100 || lot.Remaining != 100 ||
		lot.ExpiresAt == nil || !lot.ExpiresAt.Equal(at("2027-02-08T15:47:44.669Z")) || !lot.CreatedAt.Equal(at("2026-11-10T15:47:44.669Z")) {
		t.Errorf("lot %+v", lot)
	}
	if got.Lots[1].ExpiresAt != nil || got.Lots[1].Amount != 500 {
		t.Errorf("lot %+v", got.Lots[1])
	}
}

func TestBillingUsage(t *testing.T) {
	b, rec := fakeBilling(t, billingAnswer(t, "usage"))
	got, err := b.Usage(context.Background(), nil)
	if err != nil {
		t.Fatal(err)
	}
	checkCall(t, rec, "/api/v1/usage")
	if !got.From.Equal(day("2026-11-03")) || !got.To.Equal(day("2026-12-03")) || got.By != "key" || len(got.Items) != 2 ||
		got.Totals.Requests != 49 || got.Totals.Credits != 51 {
		t.Fatalf("usage %+v", got)
	}
	item := got.Items[0]
	if item.KeyID != "261b9833168d2c13" || item.AgentID != "" || item.Name != "test" || item.Requests != 42 || item.Credits != 42 || !item.Day.IsZero() {
		t.Errorf("item %+v", item)
	}
	if got.Items[1].KeyID != "" || got.Items[1].AgentID != "a7c41e0b92d35f68" {
		t.Errorf("item %+v", got.Items[1])
	}
}

func TestBillingUsageByDay(t *testing.T) {
	b, _ := fakeBilling(t, billingAnswer(t, "usage-by-day"))
	got, err := b.Usage(context.Background(), &doublecrawl.UsageOptions{ByDay: true})
	if err != nil {
		t.Fatal(err)
	}
	if got.By != "day" || !got.Items[0].Day.Equal(day("2026-11-30")) || !got.Items[1].Day.Equal(day("2026-12-01")) {
		t.Errorf("usage %+v", got)
	}
	if got.Totals.Credits != 9007199254740993 {
		t.Errorf("total credits %d, want 9007199254740993", got.Totals.Credits)
	}
}

func TestBillingInvoicesPagination(t *testing.T) {
	b, rec := fakeBilling(t, billingAnswer(t, "invoices"), billingAnswer(t, "invoices-page2"))
	first, err := b.Invoices(context.Background(), "")
	if err != nil {
		t.Fatal(err)
	}
	if first.NextCursor != "in_2NfQxL8" || len(first.Items) != 2 {
		t.Fatalf("page 1 %+v", first)
	}
	inv := first.Items[0]
	if inv.ID != "in_1QaB2cD3eF4gH5iJ" || !inv.Date.Equal(at("2026-11-15T10:02:11Z")) || inv.Number != "DC-0002" ||
		inv.Description != "Credits top-up" || inv.AmountCents != 4900 || inv.Status != "paid" ||
		inv.PDFURL != "https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ.pdf" || inv.HostedURL != "https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ" {
		t.Errorf("invoice %+v", inv)
	}
	if v := first.Items[1]; v.Number != "" || v.PDFURL != "" || v.Status != "void" {
		t.Errorf("invoice %+v", v)
	}
	second, err := b.Invoices(context.Background(), first.NextCursor)
	if err != nil {
		t.Fatal(err)
	}
	if second.NextCursor != "" || len(second.Items) != 1 || second.Items[0].Status != "refunded" {
		t.Errorf("page 2 %+v", second)
	}
	got := rec.get()
	if got[0].url.RawQuery != "" || got[1].url.Query().Get("cursor") != "in_2NfQxL8" || got[1].url.Path != "/api/v1/invoices" {
		t.Errorf("calls %v", got)
	}
}

func TestBillingKeys(t *testing.T) {
	b, rec := fakeBilling(t, billingAnswer(t, "keys"))
	got, err := b.Keys(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	checkCall(t, rec, "/api/v1/keys")
	if len(got) != 2 {
		t.Fatalf("keys %+v", got)
	}
	k := got[0]
	if k.ID != "261b9833168d2c13" || k.Name != "test" || k.Owner != "dev@example.com" || k.Status != "active" ||
		!k.CreatedAt.Equal(at("2026-11-10T16:02:31.118Z")) || k.LastUsedAt == nil || !k.LastUsedAt.Equal(at("2026-12-01T09:14:05.402Z")) {
		t.Errorf("key %+v", k)
	}
	if got[1].LastUsedAt != nil || got[1].Status != "revoked" {
		t.Errorf("key %+v", got[1])
	}
}

func TestBillingAgents(t *testing.T) {
	b, rec := fakeBilling(t, billingAnswer(t, "agents"))
	got, err := b.Agents(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	checkCall(t, rec, "/api/v1/agents")
	if len(got) != 2 {
		t.Fatalf("agents %+v", got)
	}
	a := got[0]
	if a.ID != "a7c41e0b92d35f68" || a.Name != "Claude Code" || a.Client != "claude-code" || a.Owner != "dev@example.com" ||
		a.Status != "active" || !a.CreatedAt.Equal(at("2026-11-12T11:20:00Z")) || a.LastUsedAt == nil {
		t.Errorf("agent %+v", a)
	}
	if got[1].Owner != "" || got[1].LastUsedAt != nil {
		t.Errorf("agent %+v", got[1])
	}
}

func TestBillingProblemMapsToErrors(t *testing.T) {
	for _, tc := range []struct {
		name     string
		want     error
		code     string
		message  string
		attempts int
	}{
		{"problem-401", doublecrawl.ErrAuthentication, "invalid_billing_key", "Invalid Billing API key: Send Authorization: Bearer dcb_… with an active Billing API key.", 1},
		{"problem-403", doublecrawl.ErrPermissionDenied, "insufficient_scope", "Missing scope: The Billing API key lacks the billing:read scope.", 1},
		{"problem-429", doublecrawl.ErrRateLimit, "rate_limited", "Too many requests: At most 60 requests a minute per key.", 2},
	} {
		b, rec := fakeBilling(t, billingAnswer(t, tc.name))
		_, err := b.Balance(context.Background())
		var e *doublecrawl.Error
		if !errors.As(err, &e) || !errors.Is(err, tc.want) || !errors.Is(err, doublecrawl.ErrAPI) {
			t.Fatalf("%s: want %v, got %v", tc.name, tc.want, err)
		}
		if e.Code != tc.code || e.Message != tc.message || e.RequestID != "" {
			t.Errorf("%s: code %q, message %q, request id %q", tc.name, e.Code, e.Message, e.RequestID)
		}
		if n := len(rec.get()); n != tc.attempts {
			t.Errorf("%s: %d requests, want %d", tc.name, n, tc.attempts)
		}
		if strings.Contains(err.Error(), testBillingKey) {
			t.Errorf("%s: error text leaks the key", tc.name)
		}
	}
}

func TestBillingRetryAfterHonoured(t *testing.T) {
	b, rec := fakeBilling(t, billingAnswer(t, "problem-429"), billingAnswer(t, "balance"))
	start := time.Now()
	if _, err := b.Balance(context.Background()); err != nil {
		t.Fatal(err)
	}
	if n := len(rec.get()); n != 2 {
		t.Errorf("%d requests, want 2", n)
	}
	if waited := time.Since(start); waited < time.Second {
		t.Errorf("waited %v, want the 1 s of Retry-After", waited)
	}
}

func TestBillingMissingKeyConfigurationError(t *testing.T) {
	t.Setenv("DOUBLECRAWL_BILLING_KEY", "")
	c, err := doublecrawl.New()
	if err != nil {
		t.Fatalf("New must not fail without a key: %v", err)
	}
	if _, err := c.Billing().Balance(context.Background()); !errors.Is(err, doublecrawl.ErrConfiguration) {
		t.Errorf("want configuration error, got %v", err)
	}
}

func TestUsageQueryParams(t *testing.T) {
	b, rec := fakeBilling(t, billingAnswer(t, "usage"))
	if _, err := b.Usage(context.Background(), &doublecrawl.UsageOptions{From: day("2026-11-01"), To: time.Date(2026, 12, 1, 15, 4, 0, 0, time.UTC)}); err != nil {
		t.Fatal(err)
	}
	if _, err := b.Usage(context.Background(), &doublecrawl.UsageOptions{ByDay: true}); err != nil {
		t.Fatal(err)
	}
	got := rec.get()
	if q := got[0].url.Query(); q.Get("from") != "2026-11-01" || q.Get("to") != "2026-12-01" || q.Has("by") {
		t.Errorf("query %q", got[0].url.RawQuery)
	}
	if q := got[1].url.Query(); q.Get("by") != "day" || q.Has("from") || q.Has("to") {
		t.Errorf("query %q", got[1].url.RawQuery)
	}
}

func TestTimeoutRaisesAPITimeoutError(t *testing.T) {
	b, _ := fakeBillingWith(t, []doublecrawl.Option{doublecrawl.WithBillingTimeout(500 * time.Millisecond)}, answer{status: 200, delay: time.Minute})
	_, err := b.Balance(context.Background())
	if !errors.Is(err, doublecrawl.ErrTimeout) {
		t.Errorf("want timeout error, got %v", err)
	}
}

func TestBillingRetryServiceUnavailableWaitsOneSecond(t *testing.T) {
	b, rec := fakeBilling(t, answer{status: 503, body: []byte("busy")}, billingAnswer(t, "keys"))
	start := time.Now()
	if _, err := b.Keys(context.Background()); err != nil {
		t.Fatal(err)
	}
	if n := len(rec.get()); n != 2 {
		t.Errorf("%d requests, want 2", n)
	}
	if waited := time.Since(start); waited < time.Second {
		t.Errorf("waited %v, want 1 s", waited)
	}
}

func TestBillingRetryAfterZeroRetriesAtOnce(t *testing.T) {
	b, rec := fakeBilling(t, answer{status: 429, header: http.Header{"Retry-After": {"0"}}}, billingAnswer(t, "keys"))
	start := time.Now()
	if _, err := b.Keys(context.Background()); err != nil {
		t.Fatal(err)
	}
	if n := len(rec.get()); n != 2 {
		t.Errorf("%d requests, want 2", n)
	}
	if waited := time.Since(start); waited >= 500*time.Millisecond {
		t.Errorf("waited %v, want Retry-After 0 honoured", waited)
	}
}

func TestBillingNoRetryPastDeadline(t *testing.T) {
	b, rec := fakeBillingWith(t, []doublecrawl.Option{doublecrawl.WithBillingTimeout(3 * time.Second)},
		answer{status: 429, header: http.Header{"Retry-After": {"2"}}}, billingAnswer(t, "keys"))
	_, err := b.Keys(context.Background())
	var e *doublecrawl.Error
	if !errors.As(err, &e) || !errors.Is(err, doublecrawl.ErrRateLimit) || e.RetryAfter == nil || *e.RetryAfter != 2*time.Second {
		t.Errorf("want rate limit error with its retry after, got %v", err)
	}
	if n := len(rec.get()); n != 1 {
		t.Errorf("%d requests, want 1", n)
	}
}

func TestBillingProblemWithoutCode(t *testing.T) {
	b, _ := fakeBilling(t, answer{status: 403, body: []byte(`{"type":"about:blank","status":403,"title":"Forbidden","detail":"No access."}`)})
	_, err := b.Keys(context.Background())
	var e *doublecrawl.Error
	if !errors.As(err, &e) || e.Code != "unknown" || e.Message != "Forbidden: No access." {
		t.Errorf("got %v", err)
	}
}

func TestBillingBackoffDoubles(t *testing.T) {
	busy := answer{status: 503, body: []byte("busy")}
	b, rec := fakeBillingWith(t, []doublecrawl.Option{doublecrawl.WithMaxRetries(2)}, busy, busy, billingAnswer(t, "balance"))
	start := time.Now()
	if _, err := b.Balance(context.Background()); err != nil {
		t.Fatal(err)
	}
	if n := len(rec.get()); n != 3 {
		t.Errorf("%d requests, want 3", n)
	}
	if elapsed := time.Since(start); elapsed < 3*time.Second {
		t.Errorf("waited %v, want 1 s then 2 s", elapsed)
	}
}

func TestBillingCancelDuringRetryWait(t *testing.T) {
	b, _ := fakeBilling(t, answer{status: 503, body: []byte("busy")}, billingAnswer(t, "balance"))
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(200*time.Millisecond, cancel)
	_, err := b.Balance(ctx)
	if !errors.Is(err, context.Canceled) || !errors.Is(err, doublecrawl.ErrConnection) {
		t.Errorf("want a cancelled connection error, got %v", err)
	}
}

func TestFetchTimeoutLeavesBillingTimeout(t *testing.T) {
	b, _ := fakeBillingWith(t, []doublecrawl.Option{doublecrawl.WithBillingTimeout(300 * time.Millisecond), doublecrawl.WithTimeout(3 * time.Minute)},
		answer{status: 200, delay: 10 * time.Second})
	start := time.Now()
	if _, err := b.Balance(context.Background()); !errors.Is(err, doublecrawl.ErrTimeout) {
		t.Errorf("want timeout error, got %v", err)
	}
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Errorf("billing call took %v, want the 300 ms billing timeout", elapsed)
	}
}

func TestUsageJSONRoundTrip(t *testing.T) {
	b, _ := fakeBilling(t, billingAnswer(t, "usage-by-day"))
	usage, err := b.Usage(context.Background(), &doublecrawl.UsageOptions{ByDay: true})
	if err != nil {
		t.Fatal(err)
	}
	raw, err := json.Marshal(usage)
	if err != nil {
		t.Fatal(err)
	}
	var back doublecrawl.Usage
	if err := json.Unmarshal(raw, &back); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(&back, usage) {
		t.Errorf("round trip\n got %+v\nwant %+v", back, *usage)
	}
}

func TestBillingOutOfRangeRetryAfterIgnored(t *testing.T) {
	for _, value := range []string{"-5", "9223372036854775807"} {
		limited := answer{status: 429, header: http.Header{"Retry-After": {value}}, body: []byte(`{"status":429,"code":"rate_limited","title":"Too many requests"}`)}
		b, rec := fakeBilling(t, limited, billingAnswer(t, "balance"))
		start := time.Now()
		if _, err := b.Balance(context.Background()); err != nil {
			t.Fatalf("Retry-After %s: %v", value, err)
		}
		if elapsed := time.Since(start); elapsed < 900*time.Millisecond || len(rec.get()) != 2 {
			t.Errorf("Retry-After %s: %d requests after %v, want 2 after the default 1 s", value, len(rec.get()), elapsed)
		}
		b, _ = fakeBillingWith(t, []doublecrawl.Option{doublecrawl.WithMaxRetries(0)}, limited)
		_, err := b.Balance(context.Background())
		var e *doublecrawl.Error
		if !errors.As(err, &e) || e.RetryAfter != nil {
			t.Errorf("Retry-After %s: want no retry after, got %v", value, err)
		}
	}
}

func TestBillingUnreadableAnswerIsConnectionError(t *testing.T) {
	b, _ := fakeBilling(t, answer{status: 200, body: []byte("not json")})
	_, err := b.Balance(context.Background())
	var e *doublecrawl.Error
	if !errors.As(err, &e) || e.Kind != doublecrawl.KindConnection || e.Status != 200 || !errors.Is(err, doublecrawl.ErrConnection) {
		t.Errorf("want KindConnection with status 200, got %v", err)
	}
}
