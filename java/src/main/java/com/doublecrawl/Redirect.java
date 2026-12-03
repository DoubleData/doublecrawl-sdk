package com.doublecrawl;

/** What the service does when the target answers with a redirect. */
public enum Redirect {
    /** Follow the redirect and return the page it leads to. The default. */
    FOLLOW("follow"),
    /** Return the redirect itself as the page. */
    MANUAL("manual");

    private final String value;

    Redirect(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value.
     *
     * @return {@code "follow"} or {@code "manual"}
     */
    public String value() {
        return value;
    }
}
