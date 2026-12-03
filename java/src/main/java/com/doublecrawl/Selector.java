package com.doublecrawl;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Orders router nodes for a call (rendezvous hashing per session, else random) and tracks their
 * health. Times are milliseconds of {@code now}. Not thread-safe; the {@link Route} that owns it
 * locks.
 */
final class Selector {
    /** Why a node was taken out of use: never reached, dropped after the request, or silent. */
    enum Reason {
        CONNECT,
        RESET,
        BLACK_HOLE
    }

    /** Backoff of an ejection by consecutive-ejection streak; the last one repeats. */
    static final long[] BACKOFF_MS = {5_000, 10_000, 20_000, 60_000};

    /** A timeout on a node that succeeded this recently is not a black hole. */
    static final long BLACK_HOLE_WINDOW_MS = 10_000;

    private static final class Health {
        int streak;
        long until;
        Reason reason;
        Long lastSuccess;
    }

    private static final Health NONE = new Health();

    private final Map<String, Health> health = new HashMap<>();
    private final Supplier<List<String>> current;
    private final LongSupplier now;
    private final Random random;
    private final long[] backoffMs;

    Selector(Supplier<List<String>> current, LongSupplier now, Random random) {
        this(current, now, random, BACKOFF_MS);
    }

    Selector(Supplier<List<String>> current, LongSupplier now, Random random, long[] backoffMs) {
        this.current = current;
        this.now = now;
        this.random = random;
        this.backoffMs = backoffMs;
    }

    /**
     * @return the usable nodes, in the order a call tries them
     */
    List<String> order(String sessionId) {
        List<String> ips = new ArrayList<>();
        for (String ip : current.get()) {
            if (usable(ip)) {
                ips.add(ip);
            }
        }
        return sorted(ips, sessionId);
    }

    /**
     * @return every node, ejected ones too
     */
    List<String> all(String sessionId) {
        return sorted(new ArrayList<>(current.get()), sessionId);
    }

    /**
     * @return usable nodes and those ejected only for never being reached: none of them can have
     *     acted on a call
     */
    List<String> probeable(String sessionId) {
        List<String> ips = new ArrayList<>();
        for (String ip : current.get()) {
            if (usable(ip) || get(ip).reason == Reason.CONNECT) {
                ips.add(ip);
            }
        }
        return sorted(ips, sessionId);
    }

    /**
     * Starts a backoff.
     *
     * @return false, changing nothing, inside a backoff already running
     */
    boolean eject(String ip, Reason reason) {
        long t = now.getAsLong();
        Health h = health.computeIfAbsent(ip, k -> new Health());
        if (h.until > t) {
            return false;
        }
        h.streak++;
        h.until = t + backoffMs[Math.min(h.streak, backoffMs.length) - 1];
        h.reason = reason;
        return true;
    }

    /** Ends any backoff and resets the streak, also inside a running backoff. */
    void succeeded(String ip) {
        Health h = new Health();
        h.lastSuccess = now.getAsLong();
        health.put(ip, h);
    }

    /**
     * The node answered {@code /nodes}: ends a {@code connect} ejection and resets its streak;
     * other ejections stand. Not a success for {@link #timedOut}.
     *
     * @return whether it ended a running backoff
     */
    boolean reachable(String ip) {
        Health h = health.get(ip);
        if (h == null || h.reason != Reason.CONNECT) {
            return false;
        }
        boolean running = h.until > now.getAsLong();
        h.streak = 0;
        h.until = 0;
        h.reason = null;
        return running;
    }

    /**
     * A call to the node timed out: ejects it as a black hole unless it succeeded in the last 10 s.
     *
     * @return whether it was ejected
     */
    boolean timedOut(String ip) {
        Long last = get(ip).lastSuccess;
        if (last != null && now.getAsLong() - last <= BLACK_HOLE_WINDOW_MS) {
            return false;
        }
        return eject(ip, Reason.BLACK_HOLE);
    }

    /**
     * @return when the earliest running backoff ends, or null when none runs
     */
    Long nextExpiry() {
        long t = now.getAsLong();
        Long min = null;
        for (String ip : current.get()) {
            long until = get(ip).until;
            if (until > t && (min == null || until < min)) {
                min = until;
            }
        }
        return min;
    }

    /** Drops the state of nodes no longer in the set. */
    void prune() {
        Set<String> live = new HashSet<>(current.get());
        health.keySet().retainAll(live);
    }

    private Health get(String ip) {
        return health.getOrDefault(ip, NONE);
    }

    private boolean usable(String ip) {
        return get(ip).until <= now.getAsLong();
    }

    private List<String> sorted(List<String> ips, String sessionId) {
        if (sessionId == null) {
            Collections.shuffle(ips, random);
            return ips;
        }
        Map<String, Long> weights = new HashMap<>();
        for (String ip : ips) {
            weights.put(ip, fnv1a64(sessionId + "\0" + ip));
        }
        // Weight descending (unsigned), ties by IP ascending.
        ips.sort(
                (a, b) -> {
                    int byWeight = Long.compareUnsigned(weights.get(b), weights.get(a));
                    return byWeight != 0 ? byWeight : a.compareTo(b);
                });
        return ips;
    }

    /** FNV-1a 64-bit over the UTF-8 bytes of {@code text}. */
    private static long fnv1a64(String text) {
        long h = 0xcbf29ce484222325L;
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            h = (h ^ (b & 0xff)) * 0x100000001b3L;
        }
        return h;
    }
}
