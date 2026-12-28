package com.doublecrawl;

/** How much of the page the Markdown keeps. Needs {@link Format#MARKDOWN}. */
public enum Content {
    /** The whole page. The default. */
    FULL("full"),
    /** The page without what it marks up as menus, header, footer and asides. */
    MAIN("main");

    private final String value;

    Content(String value) {
        this.value = value;
    }

    /**
     * Returns the wire value.
     *
     * @return {@code "full"} or {@code "main"}
     */
    public String value() {
        return value;
    }
}
