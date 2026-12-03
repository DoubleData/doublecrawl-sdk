package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/** Requests and credits spent in a period, per key or agent. Immutable. */
public final class Usage {
    private final LocalDate from;
    private final LocalDate to;
    private final String by;
    private final List<UsageItem> items;
    private final UsageTotals totals;

    @JsonCreator
    private Usage(
            @JsonProperty(value = "from", required = true) LocalDate from,
            @JsonProperty(value = "to", required = true) LocalDate to,
            @JsonProperty(value = "by", required = true) String by,
            @JsonProperty(value = "items", required = true) List<UsageItem> items,
            @JsonProperty(value = "totals", required = true) UsageTotals totals) {
        this.from = from;
        this.to = to;
        this.by = by;
        this.items = List.copyOf(items);
        this.totals = totals;
    }

    /**
     * @return first UTC day of the period, inclusive
     */
    public LocalDate from() {
        return from;
    }

    /**
     * @return UTC day after the period, exclusive
     */
    public LocalDate to() {
        return to;
    }

    /**
     * @return {@code "key"}, or {@code "day"} when split by day
     */
    public String by() {
        return by;
    }

    /**
     * @return one row per key or agent, and per day when split by day; unmodifiable
     */
    public List<UsageItem> items() {
        return items;
    }

    /**
     * @return the sums over all items
     */
    public UsageTotals totals() {
        return totals;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Usage)) {
            return false;
        }
        Usage other = (Usage) o;
        return Objects.equals(from, other.from)
                && Objects.equals(to, other.to)
                && Objects.equals(by, other.by)
                && Objects.equals(items, other.items)
                && Objects.equals(totals, other.totals);
    }

    @Override
    public int hashCode() {
        return Objects.hash(from, to, by, items, totals);
    }

    @Override
    public String toString() {
        return "Usage{from="
                + from
                + ", to="
                + to
                + ", by="
                + by
                + ", items="
                + items
                + ", totals="
                + totals
                + "}";
    }
}
