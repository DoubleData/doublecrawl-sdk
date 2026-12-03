package com.doublecrawl.errors;

import com.doublecrawl.Page;
import java.util.Objects;

/**
 * The target says the resource does not exist (outcome {@code absent}). Raised by {@link
 * Page#raiseForOutcome()}.
 */
public class AbsentException extends DoubleCrawlException {
    private static final long serialVersionUID = 1L;

    private final transient Page page;

    /**
     * Creates the exception.
     *
     * @param page the page the target answered with
     */
    public AbsentException(Page page) {
        super(
                "target answered "
                        + page.status()
                        + " ("
                        + Objects.requireNonNullElse(page.outcomeValue(), "no outcome")
                        + ")");
        this.page = page;
    }

    /**
     * @return the page the target answered with
     */
    public Page page() {
        return page;
    }
}
