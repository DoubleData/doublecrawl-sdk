package doublecrawl

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// FetchOptions describes the request to the target. The zero value is a plain GET.
type FetchOptions struct {
	// Method is the target's HTTP method, upper-cased before sending; the default is GET.
	Method string
	// Header holds the headers for the target; every value of a name is sent, in order.
	// The SDK adds none, Accept-Encoding included.
	Header http.Header
	// HeaderOrder lists header names in the order they should be sent, each once; names
	// match case-insensitively. An http.Header has no order, so without it the service
	// sorts the application headers (Authorization, X-*, ...) by name. The service keeps
	// this order for application headers, places a browser's own headers where its
	// fingerprint profile does, sends headers not listed after those listed, and ignores
	// names not in Header. At most 64 names: the service refuses a longer list.
	HeaderOrder []string
	// Body is sent to the target as is; nil or empty sends none.
	Body []byte
	// Country is a two-letter country code for the exit, sent lower-cased; it takes
	// effect when the service honours it.
	Country string
	// SessionID sends calls from one exit address: 1 to 128 of [A-Za-z0-9._-].
	SessionID string
	// Redirect is "follow" (the default) or "manual".
	Redirect string
	// Format is "raw" (the default) or "markdown" to turn an HTML page into Markdown.
	// Check Page.Format: what is not HTML comes back as the website sent it.
	Format string
	// Content is "full" (the default) or "main" to leave out what the page marks up as
	// menu, header, footer and asides; "main" needs Format "markdown".
	Content string
	// RequestID identifies the call: 1 to 128 of [A-Za-z0-9._-]; the default is 32 random hex digits.
	RequestID string
	// Timeout overrides the client's timeout for this call; at least 90 s.
	Timeout time.Duration
}

var (
	headerNamePattern = regexp.MustCompile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
	idPattern         = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)
	countryPattern    = regexp.MustCompile(`^[A-Za-z]{2}$`)
)

// wireRequest is the JSON body of POST /request; field order is the wire order.
type wireRequest struct {
	URL         string      `json:"url"`
	Method      string      `json:"method"`
	Headers     http.Header `json:"headers"`
	HeaderOrder []string    `json:"headerOrder,omitempty"`
	Body        []byte      `json:"body,omitempty"`
	Country     string      `json:"country,omitempty"`
	Redirect    string      `json:"redirect,omitempty"`
	Format      string      `json:"format,omitempty"`
	Content     string      `json:"content,omitempty"`
}

// Fetch asks the service for target and returns the target's answer as a Page,
// whatever its status; check Page.Outcome or call Page.CheckOutcome. An answer
// from the service itself is returned as an *Error. opts may be nil.
func (c *Client) Fetch(ctx context.Context, target string, opts *FetchOptions) (*Page, error) {
	if opts == nil {
		opts = &FetchOptions{}
	}
	wire, err := buildRequest(target, opts)
	if err != nil {
		return nil, err
	}
	timeout := c.timeout
	if opts.Timeout != 0 {
		if err := checkTimeout(opts.Timeout, KindValidation); err != nil {
			return nil, err
		}
		timeout = opts.Timeout
	}
	if c.apiKey == "" {
		return nil, &Error{Kind: KindConfiguration, Message: "no API key: pass WithAPIKey or set DOUBLECRAWL_API_KEY (create one at https://app.doublecrawl.com/keys)"}
	}
	payload, _ := json.Marshal(wire) // cannot fail: strings, []byte and http.Header only
	requestID := opts.RequestID
	if requestID == "" {
		requestID = randomID()
	}

	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	var last *Error
	for attempt := 0; ; attempt++ {
		page, err := c.send(ctx, payload, retryID(requestID, attempt), opts.SessionID, attempt == 0, last)
		last = err
		if err == nil {
			return page, nil
		}
		if attempt >= c.maxRetries || !retryFetch(wire.Method, err) {
			return nil, err
		}
		if !pause(ctx, jittered(time.Second), minTimeout) {
			return nil, waitError(ctx, err)
		}
	}
}

