package com.doublecrawl.errors;

/**
 * No router node was usable: each one tried refused the connection, did not connect in time or
 * failed the TLS handshake, and none came back while the call waited. {@link #getCause()} is the
 * last node's error, if any. Retried as that error would be, and as a refused connection when no
 * node was tried.
 */
public class ApiUnavailableException extends ApiConnectionException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what went wrong
     * @param cause the last node's error, or null
     */
    public ApiUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
