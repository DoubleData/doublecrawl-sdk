package doublecrawl

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// maxBillingWait caps one wait between Billing retries.
const maxBillingWait = 30 * time.Second

// Billing reads the account's credits, usage, invoices, keys and agents from the
// Billing API with the Billing API key. Each call, retries included, gives up after
// the client's billing timeout (WithBillingTimeout, default 30 s), or sooner when ctx says so.
type Billing struct{ c *Client }

// String describes the Billing API without the client's keys.
func (b Billing) String() string { return "doublecrawl.Billing" }

// GoString is String, for the %#v verb.
func (b Billing) GoString() string { return b.String() }

// Billing returns the Billing API of the client.
func (c *Client) Billing() *Billing { return &Billing{c} }

// Balance is the account's credits.
type Balance struct {
	// Total is the credits left across all lots.
	Total int64 `json:"total,string"`
	Lots  []Lot `json:"lots"`
}

// Lot is one grant of credits.
type Lot struct {
	ID string `json:"id"`
	// Source is where the credits came from, as sent, e.g. "signup" or "bonus_2fa".
	Source    string `json:"source"`
	Amount    int64  `json:"amount,string"`
	Remaining int64  `json:"remaining,string"`
	// ExpiresAt is nil for credits that never expire.
	ExpiresAt *time.Time `json:"expiresAt"`
	CreatedAt time.Time  `json:"createdAt"`
}

// UsageOptions selects the usage to report. The zero value reports the default
// period by key.
type UsageOptions struct {
	// From is the first day reported; its date, in its own location, is sent.
	From time.Time
	// To is the day the period ends before (exclusive); its date, in its own location, is sent.
	To time.Time
	// ByDay reports one item per key or agent and day.
	ByDay bool
}

// Usage is the credits spent in a period, by key or agent.
type Usage struct {
	// From is the first day of the period, To the day after its last (exclusive).
	From time.Time `json:"-"`
	To   time.Time `json:"-"`
	// By is "key", or "day" when asked by day.
	By     string      `json:"by"`
	Items  []UsageItem `json:"items"`
	Totals UsageTotals `json:"totals"`
}

// UsageTotals sums a period's usage.
type UsageTotals struct {
	Requests int64 `json:"requests"`
	Credits  int64 `json:"credits,string"`
}

// UsageItem is the usage of one key or agent (and, by day, one day).
type UsageItem struct {
	// KeyID is set for a key, AgentID for an agent.
	KeyID   string `json:"keyId"`
	AgentID string `json:"agentId"`
	Name    string `json:"name"`
	// Day is the UTC day of the item when asked by day, else zero.
	Day      time.Time `json:"-"`
	Requests int64     `json:"requests"`
	Credits  int64     `json:"credits,string"`
}

// InvoicePage is one page of invoices, newest first.
type InvoicePage struct {
	Items []Invoice `json:"items"`
	// NextCursor fetches the next page; empty on the last one.
	NextCursor string `json:"nextCursor"`
}

// Invoice is one invoice. Number, Description, PDFURL and HostedURL may be empty.
type Invoice struct {
	ID string `json:"id"`
	// Date is when the invoice was issued.
	Date        time.Time `json:"date"`
	Number      string    `json:"number"`
	Description string    `json:"description"`
	AmountCents int64     `json:"amountCents"`
	// Status is the invoice's state as sent, e.g. "paid", "open" or "void".
	Status    string `json:"status"`
	PDFURL    string `json:"pdfUrl"`
	HostedURL string `json:"hostedUrl"`
}

// Key is one fetch API key.
type Key struct {
	ID    string `json:"id"`
	Name  string `json:"name"`
	Owner string `json:"owner"`
	// Status is the key's state as sent, e.g. "active", "expired" or "revoked".
	Status    string    `json:"status"`
	CreatedAt time.Time `json:"createdAt"`
	// LastUsedAt is nil for a key never used.
	LastUsedAt *time.Time `json:"lastUsedAt"`
}

// Agent is one connected agent.
type Agent struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	// Client is the agent's software, as sent, e.g. "claude-code" or "codex".
	Client string `json:"client"`
	// Owner may be empty.
	Owner string `json:"owner"`
	// Status is the agent's state as sent, e.g. "active" or "revoked".
	Status    string    `json:"status"`
	CreatedAt time.Time `json:"createdAt"`
	// LastUsedAt is nil for an agent never used.
	LastUsedAt *time.Time `json:"lastUsedAt"`
}

