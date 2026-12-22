package com.doublecrawl.errors;

/**
 * The target's domain is on DoubleCrawl's restricted list (403 {@code target_blocked}, from routers
 * before ADR 0076). Not fetched and not billed, unless the URL redirected to a restricted domain:
 * then the fetch is billed and its content withheld. Never retried.
 */
public class TargetBlockedException extends PermissionDeniedException {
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
    public TargetBlockedException(
            int status, String code, String message, String requestId, Long retryAfterMs) {
        super(status, code, message, requestId, retryAfterMs);
    }
}
