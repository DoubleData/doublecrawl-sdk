package com.doublecrawl.errors;

import java.util.Optional;
import java.util.OptionalLong;

/** The service answered with an error. Subclasses narrow it down by status and code. */
public class ApiException extends DoubleCrawlException {
    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;
    private final String requestId;
    private final Long retryAfterMs;

    /**
     * Creates the exception.
     *
     * @param status HTTP status of the answer
     * @param code machine-readable error code
     * @param message human-readable description
     * @param requestId request id of the failed call, or {@code null}
     * @param retryAfterMs advised wait before trying again, or {@code null}
     */
    public ApiException(
            int status, String code, String message, String requestId, Long retryAfterMs) {
        super(message);
        this.status = status;
        this.code = code;
        this.requestId = requestId;
        this.retryAfterMs = retryAfterMs;
    }

    /**
     * @return the HTTP status of the answer
     */
    public int status() {
        return status;
    }

    /**
     * @return the machine-readable error code, {@code "unknown"} when the answer carried none
     */
    public String code() {
        return code;
    }

    /**
     * @return the request id of the failed call, when the service gave one
     */
    public Optional<String> requestId() {
        return Optional.ofNullable(requestId);
    }

    /**
     * @return how long the service advises waiting before trying again, in milliseconds
     */
    public OptionalLong retryAfterMs() {
        return retryAfterMs == null ? OptionalLong.empty() : OptionalLong.of(retryAfterMs);
    }

    /** The message followed by the status, code and, when known, the request id. */
    @Override
    public String toString() {
        return super.toString()
                + " (status "
                + status
                + ", code "
                + code
                + (requestId == null ? "" : ", request id " + requestId)
                + ")";
    }
}
