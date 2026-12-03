package doublecrawl

import (
	"fmt"
	"net/http"
	"os"
	"strings"
	"time"
)

// Version is the SDK version, sent in the User-Agent.
const Version = "0.1.0" // x-release-please-version

const (
	defaultBaseURL        = "https://api.doublecrawl.com"
	defaultBillingBaseURL = "https://app.doublecrawl.com/api/v1"
	defaultTimeout        = 165 * time.Second
	defaultBillingTimeout = 30 * time.Second
	// minTimeout leaves room for the up to 150 s the service spends on one request.
	minTimeout = 155 * time.Second
	userAgent  = "doublecrawl-sdk-go/" + Version
)

// Client calls DoubleCrawl. It is safe for concurrent use.
type Client struct {
	apiKey         string
	billingKey     string
	baseURL        string
	billingBaseURL string
	timeout        time.Duration
	billingTimeout time.Duration
	maxRetries     int
	httpClient     *http.Client
}

// String describes the client without its keys, so printing it with fmt cannot leak them.
func (c Client) String() string {
	return fmt.Sprintf("doublecrawl.Client{baseURL: %q, billingBaseURL: %q}", c.baseURL, c.billingBaseURL)
}

// GoString is String, for the %#v verb.
func (c Client) GoString() string { return c.String() }

// Option configures a Client.
type Option func(*Client)

// WithAPIKey sets the fetch key, without surrounding whitespace; when that leaves it
// empty, or it is not given, the DOUBLECRAWL_API_KEY environment variable is used.
func WithAPIKey(key string) Option { return func(c *Client) { c.apiKey = key } }

// WithBillingKey sets the Billing API key, without surrounding whitespace; when that
// leaves it empty, or it is not given, the DOUBLECRAWL_BILLING_KEY environment variable is used.
func WithBillingKey(key string) Option { return func(c *Client) { c.billingKey = key } }

// WithBaseURL sets the fetch service URL; the default is https://api.doublecrawl.com.
// New returns a KindConfiguration error unless it is an absolute http or https URL
// without a query or fragment.
func WithBaseURL(u string) Option { return func(c *Client) { c.baseURL = u } }

// WithBillingBaseURL sets the Billing API URL; the default is https://app.doublecrawl.com/api/v1.
// New returns a KindConfiguration error unless it is an absolute http or https URL
// without a query or fragment.
func WithBillingBaseURL(u string) Option { return func(c *Client) { c.billingBaseURL = u } }

// WithTimeout sets the time one Fetch may take, retries included; the default is 165 s, the minimum 155 s.
func WithTimeout(d time.Duration) Option { return func(c *Client) { c.timeout = d } }

// WithBillingTimeout sets the time one Billing call may take, retries included; the
// default is 30 s. It must be positive; WithTimeout never changes it.
func WithBillingTimeout(d time.Duration) Option { return func(c *Client) { c.billingTimeout = d } }

// WithMaxRetries sets how many times a failed Fetch or Billing call may be retried;
// the default is 1, and 0 turns retries off.
func WithMaxRetries(n int) Option { return func(c *Client) { c.maxRetries = n } }

// WithHTTPClient sets the HTTP client used for every call. The SDK never follows the
// service's redirects, whatever the client's CheckRedirect says, and ignores its
// Timeout: WithTimeout, WithBillingTimeout and ctx bound every call.
func WithHTTPClient(hc *http.Client) Option { return func(c *Client) { c.httpClient = hc } }

// New returns a Client. It returns a KindConfiguration error for an invalid option:
// a base URL that is not an absolute http or https URL without a query or fragment,
// a timeout under 155 s, a billing timeout that is not positive, or a negative retry
// count, or a key with a control character. A missing key is reported when its API
// is first called, not here.
func New(opts ...Option) (*Client, error) {
	c := &Client{
		baseURL:        defaultBaseURL,
		billingBaseURL: defaultBillingBaseURL,
		timeout:        defaultTimeout,
		billingTimeout: defaultBillingTimeout,
		maxRetries:     1,
	}
	for _, opt := range opts {
		opt(c)
	}
	c.apiKey = keyOrEnv(c.apiKey, "DOUBLECRAWL_API_KEY")
	c.billingKey = keyOrEnv(c.billingKey, "DOUBLECRAWL_BILLING_KEY")
	if hasControl(c.apiKey) {
		return nil, configurationError("the API key contains a control character")
	}
	if hasControl(c.billingKey) {
		return nil, configurationError("the Billing API key contains a control character")
	}
	if err := checkTimeout(c.timeout, KindConfiguration); err != nil {
		return nil, err
	}
	if c.billingTimeout <= 0 {
		return nil, configurationError("billing timeout must be positive, got %v", c.billingTimeout)
	}
	if c.maxRetries < 0 {
		return nil, configurationError("max retries must not be negative, got %d", c.maxRetries)
	}
	if err := checkBaseURL("base URL", c.baseURL); err != nil {
		return nil, err
	}
	if err := checkBaseURL("Billing base URL", c.billingBaseURL); err != nil {
		return nil, err
	}
	c.baseURL = strings.TrimRight(c.baseURL, "/")
	c.billingBaseURL = strings.TrimRight(c.billingBaseURL, "/")
	c.httpClient = noRedirects(c.httpClient)
	return c, nil
}

// noRedirects returns a copy of hc (or of a default client) that hands redirects back
// unfollowed, since a 3xx from the service is the target's answer, and that has no
// timeout of its own, since one under 155 s would cut calls the service may hold that long.
func noRedirects(hc *http.Client) *http.Client {
	var out http.Client
	if hc != nil {
		out = *hc
	}
	out.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	out.Timeout = 0
	return &out
}

// checkTimeout returns an error of the given kind for a fetch timeout under 155 s.
func checkTimeout(d time.Duration, kind Kind) error {
	if d < minTimeout {
		return &Error{Kind: kind, Message: fmt.Sprintf("timeout must be at least 155 s, got %v: the service spends up to 150 s per request", d)}
	}
	return nil
}

func checkBaseURL(name, raw string) error {
	if !httpURL(raw) || strings.ContainsAny(raw, "?#") {
		return configurationError("%s must be an absolute http or https URL without a query or fragment, got %q", name, raw)
	}
	return nil
}

// keyOrEnv returns key without surrounding whitespace, or the environment variable's
// value when that leaves it empty.
func keyOrEnv(key, env string) string {
	if key = strings.TrimSpace(key); key != "" {
		return key
	}
	return strings.TrimSpace(os.Getenv(env))
}

func hasControl(s string) bool {
	return strings.ContainsFunc(s, func(r rune) bool { return r < ' ' || r == 0x7f })
}