// Balance returns the account's credits.
func (b *Billing) Balance(ctx context.Context) (*Balance, error) {
	var out Balance
	if err := b.get(ctx, "/balance", nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// Usage returns the credits spent from opts.From up to, not including, opts.To.
// opts may be nil.
func (b *Billing) Usage(ctx context.Context, opts *UsageOptions) (*Usage, error) {
	query := url.Values{}
	if opts != nil {
		if !opts.From.IsZero() {
			query.Set("from", opts.From.Format(time.DateOnly))
		}
		if !opts.To.IsZero() {
			query.Set("to", opts.To.Format(time.DateOnly))
		}
		if opts.ByDay {
			query.Set("by", "day")
		}
	}
	var out Usage
	if err := b.get(ctx, "/usage", query, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// Invoices returns a page of invoices: the first for an empty cursor, else the
// page InvoicePage.NextCursor points to.
func (b *Billing) Invoices(ctx context.Context, cursor string) (*InvoicePage, error) {
	query := url.Values{}
	if cursor != "" {
		query.Set("cursor", cursor)
	}
	var out InvoicePage
	if err := b.get(ctx, "/invoices", query, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// Keys returns the account's fetch API keys.
func (b *Billing) Keys(ctx context.Context) ([]Key, error) {
	var out struct {
		Items []Key `json:"items"`
	}
	if err := b.get(ctx, "/keys", nil, &out); err != nil {
		return nil, err
	}
	return out.Items, nil
}

// Agents returns the account's connected agents.
func (b *Billing) Agents(ctx context.Context) ([]Agent, error) {
	var out struct {
		Items []Agent `json:"items"`
	}
	if err := b.get(ctx, "/agents", nil, &out); err != nil {
		return nil, err
	}
	return out.Items, nil
}

// UnmarshalJSON reads the period's dates.
func (u *Usage) UnmarshalJSON(data []byte) error {
	type plain Usage
	var wire struct {
		*plain
		From string `json:"from"`
		To   string `json:"to"`
	}
	wire.plain = (*plain)(u)
	if err := json.Unmarshal(data, &wire); err != nil {
		return err
	}
	var err error
	if u.From, err = parseDay(wire.From); err != nil {
		return err
	}
	u.To, err = parseDay(wire.To)
	return err
}

// UnmarshalJSON reads the item's day.
func (u *UsageItem) UnmarshalJSON(data []byte) error {
	type plain UsageItem
	var wire struct {
		*plain
		Day string `json:"day"`
	}
	wire.plain = (*plain)(u)
	if err := json.Unmarshal(data, &wire); err != nil {
		return err
	}
	var err error
	u.Day, err = parseDay(wire.Day)
	return err
}

// MarshalJSON writes the period's dates as YYYY-MM-DD, the form UnmarshalJSON reads.
func (u Usage) MarshalJSON() ([]byte, error) {
	type plain Usage
	return json.Marshal(struct {
		plain
		From string `json:"from"`
		To   string `json:"to"`
	}{plain(u), formatDay(u.From), formatDay(u.To)})
}

// MarshalJSON writes the item's day as YYYY-MM-DD, the form UnmarshalJSON reads.
func (u UsageItem) MarshalJSON() ([]byte, error) {
	type plain UsageItem
	return json.Marshal(struct {
		plain
		Day string `json:"day,omitempty"`
	}{plain(u), formatDay(u.Day)})
}

func formatDay(t time.Time) string {
	if t.IsZero() {
		return ""
	}
	return t.Format(time.DateOnly)
}

func parseDay(s string) (time.Time, error) {
	if s == "" {
		return time.Time{}, nil
	}
	return time.Parse(time.DateOnly, s)
}

// get calls the Billing API, retrying 429 and 503 answers, and decodes the answer into out.
func (b *Billing) get(ctx context.Context, path string, query url.Values, out any) error {
	c := b.c
	if c.billingKey == "" {
		return &Error{Kind: KindConfiguration, Message: "no billing key: pass WithBillingKey or set DOUBLECRAWL_BILLING_KEY (create one at https://app.doublecrawl.com/keys)"}
	}
	target := c.billingBaseURL + path
	if len(query) > 0 {
		target += "?" + query.Encode()
	}
	ctx, cancel := context.WithTimeout(ctx, c.billingTimeout)
	defer cancel()
	for attempt := 0; ; attempt++ {
		err := b.send(ctx, target, out)
		if err == nil {
			return nil
		}
		if attempt >= c.maxRetries || (err.Status != http.StatusTooManyRequests && err.Status != http.StatusServiceUnavailable) {
			return err
		}
		wait := time.Second << min(attempt, 5)
		if err.RetryAfter != nil {
			wait = *err.RetryAfter
		}
		// The reserve keeps the answer as the error when no time would be left to ask again.
		if !pause(ctx, min(wait, maxBillingWait), time.Second) {
			return waitError(ctx, err)
		}
	}
}

// send makes one call to the Billing API.
func (b *Billing) send(ctx context.Context, target string, out any) *Error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return &Error{Kind: KindConfiguration, Message: "invalid Billing base URL: " + err.Error()}
	}
	req.Header.Set("Authorization", "Bearer "+b.c.billingKey)
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", userAgent)
	resp, err := b.c.httpClient.Do(req)
	if err != nil {
		return transportError(err, 0, "")
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		return transportError(err, resp.StatusCode, "")
	}
	if resp.StatusCode >= 300 {
		return b.problem(resp, body)
	}
	if err := json.Unmarshal(body, out); err != nil {
		return &Error{Kind: KindConnection, Status: resp.StatusCode, Message: "unexpected Billing API answer: " + err.Error()}
	}
	return nil
}

// problem turns a Billing API error answer (application/problem+json) into an *Error.
func (b *Billing) problem(resp *http.Response, body []byte) *Error {
	var p struct {
		Code   string `json:"code"`
		Title  string `json:"title"`
		Detail string `json:"detail"`
	}
	if json.Unmarshal(body, &p) != nil {
		p.Code, p.Title, p.Detail = "", "", ""
	}
	if p.Code == "" {
		p.Code = "unknown"
	}
	message := p.Title
	if message == "" {
		message = fmt.Sprintf("Billing API answered %d", resp.StatusCode)
	}
	if p.Detail != "" {
		message += ": " + p.Detail
	}
	return &Error{
		Kind:       apiKind(resp.StatusCode, p.Code),
		Status:     resp.StatusCode,
		Code:       p.Code,
		Message:    strings.ReplaceAll(message, b.c.billingKey, "[redacted]"),
		RetryAfter: retryAfterSeconds(resp.Header),
	}
}
