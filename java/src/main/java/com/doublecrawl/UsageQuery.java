package com.doublecrawl;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Which usage {@link Billing#usage(UsageQuery)} reports. Build it with {@link #builder()}; an empty
 * query gives the service's default period. Immutable and thread-safe.
 */
public final class UsageQuery {
    private final LocalDate from;
    private final LocalDate to;
    private final boolean byDay;

    private UsageQuery(Builder b) {
        from = b.from;
        to = b.to;
        byDay = b.byDay;
    }

    /**
     * @return a builder for a query with no dates, not split by day
     */
    public static Builder builder() {
        return new Builder();
    }

    Optional<LocalDate> from() {
        return Optional.ofNullable(from);
    }

    Optional<LocalDate> to() {
        return Optional.ofNullable(to);
    }

    boolean byDay() {
        return byDay;
    }

    /** Builds a {@link UsageQuery}. */
    public static final class Builder {
        private LocalDate from;
        private LocalDate to;
        private boolean byDay;

        private Builder() {}

        /**
         * @param from first UTC day to report, inclusive
         * @return this builder
         */
        public Builder from(LocalDate from) {
            this.from = from;
            return this;
        }

        /**
         * @param to UTC day to stop before, exclusive: {@code to(LocalDate.of(2026, 12, 1))} ends
         *     the report with November 30
         * @return this builder
         */
        public Builder to(LocalDate to) {
            this.to = to;
            return this;
        }

        /**
         * @param byDay whether to split each key's usage by day
         * @return this builder
         */
        public Builder byDay(boolean byDay) {
            this.byDay = byDay;
            return this;
        }

        /**
         * @return the query
         */
        public UsageQuery build() {
            return new UsageQuery(this);
        }
    }

    @Override
    public String toString() {
        return "UsageQuery{from=" + from + ", to=" + to + ", byDay=" + byDay + "}";
    }
}
