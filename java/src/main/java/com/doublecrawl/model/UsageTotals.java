package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;

/** Sums over a {@link Usage} period. Immutable. */
public final class UsageTotals {
    private final long requests;
    private final long credits;

    @JsonCreator
    private UsageTotals(
            @JsonProperty(value = "requests", required = true) long requests,
            @JsonProperty(value = "credits", required = true) long credits) {
        this.requests = requests;
        this.credits = credits;
    }

    /**
     * @return requests made
     */
    public long requests() {
        return requests;
    }

    /**
     * @return credits spent
     */
    public long credits() {
        return credits;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof UsageTotals)) {
            return false;
        }
        UsageTotals other = (UsageTotals) o;
        return requests == other.requests && credits == other.credits;
    }

    @Override
    public int hashCode() {
        return Objects.hash(requests, credits);
    }

    @Override
    public String toString() {
        return "UsageTotals{requests=" + requests + ", credits=" + credits + "}";
    }
}
