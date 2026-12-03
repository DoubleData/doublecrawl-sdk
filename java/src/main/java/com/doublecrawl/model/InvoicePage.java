package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** One page of invoices, newest first. Immutable. */
public final class InvoicePage {
    private final List<Invoice> items;
    private final String nextCursor;

    @JsonCreator
    private InvoicePage(
            @JsonProperty(value = "items", required = true) List<Invoice> items,
            @JsonProperty(value = "nextCursor", required = true) String nextCursor) {
        this.items = List.copyOf(items);
        this.nextCursor = nextCursor;
    }

    /**
     * @return the invoices on this page, unmodifiable
     */
    public List<Invoice> items() {
        return items;
    }

    /**
     * @return the cursor for the next page; empty on the last page
     */
    public Optional<String> nextCursor() {
        return Optional.ofNullable(nextCursor);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof InvoicePage)) {
            return false;
        }
        InvoicePage other = (InvoicePage) o;
        return Objects.equals(items, other.items) && Objects.equals(nextCursor, other.nextCursor);
    }

    @Override
    public int hashCode() {
        return Objects.hash(items, nextCursor);
    }

    @Override
    public String toString() {
        return "InvoicePage{items=" + items + ", nextCursor=" + nextCursor + "}";
    }
}
