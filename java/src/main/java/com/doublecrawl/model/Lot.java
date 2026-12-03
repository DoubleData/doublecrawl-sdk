package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** One grant of credits, such as a purchase or a bonus. Immutable. */
public final class Lot {
    private final String id;
    private final String source;
    private final long amount;
    private final long remaining;
    private final Instant expiresAt;
    private final Instant createdAt;

    @JsonCreator
    private Lot(
            @JsonProperty(value = "id", required = true) String id,
            @JsonProperty(value = "source", required = true) String source,
            @JsonProperty(value = "amount", required = true) long amount,
            @JsonProperty(value = "remaining", required = true) long remaining,
            @JsonProperty(value = "expiresAt", required = true) Instant expiresAt,
            @JsonProperty(value = "createdAt", required = true) Instant createdAt) {
        this.id = id;
        this.source = source;
        this.amount = amount;
        this.remaining = remaining;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
    }

    /**
     * @return the lot's id
     */
    public String id() {
        return id;
    }

    /**
     * @return where the credits came from, such as {@code "signup"}
     */
    public String source() {
        return source;
    }

    /**
     * @return credits granted
     */
    public long amount() {
        return amount;
    }

    /**
     * @return credits not yet spent
     */
    public long remaining() {
        return remaining;
    }

    /**
     * @return when the remaining credits expire; empty when they never do
     */
    public Optional<Instant> expiresAt() {
        return Optional.ofNullable(expiresAt);
    }

    /**
     * @return when the lot was granted
     */
    public Instant createdAt() {
        return createdAt;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Lot)) {
            return false;
        }
        Lot other = (Lot) o;
        return Objects.equals(id, other.id)
                && Objects.equals(source, other.source)
                && amount == other.amount
                && remaining == other.remaining
                && Objects.equals(expiresAt, other.expiresAt)
                && Objects.equals(createdAt, other.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, source, amount, remaining, expiresAt, createdAt);
    }

    @Override
    public String toString() {
        return "Lot{id="
                + id
                + ", source="
                + source
                + ", amount="
                + amount
                + ", remaining="
                + remaining
                + ", expiresAt="
                + expiresAt
                + ", createdAt="
                + createdAt
                + "}";
    }
}
