package doublecrawl

import (
	"bytes"
	"compress/flate"
	"compress/gzip"
	"compress/zlib"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// Values of Page.Outcome. New values may appear: treat any outcome other than
// OutcomeDelivered and OutcomeAbsent as not delivered.
const (
	OutcomeDelivered    = "delivered"
	OutcomeAbsent       = "absent"
	OutcomeRefused      = "refused"
	OutcomeRequestError = "request_error"
	OutcomeUnreached    = "unreached"
)

// Values of Page.SessionState.
const (
	SessionNew       = "new"
	SessionContinued = "continued"
	SessionRotated   = "rotated"
)

// Page is the target's answer to a Fetch, relayed by the service.
type Page struct {
	// Status is the target's HTTP status.
	Status int
	// Header holds the target's headers; Set-Cookie values stay separate.
	// A gzip or deflate body arrives decoded, without Content-Encoding and Content-Length.
	Header http.Header
	// Body is the target's body, byte for byte (decoded from gzip or deflate), held
	// whole in memory.
	Body []byte
	// Outcome is the service's verdict as sent: one of the Outcome constants, or a newer value.
	Outcome string
	// RequestID identifies the call to the service.
	RequestID string
	// FinalURL is the URL after redirects, empty when the service reports none.
	FinalURL string
	// Redirects is how many redirects were followed, nil when the service reports none.
	Redirects *int
	// SessionID is the session the call ran in, empty without one.
	SessionID string
	// SessionState is the session's state as sent (SessionNew, SessionContinued or SessionRotated); empty without a session.
	SessionState string
	// Format is "markdown" when the body was turned into Markdown, "raw" when it is as the
	// website sent it; empty unless FetchOptions.Format "markdown" was asked for.
	Format string
	// FormatReason says why the body stayed "raw" ("not_html", "status", "empty",
	// "too_large", ...); empty otherwise. New values may appear.
	FormatReason string
	// RetryAfter is the service's advice on when to ask again: nil when it gave none,
	// zero to ask again now. The target's own Retry-After header is in Header, never read here.
	RetryAfter *time.Duration
}

// Text returns the body as UTF-8, with each invalid byte replaced by U+FFFD.
func (p *Page) Text() string {
	if utf8.Valid(p.Body) {
		return string(p.Body)
	}
	return string([]rune(string(p.Body)))
}

// JSON decodes the body into v.
func (p *Page) JSON(v any) error { return json.Unmarshal(p.Body, v) }

// CheckOutcome returns nil when the page was delivered, else an *Error of kind
// KindAbsent (outcome "absent") or KindRefused (any other outcome) carrying the page.
func (p *Page) CheckOutcome() error {
	if p.Outcome == OutcomeDelivered {
		return nil
	}
	kind := KindRefused
	if p.Outcome == OutcomeAbsent {
		kind = KindAbsent
	}
	return &Error{
		Kind:       kind,
		Status:     p.Status,
		Message:    fmt.Sprintf("target outcome %q", p.Outcome),
		RequestID:  p.RequestID,
		RetryAfter: p.RetryAfter,
		Page:       p,
	}
}

func newPage(resp *http.Response, body []byte) *Page {
	header := resp.Header.Clone()
	body = decodeBody(header, body)
	return &Page{
		Status:       resp.StatusCode,
		Header:       header,
		Body:         body,
		Outcome:      header.Get("X-DD-Target-Outcome"),
		RequestID:    header.Get("X-DD-Request-Id"),
		FinalURL:     header.Get("X-DD-Final-Url"),
		Redirects:    redirects(header),
		SessionID:    header.Get("X-DD-Session-Id"),
		SessionState: header.Get("X-DD-Session-State"),
		Format:       header.Get("X-DD-Format"),
		FormatReason: header.Get("X-DD-Format-Reason"),
		RetryAfter:   retryAfterMs(header),
	}
}

// decodeBody undoes gzip or deflate and drops the headers that described it.
// A body that fails to decode or would decode to more than 16 MiB, or any
// other encoding, is kept as sent.
func decodeBody(header http.Header, body []byte) []byte {
	var decoded []byte
	var err error
	switch strings.ToLower(strings.TrimSpace(header.Get("Content-Encoding"))) {
	case "gzip":
		decoded, err = readAll(gzip.NewReader(bytes.NewReader(body)))
	case "deflate":
		if decoded, err = readAll(zlib.NewReader(bytes.NewReader(body))); err != nil {
			decoded, err = readAll(flate.NewReader(bytes.NewReader(body)), nil)
		}
	default:
		return body
	}
	if err != nil {
		return body
	}
	header.Del("Content-Encoding")
	header.Del("Content-Length")
	return decoded
}

// maxDecodedBytes bounds a decoded body, so a small hostile body cannot exhaust memory.
const maxDecodedBytes = 16 << 20

var errTooLarge = errors.New("decoded body larger than 16 MiB")

func readAll(r io.Reader, err error) ([]byte, error) {
	if err != nil {
		return nil, err
	}
	decoded, err := io.ReadAll(io.LimitReader(r, maxDecodedBytes+1))
	if err == nil && len(decoded) > maxDecodedBytes {
		err = errTooLarge
	}
	return decoded, err
}

// retryAfterMs reads X-DD-Retry-After-Ms; nil when it is absent or not a duration.
func retryAfterMs(header http.Header) *time.Duration {
	return headerDuration(header.Get("X-DD-Retry-After-Ms"), time.Millisecond)
}

// retryAfterSeconds reads the service's Retry-After seconds; nil when it is absent or not a duration.
func retryAfterSeconds(header http.Header) *time.Duration {
	return headerDuration(header.Get("Retry-After"), time.Second)
}

// headerDuration reads a count of unit; nil when it is not an integer, negative, or
// too large for a time.Duration.
func headerDuration(value string, unit time.Duration) *time.Duration {
	n, err := strconv.ParseInt(value, 10, 64)
	if err != nil || n < 0 || n > math.MaxInt64/int64(unit) {
		return nil
	}
	d := time.Duration(n) * unit
	return &d
}

// redirects reads X-DD-Redirects; nil when it is absent or not a number.
func redirects(header http.Header) *int {
	n, err := strconv.Atoi(header.Get("X-DD-Redirects"))
	if err != nil {
		return nil
	}
	return &n
}
