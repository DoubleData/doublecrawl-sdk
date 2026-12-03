package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** An API key of the account. Immutable. */
public final class Key {
    private final String id;
    private final String name;
    private final String owner;
    private final String status;
    private final Instant createdAt;
    private final Instant lastUsedAt;

    @JsonCreator
    private Key(
            @JsonProperty(value = "id", required = true) String id,
            @JsonProperty(value = "name", required = true) String name,
            @JsonProperty(value = "owner", required = true) String owner,
            @JsonProperty(value = "status", required = true) String status,
            @JsonProperty(value = "createdAt", required = true) Instant createdAt,
            @JsonProperty(value = "lastUsedAt", required = true) Instant lastUsedAt) {
        this.id = id;
        this.name = name;
        this.owner = owner;
        this.status = status;
        this.createdAt = createdAt;
        this.lastUsedAt = lastUsedAt;
    }

    /**
     * @return the key's id, not the secret
     */
    public String id() {
        return id;
    }

    /**
     * @return the key's name
     */
    public String name() {
        return name;
    }

    /**
     * @return who created the key
     */
    public String owner() {
        return owner;
    }

    /**
     * @return {@code "active"}, {@code "expired"} or {@code "revoked"}
     */
    public String status() {
        return status;
    }

    /**
     * @return when the key was created
     */
    public Instant createdAt() {
        return createdAt;
    }

    /**
     * @return when the key was last used; empty when never
     */
    public Optional<Instant> lastUsedAt() {
        return Optional.ofNullable(lastUsedAt);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Key)) {
            return false;
        }
        Key other = (Key) o;
        return Objects.equals(id, other.id)
                && Objects.equals(name, other.name)
                && Objects.equals(owner, other.owner)
                && Objects.equals(status, other.status)
                && Objects.equals(createdAt, other.createdAt)
                && Objects.equals(lastUsedAt, other.lastUsedAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, owner, status, createdAt, lastUsedAt);
    }

    @Override
    public String toString() {
        return "Key{id="
                + id
                + ", name="
                + name
                + ", owner="
                + owner
                + ", status="
                + status
                + ", createdAt="
                + createdAt
                + ", lastUsedAt="
                + lastUsedAt
                + "}";
    }
}
