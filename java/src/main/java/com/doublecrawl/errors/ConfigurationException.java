package com.doublecrawl.errors;

/** Raised when the client is missing configuration it needs, such as an API key. */
public class ConfigurationException extends DoubleCrawlException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what went wrong
     */
    public ConfigurationException(String message) {
        super(message);
    }
}
