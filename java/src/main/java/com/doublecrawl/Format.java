package com.doublecrawl;

/** The form the page's body comes back in. */
public enum Format {
    /** The body as the website sent it. The default. */
    RAW("raw"),
    /** The page converted to Markdown; see {@link Page#format()} for what came back. */
    MARKDOWN("markdown");

    private final String value;

    Format(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value.
     *
     * @return {@code "raw"} or {@code "markdown"}
     */
    public String value() {
        return value;
    }
}
