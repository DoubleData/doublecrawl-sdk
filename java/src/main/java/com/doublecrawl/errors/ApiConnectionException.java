package com.doublecrawl.errors;

import java.util.OptionalInt;

/**
 * The service could not be reached, or something other than the service answered (no {@code
 * X-DD-Answered-By} header).
 */
public class ApiConnectionException extends DoubleCrawlException {
    private static final long serialVersionUID = 1L;

    private final Integer status;

    /**
     * Creates the exception for an answer that did not come from the service.
     *
     * @param message what went wrong
     * @param status HTTP status of the answer
     */
    public ApiConnectionException(String message, int status) {
        super(message);
        this.status = status;
    }

    /**
     * Creates the exception for a failed connection.
     *
     * @param message what went wrong
     * @param cause the underlying failure
     */
    public ApiConnectionException(String message, Throwable cause) {
        super(message, cause);
        this.status = null;
    }

    /**
     * @return the HTTP status, when an answer arrived
     */
    public OptionalInt status() {
        return status == null ? OptionalInt.empty() : OptionalInt.of(status);
    }
}