// send makes one send of a Fetch: through the API servers when routing applies,
// else by hostname. previous is the error of the send before, if any.
func (c *Client) send(ctx context.Context, payload []byte, requestID, sessionID string, first bool, previous *Error) (*Page, *Error) {
	attempt := func(ip string) (*answer, *Error) { return c.attempt(ctx, payload, requestID, sessionID, ip) }
	var a *answer
	var err *Error
	if c.route == nil {
		a, err = attempt("")
	} else {
		deadline, _ := ctx.Deadline() // Fetch always sets one
		a, err = c.route.send(ctx, routeCall{sessionID, deadline, first, previous, requestID}, attempt)
	}
	if err != nil {
		return nil, err
	}
	return c.readAnswer(a, requestID)
}

// attempt sends the request once, to the API server ip, or by hostname when ip is
// empty, and reads the whole answer. A transport error carries how it failed.
func (c *Client) attempt(ctx context.Context, payload []byte, requestID, sessionID, ip string) (*answer, *Error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.baseURL+"/request", bytes.NewReader(payload))
	if err != nil {
		return nil, &Error{Kind: KindConfiguration, Message: "invalid base URL: " + err.Error()}
	}
	req.Header.Set("Authorization", "Bearer "+c.apiKey)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("User-Agent", userAgent)
	// The answer carries the target's Content-Encoding; identity keeps the Transport
	// from decoding it, so the body arrives as the target sent it.
	req.Header.Set("Accept-Encoding", "identity")
	req.Header.Set("X-DD-Request-Id", requestID)
	if sessionID != "" {
		req.Header.Set("X-DD-Session-Id", sessionID)
	}

	a, connected, err := c.exchange(req, ip, c.connectTimeout)
	if err != nil {
		status := 0
		if a != nil {
			status = a.resp.StatusCode
		}
		e := transportError(err, status, requestID)
		switch {
		case errors.Is(ctx.Err(), context.DeadlineExceeded):
			e.failure = failureTimeout
		case ctx.Err() != nil: // cancelled: says nothing about the node
		case connected:
			e.failure = failureReset
		default:
			e.failure = failureConnect
		}
		return nil, e
	}
	return a, nil
}

// errNotConnected is the cause of a send whose connection was not made in time.
var errNotConnected = errors.New("not connected")

// exchange sends req, to the API server ip or by hostname when ip is empty, and
// reads the whole answer. It fails when no connection is made, TLS included,
// within limit, on a transport that reports its connections (net/http's own; a
// RoundTripper of the caller's keeps its own limits). connected reports whether one
// was made: a failure after that may have reached the service. a is set when an
// answer began.
func (c *Client) exchange(req *http.Request, ip string, limit time.Duration) (a *answer, connected bool, err error) {
	ctx, cancel := context.WithCancelCause(req.Context())
	defer cancel(nil)
	var made atomic.Bool
	hc := c.httpClient
	if ip != "" {
		hc = c.nodeClients.get(ip)
	}
	rt := hc.Transport
	if rt == nil {
		rt = http.DefaultTransport
	}
	if _, ok := rt.(*http.Transport); ok {
		// Also counts a wait for a free connection under the transport's MaxConnsPerHost.
		timer := time.AfterFunc(limit, func() {
			if !made.Load() {
				cancel(fmt.Errorf("%w within %v", errNotConnected, limit))
			}
		})
		defer timer.Stop()
	}
	ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{GotConn: func(httptrace.GotConnInfo) { made.Store(true) }})
	resp, err := hc.Do(req.WithContext(ctx))
	if err == nil {
		defer resp.Body.Close()
		a = &answer{resp: resp}
		if a.body, err = io.ReadAll(resp.Body); err == nil {
			return a, true, nil
		}
	}
	if cause := context.Cause(ctx); errors.Is(cause, errNotConnected) {
		err = cause
	}
	return a, made.Load(), err
}

// nodeClients holds one HTTP client per API server, each on a clone of the
// client's transport whose dialer connects to the node's IP. The request keeps the
// base URL, so SNI, the certificate check and Host stay the base host's, and a
// pooled connection to one node is never used for a send meant for another.
type nodeClients struct {
	base      *http.Client
	transport *http.Transport
	// limit bounds each connect and TLS handshake to a node, also once the request
	// that started it has given up: net/http goes on dialling without it.
	limit time.Duration

	mu      sync.Mutex
	clients map[string]*http.Client
}

