package com.doublecrawl;

/** What the target's answer meant, from {@code X-DD-Target-Outcome}. */
public enum Outcome {
    /** The target delivered the resource. */
    DELIVERED("delivered"),
    /** The target says the resource does not exist. */
    ABSENT("absent"),
    /** The target refused to deliver. */
    REFUSED("refused"),
    /** The service could not reach the target. */
    UNREACHED("unreached"),
    /** The target rejected the request itself. */
    REQUEST_ERROR("request_error"),
    /** The service sent no outcome, or one this SDK version does not know. */
    UNKNOWN("unknown");

    private final String value;

    Outcome(String value) {
        this.value = value;
    }

    /**
     * @return the wire value, such as {@code "delivered"}
     */
    public String value() {
        return value;
    }

    static Outcome of(String value) {
        for (Outcome outcome : values()) {
            if (outcome.value.equals(value)) {
                return outcome;
            }
        }
        return UNKNOWN;
    }
}
