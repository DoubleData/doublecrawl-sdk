package com.doublecrawl.errors;

/**
 * Too many requests (429 {@code concurrency_limit_reached}), or the target's domain is paced (429
 * {@code target_rate_limited}, not billed).
 */
public class RateLimitException extends ApiException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param status HTTP status of the answer
     * @param code machine-readable error code
     * @param message human-readable description
     * @param requestId request id of the failed call, or {@code null}
     * @param retryAfterMs advised wait before trying again, or {@code null}
     */
    public RateLimitException(
            int status, String code, String message, String requestId, Long retryAfterMs) {
        super(status, code, message, requestId, retryAfterMs);
    }
}