// get returns ip's client. There is one per IP ever routed to (64 per /nodes
// answer at most); none is dropped when an IP leaves the set.
func (n *nodeClients) get(ip string) *http.Client {
	n.mu.Lock()
	defer n.mu.Unlock()
	if hc, ok := n.clients[ip]; ok {
		return hc
	}
	t := n.transport.Clone()
	t.Proxy = nil // routing applies only without a proxy
	if t.TLSHandshakeTimeout == 0 || t.TLSHandshakeTimeout > n.limit {
		t.TLSHandshakeTimeout = n.limit
	}
	dial := t.DialContext
	//lint:ignore SA1019 a transport set up with the old Dial keeps using it
	if legacy := t.Dial; dial == nil && legacy != nil {
		dial = func(_ context.Context, network, addr string) (net.Conn, error) { return legacy(network, addr) }
	}
	if dial == nil {
		dial = (&net.Dialer{}).DialContext
	}
	t.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		_, port, err := net.SplitHostPort(addr)
		if err != nil {
			return nil, err
		}
		ctx, cancel := context.WithTimeout(ctx, n.limit)
		defer cancel()
		return dial(ctx, network, net.JoinHostPort(ip, port))
	}
	hc := *n.base
	hc.Transport = t
	n.clients[ip] = &hc
	return &hc
}

// readAnswer turns the service's answer into a Page or an *Error.
func (c *Client) readAnswer(a *answer, requestID string) (*Page, *Error) {
	resp, body := a.resp, a.body
	switch resp.Header.Get("X-DD-Answered-By") {
	case "target":
		return newPage(resp, body), nil
	case "double-router":
		return nil, c.serviceError(resp, body)
	}
	return nil, &Error{Kind: KindConnection, Status: resp.StatusCode, Message: "answer did not come from the service (no X-DD-Answered-By)", RequestID: requestID}
}

// httpURL reports whether s is an absolute http or https URL with a host and no
// space or control character. Beyond that it reads only the scheme and the
// authority, so any path, query or fragment passes as sent.
func httpURL(s string) bool {
	if strings.ContainsFunc(s, func(r rune) bool { return r <= ' ' || r == 0x7f }) {
		return false
	}
	scheme, rest, ok := strings.Cut(s, "://")
	if !ok || !strings.EqualFold(scheme, "http") && !strings.EqualFold(scheme, "https") {
		return false
	}
	authority := rest[:strings.IndexAny(rest+"/", "/?#")]
	host := authority[strings.LastIndex(authority, "@")+1:]
	var port string
	if strings.HasPrefix(host, "[") {
		end := strings.Index(host, "]")
		if end < 2 {
			return false
		}
		rest := host[end+1:]
		if host = host[:end+1]; rest != "" {
			if rest[0] != ':' {
				return false
			}
			port = rest[1:]
		}
	} else {
		host, port, _ = strings.Cut(host, ":")
	}
	return host != "" && validPort(port)
}

// validPort reports whether p, the text after the host's colon, is empty or a port
// of 1 to 5 digits in 1-65535.
func validPort(p string) bool {
	if p == "" {
		return true
	}
	n, err := strconv.Atoi(p)
	return err == nil && len(p) <= 5 && p[0] >= '0' && p[0] <= '9' && n >= 1 && n <= 65535
}

// headerOrderLimit is the longest headerOrder the service accepts.
const headerOrderLimit = 64

