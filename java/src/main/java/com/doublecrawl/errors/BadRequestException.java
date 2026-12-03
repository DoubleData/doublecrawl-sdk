package com.doublecrawl.errors;

/** The service rejected the request as malformed or not allowed (400, 404, 405, 408, 413, 422). */
public class BadRequestException extends ApiException {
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
    public BadRequestException(
            int status, String code, String message, String requestId, Long retryAfterMs) {
        super(status, code, message, requestId, retryAfterMs);
    }
}
