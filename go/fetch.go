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
	"net/http"
	"regexp"
	"strconv"
	"strings"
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
		return nil, &Error{Kind: KindConfiguration, Message: "no API key: pass WithAPIKey or set DOUBLECRAWL_API_KEY"}
	}
	payload, _ := json.Marshal(wire) // cannot fail: strings, []byte and http.Header only
	requestID := opts.RequestID
	if requestID == "" {
		requestID = randomID()
	}

	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	for attempt := 0; ; attempt++ {
		page, err := c.send(ctx, payload, retryID(requestID, attempt), opts.SessionID)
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

// send makes one attempt of a Fetch.
func (c *Client) send(ctx context.Context, payload []byte, requestID, sessionID string) (*Page, *Error) {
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

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, transportError(err, 0, requestID)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, transportError(err, resp.StatusCode, requestID)
	}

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

// maxHeaderOrder is the longest headerOrder the service accepts.
const maxHeaderOrder = 64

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
	if len(opts.HeaderOrder) > maxHeaderOrder {
		return nil, validationError("HeaderOrder supports at most %d names, got %d", maxHeaderOrder, len(opts.HeaderOrder))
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
	method := strings.ToUpper(opts.Method)
	if method == "" {
		method = http.MethodGet
	}
	wire := &wireRequest{URL: target, Method: method, Headers: headers, HeaderOrder: opts.HeaderOrder, Body: opts.Body, Country: strings.ToLower(opts.Country)}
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