func buildRequest(target string, opts *FetchOptions) (*wireRequest, error) {
	if !httpURL(target) {
		return nil, validationError("url must be an absolute http or https URL, got %q", target)
	}
	headers, cloned := opts.Header, false
	for name, values := range opts.Header {
		if !headerNamePattern.MatchString(name) {
			return nil, validationError("invalid header name %q", name)
		}
		if values == nil {
			// A nil slice would marshal as null; clone so the caller's map stays untouched.
			if !cloned {
				headers, cloned = opts.Header.Clone(), true
			}
			headers[name] = []string{}
		}
	}
	if headers == nil {
		headers = http.Header{}
	}
	// The service answers 400 to a headerOrder of more than 64 names.
	if len(opts.HeaderOrder) > headerOrderLimit {
		return nil, validationError("HeaderOrder supports at most %d names, got %d", headerOrderLimit, len(opts.HeaderOrder))
	}
	seen := make(map[string]bool, len(opts.HeaderOrder))
	for _, name := range opts.HeaderOrder {
		if !headerNamePattern.MatchString(name) {
			return nil, validationError("invalid header name %q in HeaderOrder", name)
		}
		lower := strings.ToLower(name)
		if seen[lower] {
			return nil, validationError("header name %q appears twice in HeaderOrder", name)
		}
		seen[lower] = true
	}
	if opts.SessionID != "" && !idPattern.MatchString(opts.SessionID) {
		return nil, validationError("session id must be 1-128 characters of [A-Za-z0-9._-], got %q", opts.SessionID)
	}
	if opts.RequestID != "" && !idPattern.MatchString(opts.RequestID) {
		return nil, validationError("request id must be 1-128 characters of [A-Za-z0-9._-], got %q", opts.RequestID)
	}
	if opts.Country != "" && !countryPattern.MatchString(opts.Country) {
		return nil, validationError("country must be a two-letter code, got %q", opts.Country)
	}
	if opts.Redirect != "" && opts.Redirect != "follow" && opts.Redirect != "manual" {
		return nil, validationError(`redirect must be "follow" or "manual", got %q`, opts.Redirect)
	}
	if opts.Format != "" && opts.Format != "raw" && opts.Format != "markdown" {
		return nil, validationError(`format must be "raw" or "markdown", got %q`, opts.Format)
	}
	if opts.Content != "" && opts.Content != "full" && opts.Content != "main" {
		return nil, validationError(`content must be "full" or "main", got %q`, opts.Content)
	}
	if opts.Content == "main" && opts.Format != "markdown" {
		return nil, validationError(`content "main" needs format "markdown"`)
	}
	method := strings.ToUpper(opts.Method)
	if method == "" {
		method = http.MethodGet
	}
	wire := &wireRequest{URL: target, Method: method, Headers: headers, HeaderOrder: opts.HeaderOrder, Body: opts.Body, Country: strings.ToLower(opts.Country), Format: opts.Format, Content: opts.Content}
	if opts.Redirect == "manual" {
		wire.Redirect = "manual"
	}
	return wire, nil
}

// serviceError turns an answer of the service itself into an *Error.
func (c *Client) serviceError(resp *http.Response, body []byte) *Error {
	var answer struct {
		Code      string `json:"code"`
		Error     string `json:"error"`
		RequestID string `json:"requestId"`
	}
	if json.Unmarshal(body, &answer) != nil || answer.Code == "" {
		answer.Code, answer.Error = "unknown", ""
	}
	message := answer.Error
	if message == "" {
		message = answer.Code
	}
	requestID := resp.Header.Get("X-DD-Request-Id")
	if requestID == "" {
		requestID = answer.RequestID
	}
	retryAfter := retryAfterMs(resp.Header)
	retryNow := retryAfter != nil && *retryAfter == 0
	if retryAfter == nil {
		retryAfter = retryAfterSeconds(resp.Header)
	}
	return &Error{
		Kind:       apiKind(resp.StatusCode, answer.Code),
		Status:     resp.StatusCode,
		Code:       answer.Code,
		Message:    c.redact(message),
		RequestID:  requestID,
		RetryAfter: retryAfter,
		retryNow:   retryNow,
		rotated:    resp.Header.Get("X-DD-Session-State") == "rotated",
	}
}

// redact keeps the key out of a message the service may have echoed it into.
func (c *Client) redact(s string) string {
	return strings.ReplaceAll(s, c.apiKey, "[redacted]")
}

func transportError(err error, status int, requestID string) *Error {
	if errors.Is(err, context.DeadlineExceeded) {
		return &Error{Kind: KindTimeout, Status: status, Message: "request timed out", RequestID: requestID, cause: err}
	}
	return &Error{Kind: KindConnection, Status: status, Message: fmt.Sprintf("connection failed: %v", err), RequestID: requestID, cause: err}
}

func randomID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
