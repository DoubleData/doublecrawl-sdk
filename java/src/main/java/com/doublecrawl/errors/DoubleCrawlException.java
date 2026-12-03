package com.doublecrawl.errors;

/** Base of every exception this SDK raises. Unchecked. */
public class DoubleCrawlException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what went wrong
     */
    public DoubleCrawlException(String message) {
        super(message);
    }

    /**
     * Creates the exception.
     *
     * @param message what went wrong
     * @param cause the underlying failure
     */
    public DoubleCrawlException(String message, Throwable cause) {
        super(message, cause);
    }
}
