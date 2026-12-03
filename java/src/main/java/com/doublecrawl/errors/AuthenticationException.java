package com.doublecrawl.errors;

/** The key is missing, unknown or revoked (401). */
public class AuthenticationException extends ApiException {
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
    public AuthenticationException(
            int status, String code, String message, String requestId, Long retryAfterMs) {
        super(status, code, message, requestId, retryAfterMs);
    }
}
