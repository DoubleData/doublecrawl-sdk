package com.doublecrawl;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.ApiTimeoutException;
import com.doublecrawl.errors.ApiUnavailableException;
import com.doublecrawl.errors.DoubleCrawlException;
import com.doublecrawl.errors.ServerException;
import com.doublecrawl.errors.TargetUnreachedException;
import java.net.ConnectException;
import java.security.cert.CertificateException;
import java.util.concurrent.ThreadLocalRandom;
import javax.net.ssl.SSLPeerUnverifiedException;
import okhttp3.Response;

/** Which failed calls are sent again, and the waiting in between. */
final class Retries {
    private static final int MAX_ID_LENGTH = 128;

    private Retries() {}

    /**
     * A {@code 502 target_unreached} whose {@code X-DD-Retry-After-Ms} is 0: the service advises
     * trying again now. The fallback from {@code Retry-After} does not count.
     */
    static final class Now extends DoubleCrawlException {
        private static final long serialVersionUID = 1L;

        Now(TargetUnreachedException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * A service error under {@code X-DD-Session-State: rotated}: the session's identity changed, so
     * the call is not sent again unasked, whatever the error.
     */
    static final class Rotated extends DoubleCrawlException {
        private static final long serialVersionUID = 1L;

        Rotated(ApiException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * @return {@code error}, read from the service's {@code answer}, marked as {@link Rotated} or
     *     {@link Now} for {@link #retryable}
     */
    static DoubleCrawlException mark(ApiException error, Response answer) {
        if ("rotated".equals(answer.header("X-DD-Session-State"))) {
            return new Rotated(error);
        }
        Long advisedMs = Answers.parseLong(answer.header("X-DD-Retry-After-Ms"));
        if (error instanceof TargetUnreachedException && advisedMs != null && advisedMs == 0) {
            return new Now((TargetUnreachedException) error);
        }
        return error;
    }

    /**
     * @return the request id of attempt {@code attempt}: {@code <id>.r<n>} for retries, the id cut
     *     so that the whole stays within 128 characters
     */
    static String attemptId(String requestId, int attempt) {
        if (attempt == 0) {
            return requestId;
        }
        String suffix = ".r" + attempt;
        int keep = Math.min(requestId.length(), MAX_ID_LENGTH - suffix.length());
        return requestId.substring(0, keep) + suffix;
    }

    /**
     * Whether a fetch that failed with {@code failure} may be sent again now. Only failures where
     * the target was not reached qualify; a non-idempotent method is resent only when the service
     * certainly did not act on it. A rejected certificate is a setup error, never retried. No
     * usable router node is retried as its last node's error would be, and for any method when no
     * node was tried: its cause is then no connection error, such as the error the call retried.
     */
    static boolean retryable(DoubleCrawlException failure, String method) {
        boolean idempotent = "GET".equals(method) || "HEAD".equals(method);
        if (failure instanceof Rotated) {
            return false;
        }
        if (failure instanceof Now) {
            return true;
        }
        if (failure instanceof ApiUnavailableException) {
            Throwable last = failure.getCause();
            return !(last instanceof ApiConnectionException)
                    || retryable((DoubleCrawlException) last, method);
        }
        if (failure instanceof ServerException) {
            ServerException e = (ServerException) failure;
            return idempotent && e.status() == 500;
        }
        if (failure instanceof ApiTimeoutException
                || !(failure instanceof ApiConnectionException)) {
            return false;
        }
        if (certificateRejected(failure)) {
            return false;
        }
        if (failure.getCause() instanceof ConnectException) {
            return true;
        }
        ApiConnectionException e = (ApiConnectionException) failure;
        boolean noAnswer = e.status().isEmpty();
        return idempotent && (noAnswer || e.status().getAsInt() >= 500);
    }

    private static boolean certificateRejected(Throwable failure) {
        for (Throwable t = failure.getCause(); t != null; t = t.getCause()) {
            if (t instanceof SSLPeerUnverifiedException || t instanceof CertificateException) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return the exception the caller sees for {@code failure}
     */
    static DoubleCrawlException unwrap(DoubleCrawlException failure) {
        return failure instanceof Now || failure instanceof Rotated
                ? (DoubleCrawlException) failure.getCause()
                : failure;
    }

    /**
     * @return a fetch retry delay: one second, give or take 20 %
     */
    static long fetchDelayMs() {
        return ThreadLocalRandom.current().nextLong(800, 1201);
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiConnectionException("interrupted while waiting to retry", e);
        }
    }
}
