package com.doublecrawl;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import okhttp3.Headers;

/**
 * The API servers behind the base host: new IPs join at once, a known IP leaves after 3 answers
 * without it, and the set is never emptied by an answer. Pure state, no I/O and no locking; the
 * {@link Route} that owns it does both.
 */
final class NodeSet {
    static final long STEADY_REFRESH_MS = 30_000;
    static final long URGENT_REFRESH_MS = 5_000;
    static final int ABSENCES_BEFORE_DROP = 3;

    /** Most entries of a {@code /nodes} answer that are kept. */
    static final int MAX_NODES = 64;

    /** Bounds every connect (TLS handshake included), and the first DNS lookup of the nodes. */
    static final long CONNECT_TIMEOUT_MS = 5_000;

    /** Limits of a {@code /nodes} request: a hung node must not stall the shared refresh. */
    static final long NODES_TIMEOUT_MS = 5_000;

    static final long NODES_CONNECT_TIMEOUT_MS = 2_000;

    /** What {@link #read} returns when the service does not serve {@code /nodes}; compare by ==. */
    static final List<String> NOT_SERVED = Collections.unmodifiableList(new ArrayList<>());

    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])";
    private static final Pattern IPV4 = Pattern.compile(OCTET + "(\\." + OCTET + "){3}");

    private List<String> ips;
    private final Map<String, Integer> absences = new HashMap<>();

    /** When the last refresh ended, in ms of the route's clock; null before the first. */
    Long lastRefresh;

    /** The service answered that it does not serve {@code /nodes}: DNS stays the source. */
    boolean notServed;

    NodeSet(List<String> ips) {
        this.ips = List.copyOf(new LinkedHashSet<>(ips));
    }

    /**
     * @return whether {@code value} is an IPv4 address in dotted-quad form, without leading zeros
     *     or whitespace
     */
    static boolean isIpv4(String value) {
        return value != null && IPV4.matcher(value).matches();
    }

    /**
     * Reads a {@code /nodes} answer, untrusted input: {@code {"nodes":[{"ip":"…"}, …]}} with IPv4
     * entries only, duplicates folded, at most 64.
     *
     * @return the list (possibly empty); {@link #NOT_SERVED} for the service's own {@code 404};
     *     null for anything else
     */
    static List<String> read(int status, Headers headers, byte[] body) {
        if (status == 404 && "double-router".equals(headers.get("X-DD-Answered-By"))) {
            return NOT_SERVED;
        }
        if (status != 200) {
            return null;
        }
        JsonNode parsed;
        try {
            parsed =
                    Answers.MAPPER
                            .reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(body);
        } catch (IOException e) {
            return null;
        }
        JsonNode entries = parsed != null && parsed.isObject() ? parsed.get("nodes") : null;
        if (entries == null || !entries.isArray()) {
            return null;
        }
        Set<String> ips = new LinkedHashSet<>();
        for (JsonNode entry : entries) {
            JsonNode ip = entry.isObject() ? entry.get("ip") : null;
            if (ip != null && ip.isTextual() && isIpv4(ip.textValue())) {
                ips.add(ip.textValue());
            }
        }
        return ips.stream().limit(MAX_NODES).collect(Collectors.toList());
    }

    List<String> ips() {
        return ips;
    }

    /**
     * Merges a non-empty answer; an empty one changes nothing.
     *
     * @return whether the set changed
     */
    boolean merge(List<String> answer) {
        if (answer.isEmpty()) {
            return false;
        }
        Set<String> next = new LinkedHashSet<>(answer);
        for (String ip : next) {
            absences.remove(ip);
        }
        for (String ip : ips) {
            if (next.contains(ip)) {
                continue;
            }
            int missed = absences.getOrDefault(ip, 0) + 1;
            if (missed >= ABSENCES_BEFORE_DROP) {
                absences.remove(ip);
            } else {
                absences.put(ip, missed);
                next.add(ip);
            }
        }
        boolean changed = !next.equals(new HashSet<>(ips));
        ips = List.copyOf(next);
        return changed;
    }

    /**
     * @return whether a refresh is due at {@code now}: every 30 s, every 5 s when {@code urgent}
     *     (unless {@code /nodes} is not served) or while the set is empty
     */
    boolean due(boolean urgent, long now) {
        if (lastRefresh == null) {
            return true;
        }
        // A service without /nodes gains nothing from being asked faster.
        boolean fast = (urgent && !notServed) || ips.isEmpty();
        return now - lastRefresh >= (fast ? URGENT_REFRESH_MS : STEADY_REFRESH_MS);
    }
}
