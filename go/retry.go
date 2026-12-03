package doublecrawl

import (
	"context"
	"crypto/tls"
	"errors"
	"math/rand/v2"
	"net/http"
	"strconv"
	"syscall"
	"time"
)

// retryID is the request id of attempt n: base for the first, else base.r<n>,
// with base cut so the whole stays within 128 characters.
func retryID(base string, n int) string {
	if n == 0 {
		return base
	}
	suffix := ".r" + strconv.Itoa(n)
	return base[:min(len(base), 128-len(suffix))] + suffix
}

// retryFetch reports whether a failed Fetch may be asked again now.
func retryFetch(method string, e *Error) bool {
	// A rotated session left the identity the call ran under: asking again is the
	// caller's choice, never an automatic one.
	if e.rotated {
		return false
	}
	idempotent := method == http.MethodGet || method == http.MethodHead
	switch e.Kind {
	case KindConnection:
		if errors.Is(e, syscall.ECONNREFUSED) {
			return true
		}
		return idempotent && (noAnswer(e.cause) || e.cause == nil && e.Status >= 500)
	case KindUnavailable:
		// As its last node's failure would be: a refused connect is, a rejected
		// certificate is not. With no node tried, nothing was reached.
		var last *Error
		return !errors.As(e.cause, &last) || retryFetch(method, last)
	case KindServer:
		// Any 500 of the service itself, whatever its code, as internal_error.
		return idempotent && e.Status == http.StatusInternalServerError
	case KindTargetUnreached:
		return e.retryNow
	}
	return false
}

// noAnswer reports whether a transport failure may have left the call unanswered.
// Every failure counts except setup errors, which a retry cannot mend: a rejected
// certificate, or a server that does not speak TLS.
func noAnswer(err error) bool {
	var certErr *tls.CertificateVerificationError
	var recordErr tls.RecordHeaderError
	return err != nil && !errors.As(err, &certErr) && !errors.As(err, &recordErr) && !errors.Is(err, http.ErrSchemeMismatch)
}

// waitError is the error a call ends with when it does not wait to retry: the
// cancellation when ctx was cancelled, else the last attempt's error.
func waitError(ctx context.Context, last *Error) *Error {
	if err := ctx.Err(); errors.Is(err, context.Canceled) {
		return transportError(err, 0, last.RequestID)
	}
	return last
}

// jittered returns d ± 20 %.
func jittered(d time.Duration) time.Duration {
	return time.Duration(float64(d) * (0.8 + 0.4*rand.Float64()))
}

// pause waits d and reports true, or reports false at once when ctx's deadline
// would leave less than reserve after the wait, or when ctx ends during it.
func pause(ctx context.Context, d, reserve time.Duration) bool {
	if deadline, ok := ctx.Deadline(); ok && time.Until(deadline)-d < reserve {
		return false
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
		return true
	case <-ctx.Done():
		return false
	}
}
