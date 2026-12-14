package doublecrawl

import (
	"fmt"
	"strings"
	"time"
)

// Kind classifies an *Error.
type Kind string

// Error kinds. The API kinds (KindBadRequest to KindAPI) come from an answer of
// the service itself; errors.Is(err, ErrAPI) matches all of them.
const (
	KindValidation          Kind = "validation"
	KindConfiguration       Kind = "configuration"
	KindConnection          Kind = "connection"
	KindTimeout             Kind = "timeout"
	KindUnavailable         Kind = "unavailable"
	KindBadRequest          Kind = "bad_request"
	KindAuthentication      Kind = "authentication"
	KindPermissionDenied    Kind = "permission_denied"
	KindTargetBlocked       Kind = "target_blocked"
	KindInsufficientCredits Kind = "insufficient_credits"
	KindLimitReached        Kind = "limit_reached"
	KindRateLimit           Kind = "rate_limit"
	KindTargetUnreached     Kind = "target_unreached"
	KindServer              Kind = "server"
	KindAPI                 Kind = "api"
	KindAbsent              Kind = "absent"
	KindRefused             Kind = "refused"
)

// Sentinels for errors.Is. Each matches the *Error values of its kind;
// ErrAPI matches every API kind, ErrConnection also matches KindTimeout and
// KindUnavailable, and ErrPermissionDenied also matches KindTargetBlocked.
var (
	ErrValidation          = &Error{Kind: KindValidation}
	ErrConfiguration       = &Error{Kind: KindConfiguration}
	ErrConnection          = &Error{Kind: KindConnection}
	ErrTimeout             = &Error{Kind: KindTimeout}
	ErrUnavailable         = &Error{Kind: KindUnavailable}
	ErrBadRequest          = &Error{Kind: KindBadRequest}
	ErrAuthentication      = &Error{Kind: KindAuthentication}
	ErrPermissionDenied    = &Error{Kind: KindPermissionDenied}
	ErrTargetBlocked       = &Error{Kind: KindTargetBlocked}
	ErrInsufficientCredits = &Error{Kind: KindInsufficientCredits}
	ErrLimitReached        = &Error{Kind: KindLimitReached}
	ErrRateLimit           = &Error{Kind: KindRateLimit}
	ErrTargetUnreached     = &Error{Kind: KindTargetUnreached}
	ErrServer              = &Error{Kind: KindServer}
	ErrAPI                 = &Error{Kind: KindAPI}
	ErrAbsent              = &Error{Kind: KindAbsent}
	ErrRefused             = &Error{Kind: KindRefused}
)

var sentinels = map[*Error]bool{
	ErrValidation: true, ErrConfiguration: true, ErrConnection: true, ErrTimeout: true, ErrUnavailable: true,
	ErrBadRequest: true, ErrAuthentication: true, ErrPermissionDenied: true, ErrTargetBlocked: true, ErrInsufficientCredits: true,
	ErrLimitReached: true, ErrRateLimit: true, ErrTargetUnreached: true, ErrServer: true,
	ErrAPI: true, ErrAbsent: true, ErrRefused: true,
}

// Error is every error the SDK returns.
type Error struct {
	// Kind classifies the error; errors.Is against the sentinels reads it.
	Kind Kind
	// Status is the HTTP status of the answer, zero when there was none.
	Status int
	// Code is the service's error code; "unknown" when its body was not the expected JSON.
	Code string
	// Message describes the error; it never contains a key.
	Message string
	// RequestID identifies the call to the service.
	RequestID string
	// RetryAfter is how long the service asks to wait before trying again: nil when it
	// gave no time, zero to try again now.
	RetryAfter *time.Duration
	// Page is the target's answer, set for KindAbsent and KindRefused.
	Page  *Page
	cause error
	// retryNow is set when the service's X-DD-Retry-After-Ms itself said 0.
	retryNow bool
	// failure is how a send to an API server failed, for its health.
	failure string
	// rotated is set when the answer's X-DD-Session-State said the session rotated.
	rotated bool
}

// Error returns "doublecrawl: <message> (status N, code C, request id R)", leaving out
// the details that are not set.
func (e *Error) Error() string {
	message := e.Message
	if message == "" {
		message = string(e.Kind)
	}
	var details []string
	if e.Status != 0 {
		details = append(details, fmt.Sprintf("status %d", e.Status))
	}
	if e.Code != "" {
		details = append(details, "code "+e.Code)
	}
	if e.RequestID != "" {
		details = append(details, "request id "+e.RequestID)
	}
	if len(details) == 0 {
		return "doublecrawl: " + message
	}
	return fmt.Sprintf("doublecrawl: %s (%s)", message, strings.Join(details, ", "))
}

// Unwrap returns the transport error behind a connection or timeout error, or
// the last API server's error behind an unavailable one.
func (e *Error) Unwrap() error { return e.cause }

// Is reports whether target is the sentinel for e's kind (or ErrAPI for an API kind,
// ErrConnection for a timeout or an unavailable error, or ErrPermissionDenied for a
// blocked target).
func (e *Error) Is(target error) bool {
	t, ok := target.(*Error)
	if !ok || !sentinels[t] {
		return false
	}
	switch t.Kind {
	case e.Kind:
		return true
	case KindAPI:
		return e.isAPI()
	case KindConnection:
		return e.Kind == KindTimeout || e.Kind == KindUnavailable
	case KindPermissionDenied:
		return e.Kind == KindTargetBlocked
	}
	return false
}

func (e *Error) isAPI() bool {
	switch e.Kind {
	case KindBadRequest, KindAuthentication, KindPermissionDenied, KindTargetBlocked, KindInsufficientCredits,
		KindLimitReached, KindRateLimit, KindTargetUnreached, KindServer, KindAPI:
		return true
	}
	return false
}

// apiKind maps a status and code from the service to the kind of error.
func apiKind(status int, code string) Kind {
	switch {
	case status == 400 || status == 404 || status == 405 || status == 408 || status == 413 || status == 422:
		return KindBadRequest
	case status == 401:
		return KindAuthentication
	case status == 402 && code == "credits_exhausted":
		return KindInsufficientCredits
	case status == 402:
		return KindLimitReached
	case status == 403 && code == "target_blocked":
		return KindTargetBlocked
	case status == 403:
		return KindPermissionDenied
	case status == 429:
		return KindRateLimit
	case status == 502 && code == "target_unreached":
		return KindTargetUnreached
	case status >= 500:
		return KindServer
	}
	return KindAPI
}

func configurationError(format string, args ...any) *Error {
	return &Error{Kind: KindConfiguration, Message: fmt.Sprintf(format, args...)}
}

func validationError(format string, args ...any) *Error {
	return &Error{Kind: KindValidation, Message: fmt.Sprintf(format, args...)}
}
