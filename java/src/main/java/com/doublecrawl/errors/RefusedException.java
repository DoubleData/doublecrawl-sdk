package com.doublecrawl.errors;

import com.doublecrawl.Page;
import java.util.Objects;

/**
 * The target did not deliver (any outcome other than {@code delivered} or {@code absent}). Raised
 * by {@link Page#raiseForOutcome()}.
 */
public class RefusedException extends DoubleCrawlException {
    private static final long serialVersionUID = 1L;

    private final transient Page page;

    /**
     * Creates the exception.
     *
     * @param page the page the target answered with
     */
    public RefusedException(Page page) {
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
