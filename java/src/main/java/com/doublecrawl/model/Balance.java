package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;

/** The account's credits: the total and the lots it is made of. Immutable. */
public final class Balance {
    private final long total;
    private final List<Lot> lots;

    @JsonCreator
    private Balance(
            @JsonProperty(value = "total", required = true) long total,
            @JsonProperty(value = "lots", required = true) List<Lot> lots) {
        this.total = total;
        this.lots = List.copyOf(lots);
    }

    /**
     * @return credits remaining across all lots
     */
    public long total() {
        return total;
    }

    /**
     * @return the credit lots, unmodifiable
     */
    public List<Lot> lots() {
        return lots;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Balance)) {
            return false;
        }
        Balance other = (Balance) o;
        return total == other.total && Objects.equals(lots, other.lots);
    }

    @Override
    public int hashCode() {
        return Objects.hash(total, lots);
    }

    @Override
    public String toString() {
        return "Balance{total=" + total + ", lots=" + lots + "}";
    }
}
