package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** A coding agent connected to the account. Immutable. */
public final class Agent {
    private final String id;
    private final String name;
    private final String client;
    private final String owner;
    private final String status;
    private final Instant createdAt;
    private final Instant lastUsedAt;

    @JsonCreator
    private Agent(
            @JsonProperty(value = "id", required = true) String id,
            @JsonProperty(value = "name", required = true) String name,
            @JsonProperty(value = "client", required = true) String client,
            @JsonProperty(value = "owner", required = true) String owner,
            @JsonProperty(value = "status", required = true) String status,
            @JsonProperty(value = "createdAt", required = true) Instant createdAt,
            @JsonProperty(value = "lastUsedAt", required = true) Instant lastUsedAt) {
        this.id = id;
        this.name = name;
        this.client = client;
        this.owner = owner;
        this.status = status;
        this.createdAt = createdAt;
        this.lastUsedAt = lastUsedAt;
    }

    /**
     * @return the agent's id
     */
    public String id() {
        return id;
    }

    /**
     * @return the agent's name
     */
    public String name() {
        return name;
    }

    /**
     * @return which agent program it is, such as {@code "claude-code"}
     */
    public String client() {
        return client;
    }

    /**
     * @return who connected the agent, when known
     */
    public Optional<String> owner() {
        return Optional.ofNullable(owner);
    }

    /**
     * @return {@code "active"} or {@code "revoked"}
     */
    public String status() {
        return status;
    }

    /**
     * @return when the agent was connected
     */
    public Instant createdAt() {
        return createdAt;
    }

    /**
     * @return when the agent was last used; empty when never
     */
    public Optional<Instant> lastUsedAt() {
        return Optional.ofNullable(lastUsedAt);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Agent)) {
            return false;
        }
        Agent other = (Agent) o;
        return Objects.equals(id, other.id)
                && Objects.equals(name, other.name)
                && Objects.equals(client, other.client)
                && Objects.equals(owner, other.owner)
                && Objects.equals(status, other.status)
                && Objects.equals(createdAt, other.createdAt)
                && Objects.equals(lastUsedAt, other.lastUsedAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, client, owner, status, createdAt, lastUsedAt);
    }

    @Override
    public String toString() {
        return "Agent{id="
                + id
                + ", name="
                + name
                + ", client="
                + client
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
