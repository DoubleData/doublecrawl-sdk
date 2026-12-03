package com.doublecrawl.errors;

/** The call did not complete within its timeout. */
public class ApiTimeoutException extends ApiConnectionException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what went wrong
     * @param cause the underlying failure
     */
    public ApiTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
