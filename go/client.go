package doublecrawl

import (
	"context"
	"fmt"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"slices"
	"strings"
	"time"
)

// Version is the SDK version, sent in the User-Agent.
const Version = "0.1.0" // x-release-please-version

const (
	defaultBaseURL        = "https://api.doublecrawl.com"
	defaultBillingBaseURL = "https://app.doublecrawl.com/api/v1"
	defaultTimeout        = 95 * time.Second
	defaultBillingTimeout = 30 * time.Second
	// minTimeout leaves room for the up to 85 s the service spends on one request.
	minTimeout = 90 * time.Second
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
	// nodes is the WithNodes list: nil when not given, empty to turn routing off.
	nodes          []string
	route          *route // nil: by hostname
	nodeClients    *nodeClients
	connectTimeout time.Duration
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

// WithTimeout sets the time one Fetch may take, retries included; the default is 95 s, the minimum 90 s.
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

// WithNodes sets the IPv4 addresses of the API servers Fetch sends to, instead
// of finding them, also with an http base URL. With no address, every Fetch goes
// by the base URL's hostname. A proxy wins over it. See "Connections" in the README.
func WithNodes(ips ...string) Option {
	return func(c *Client) { c.nodes = append([]string{}, ips...) }
}

// New returns a Client. It returns a KindConfiguration error for an invalid option:
// a base URL that is not an absolute http or https URL without a query or fragment,
// a timeout under 90 s, a billing timeout that is not positive, or a negative retry
// count, a key with a control character, or a node that is not an IPv4 address. A
// missing key is reported when its API is first called, not here.
func New(opts ...Option) (*Client, error) {
	c := &Client{
		baseURL:        defaultBaseURL,
		billingBaseURL: defaultBillingBaseURL,
		timeout:        defaultTimeout,
		billingTimeout: defaultBillingTimeout,
		maxRetries:     1,
		connectTimeout: connectTimeout,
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
	for _, ip := range c.nodes {
		if !isIPv4(ip) {
			return nil, configurationError("nodes must be IPv4 addresses such as \"192.0.2.1\", got %q", ip)
		}
	}
	c.httpClient = noRedirects(c.httpClient)
	c.route = c.newRoute()
	return c, nil
}

// newRoute returns the routing over the API servers of Fetch, or nil to go by hostname: it
// applies over the WithNodes list when that is not empty, else when the base URL
// is https with a DNS name; never through a proxy or a transport that cannot dial
// a node.
func (c *Client) newRoute() *route {
	if c.nodes != nil && len(c.nodes) == 0 {
		return nil
	}
	base, err := url.Parse(c.baseURL)
	if err != nil {
		return nil
	}
	host := base.Hostname()
	if _, err := netip.ParseAddr(host); c.nodes == nil && (base.Scheme != "https" || err == nil || strings.EqualFold(host, "localhost")) {
		return nil
	}
	t, ok := c.httpClient.Transport.(*http.Transport)
	if c.httpClient.Transport == nil {
		t, ok = http.DefaultTransport.(*http.Transport)
	}
	//lint:ignore SA1019 a transport that dials TLS itself would get the node's IP as the address
	if !ok || t.DialTLSContext != nil || t.DialTLS != nil {
		return nil
	}
	if t.Proxy != nil {
		if proxy, err := t.Proxy(&http.Request{URL: base}); err != nil || proxy != nil {
			return nil
		}
	}
	c.nodeClients = &nodeClients{base: c.httpClient, transport: t, limit: c.connectTimeout, clients: map[string]*http.Client{}}
	return newRoute(routeOptions{host: host, fixed: slices.Compact(slices.Sorted(slices.Values(c.nodes))), fetchNodes: c.fetchNodes})
}

// fetchNodes asks the API server ip for the current list of nodes.
func (c *Client) fetchNodes(ip string) (ips []string, notServed, ok bool) {
	if c.apiKey == "" {
		return nil, false, false
	}
	ctx, cancel := context.WithTimeout(context.Background(), nodesTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.baseURL+"/nodes", nil)
	if err != nil {
		return nil, false, false
	}
	req.Header.Set("Authorization", "Bearer "+c.apiKey)
	req.Header.Set("User-Agent", userAgent)
	a, _, err := c.exchange(req, ip, nodesConnectTimeout)
	if err != nil {
		return nil, false, false
	}
	return readNodesAnswer(a.resp.StatusCode, a.resp.Header, a.body)
}

// noRedirects returns a copy of hc (or of a default client) that hands redirects back
// unfollowed, since a 3xx from the service is the target's answer, and that has no
// timeout of its own, since one under 90 s would cut calls the service may hold that long.
func noRedirects(hc *http.Client) *http.Client {
	var out http.Client
	if hc != nil {
		out = *hc
	}
	out.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	out.Timeout = 0
	return &out
}

// checkTimeout returns an error of the given kind for a fetch timeout under 90 s.
func checkTimeout(d time.Duration, kind Kind) error {
	if d < minTimeout {
		return &Error{Kind: kind, Message: fmt.Sprintf("timeout must be at least 90 s, got %v: the service spends up to 85 s per request", d)}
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
