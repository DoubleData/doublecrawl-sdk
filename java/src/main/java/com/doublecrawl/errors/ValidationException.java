package com.doublecrawl.errors;

/** Raised before anything is sent when an argument is invalid. */
public class ValidationException extends DoubleCrawlException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what went wrong
     */
    public ValidationException(String message) {
        super(message);
    }
}
