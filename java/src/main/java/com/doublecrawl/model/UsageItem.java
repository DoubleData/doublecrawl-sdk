package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/** Usage of one key or agent, on one day when split by day. Immutable. */
public final class UsageItem {
    private final String keyId;
    private final String agentId;
    private final String name;
    private final LocalDate day;
    private final long requests;
    private final long credits;

    @JsonCreator
    private UsageItem(
            @JsonProperty(value = "keyId", required = true) String keyId,
            @JsonProperty(value = "agentId", required = true) String agentId,
            @JsonProperty(value = "name", required = true) String name,
            @JsonProperty("day") LocalDate day,
            @JsonProperty(value = "requests", required = true) long requests,
            @JsonProperty(value = "credits", required = true) long credits) {
        this.keyId = keyId;
        this.agentId = agentId;
        this.name = name;
        this.day = day;
        this.requests = requests;
        this.credits = credits;
    }

    /**
     * @return the API key's id, when the usage came from a key
     */
    public Optional<String> keyId() {
        return Optional.ofNullable(keyId);
    }

    /**
     * @return the agent's id, when the usage came from an agent
     */
    public Optional<String> agentId() {
        return Optional.ofNullable(agentId);
    }

    /**
     * @return the key's or agent's name
     */
    public String name() {
        return name;
    }

    /**
     * @return the UTC day, when the usage is split by day
     */
    public Optional<LocalDate> day() {
        return Optional.ofNullable(day);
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
        if (!(o instanceof UsageItem)) {
            return false;
        }
        UsageItem other = (UsageItem) o;
        return Objects.equals(keyId, other.keyId)
                && Objects.equals(agentId, other.agentId)
                && Objects.equals(name, other.name)
                && Objects.equals(day, other.day)
                && requests == other.requests
                && credits == other.credits;
    }

    @Override
    public int hashCode() {
        return Objects.hash(keyId, agentId, name, day, requests, credits);
    }

    @Override
    public String toString() {
        return "UsageItem{keyId="
                + keyId
                + ", agentId="
                + agentId
                + ", name="
                + name
                + ", day="
                + day
                + ", requests="
                + requests
                + ", credits="
                + credits
                + "}";
    }
}
