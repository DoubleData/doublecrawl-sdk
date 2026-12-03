package com.doublecrawl;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiUnavailableException;
import com.doublecrawl.errors.DoubleCrawlException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Sends a fetch over the API servers: picks a node per send, fails over when a node was never
 * reached, queues calls while none is usable, and refreshes the node set in the background. Safe to
 * share between threads: one lock, this route's monitor, guards the set, the health and the queue.
 */
final class Route {
    /** The longest a call waits in the queue for a usable node. */
    static final long QUEUE_WAIT_MS = 10_000;

    /** Most calls of one client waiting in the queue; past it a call fails at once. */
    static final int QUEUE_MAX = 1_000;

    /** Keeps what follows a wait clear of the attempt floor by more than timer jitter. */
    static final long FLOOR_MARGIN_MS = 50;

    private static final long FLOOR_MS = FetchRequest.MIN_TIMEOUT.toMillis();
    private static final String BELOW_FLOOR =
            "less than " + FLOOR_MS + " ms of the call's timeout left";

    /** Runs the refreshes of every client, on daemon threads; at most one per client at a time. */
    private static final ExecutorService REFRESHES =
            Executors.newCachedThreadPool(
                    task -> {
                        Thread thread = new Thread(task, "doublecrawl-nodes");
                        thread.setDaemon(true);
                        return thread;
                    });

    /** How a send to a node failed: never connected, dropped after connecting, or out of time. */
    enum Kind {
        CONNECT,
        RESET,
        TIMEOUT
    }

    /** A send that failed at the transport: how, and the exception the caller sees. */
    static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;

        final Kind kind;

        Failure(Kind kind, DoubleCrawlException error) {
            super(error);
            this.kind = kind;
        }

        DoubleCrawlException error() {
            return (DoubleCrawlException) getCause();
        }
    }

    /** One send to a node, or by hostname when {@code ip} is null. */
    interface Attempt<T> {
        T send(String ip) throws Failure;
    }

    /** Asks one node for {@code /nodes}; answers as {@link NodeSet#read} does. */
    interface Ask {
        List<String> nodes(String ip) throws Exception;
    }

    /** The base host's IPv4 addresses. */
    interface Lookup {
        List<String> ipv4(String host) throws Exception;
    }

    private final String host;
    private final boolean fixed;
    private final Ask ask;
    private final Lookup lookup;
    private final long queueWaitMs;

    // Guarded by this.
    final NodeSet nodes;
    final Selector selector;
    int waiting;
    boolean refreshing;
    private long generation;

    /**
     * @param fixed the {@code nodes} option, which replaces discovery; null to discover them
     */
    Route(String host, List<String> fixed, Ask ask, Lookup lookup) {
        this(host, fixed, ask, lookup, new Random(), Selector.BACKOFF_MS, QUEUE_WAIT_MS);
    }

    Route(
            String host,
            List<String> fixed,
            Ask ask,
            Lookup lookup,
            Random random,
            long[] backoffMs,
            long queueWaitMs) {
        this.host = host;
        this.fixed = fixed != null;
        this.ask = ask;
        this.lookup = lookup;
        this.queueWaitMs = queueWaitMs;
        nodes = new NodeSet(fixed == null ? List.of() : fixed);
        selector = new Selector(nodes::ips, Route::now, random, backoffMs);
    }

    /**
     * @return milliseconds of a monotonic clock, the one deadlines are given in
     */
    static long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    /**
     * Sends through the nodes in order; by hostname while the set is empty.
     *
     * @param deadline when the whole call ends, in {@link #now()} milliseconds
     * @param firstSend whether this is the call's first send, which the attempt floor exempts
     * @param previous the error the retry policy sends again after: the cause of an {@code
     *     unavailable} before any node was tried
     * @throws Failure when a send fails in a way that is not moved to another node
     */
    <T> T send(
            String sessionId,
            long deadline,
            boolean firstSend,
            DoubleCrawlException previous,
            Attempt<T> attempt)
            throws Failure {
        List<String> order;
        synchronized (this) {
            refresh();
            // Only the first calls wait, for the first lookup, at most the connect timeout.
            long end = now() + NodeSet.CONNECT_TIMEOUT_MS;
            while (nodes.lastRefresh == null && nodes.ips().isEmpty() && now() < end) {
                await(end - now());
            }
            refresh();
            order = nodes.ips().isEmpty() ? null : selector.order(sessionId);
        }
        // Discovery never fails a call: with no node known, by hostname.
        if (order == null) {
            return attempt.send(null);
        }
        boolean exempt = firstSend;
        DoubleCrawlException last = previous;
        while (true) {
            long seen;
            synchronized (this) {
                seen = generation;
            }
            List<String> tried = new ArrayList<>(order.size());
            for (String ip : order) {
                if (!exempt && deadline - now() < FLOOR_MS) {
                    throw unavailable(BELOW_FLOOR, last);
                }
                exempt = false;
                tried.add(ip);
                T out;
                try {
                    out = attempt.send(ip);
                } catch (Failure f) {
                    if (!failed(ip, f.kind)) {
                        throw f;
                    }
                    // Never reached: the next node gets the same request, none of it was seen.
                    last = f.error();
                    continue;
                }
                synchronized (this) {
                    selector.succeeded(ip);
                }
                return out;
            }
            // A send after a wait is never the call's first: the floor applies.
            exempt = false;
            order = queue(sessionId, deadline, last, tried, seen);
        }
    }

    /**
     * Records a failed send to {@code ip} in its health.
     *
     * @return whether to fail over to the next node
     */
    private synchronized boolean failed(String ip, Kind kind) {
        boolean ejected;
        switch (kind) {
            case CONNECT:
                ejected = selector.eject(ip, Selector.Reason.CONNECT);
                break;
            case RESET:
                ejected = selector.eject(ip, Selector.Reason.RESET);
                break;
            default:
                ejected = selector.timedOut(ip);
        }
        if (ejected) {
            refresh();
        }
        return kind == Kind.CONNECT;
    }

    /**
     * Waits for a backoff to end, the set to change or a node to answer {@code /nodes} since
     * generation {@code seen} (taken before the call's last pass), then returns every node. A wait
     * that runs out with the floor left returns the nodes that never acted on a call; otherwise the
     * call ends {@code unavailable}.
     *
     * <p>Before any wait, only a usable node that the last pass did not try ({@code tried}) returns
     * at once: a node it tried waits for a release even when another call's success made it usable
     * again, or the call would go round the nodes, opening connects, until its floor.
     */
    private synchronized List<String> queue(
            String sessionId,
            long deadline,
            DoubleCrawlException last,
            List<String> tried,
            long seen) {
        long start = now();
        long until = Math.min(start + queueWaitMs, deadline - FLOOR_MS - FLOOR_MARGIN_MS);
        if (until <= start) {
            throw unavailable(BELOW_FLOOR, last);
        }
        if (waiting >= QUEUE_MAX) {
            throw unavailable(QUEUE_MAX + " calls already wait for one", last);
        }
        waiting++;
        boolean waited = false;
        try {
            while (true) {
                refresh();
                List<String> usable = selector.order(null);
                if (generation != seen
                        || (waited ? !usable.isEmpty() : !tried.containsAll(usable))) {
                    return selector.all(sessionId);
                }
                long t = now();
                if (t >= until) {
                    if (deadline - t >= FLOOR_MS) {
                        List<String> probe = selector.probeable(sessionId);
                        if (!probe.isEmpty()) {
                            return probe;
                        }
                    }
                    throw unavailable("none came back while the call waited", last);
                }
                Long expiry = selector.nextExpiry();
                await((expiry == null ? until : Math.min(until, expiry)) - t);
                waited = true;
            }
        } finally {
            waiting--;
        }
    }

    /** Waits on this route's monitor, which the caller holds. */
    private void await(long ms) {
        try {
            wait(Math.max(1, ms));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiConnectionException("interrupted while waiting for an API server", e);
        }
    }

    /** Wakes the queued calls: they try every node again. The caller holds the lock. */
    private void release() {
        generation++;
        notifyAll();
    }

    /** Starts a refresh when one is due; the caller holds the lock and never waits for it. */
    private void refresh() {
        boolean urgent = selector.nextExpiry() != null || waiting > 0;
        if (fixed || refreshing || !nodes.due(urgent, now())) {
            return;
        }
        refreshing = true;
        try {
            REFRESHES.execute(this::runRefresh);
        } catch (RejectedExecutionException e) {
            refreshing = false;
        }
    }

    /** Asks the nodes in turn until one answers a list or not served; else reads DNS. */
    private void runRefresh() {
        Boolean notServed = null;
        try {
            List<String> askOrder;
            synchronized (this) {
                askOrder = askOrder();
            }
            for (String ip : askOrder) {
                List<String> answer;
                try {
                    answer = ask.nodes(ip);
                } catch (Exception e) {
                    continue;
                }
                if (answer == null) {
                    continue;
                }
                synchronized (this) {
                    // A node that answers /nodes is reachable: its connect ejection ends.
                    if (selector.reachable(ip)) {
                        release();
                    }
                }
                if (answer == NodeSet.NOT_SERVED) {
                    notServed = true;
                    break;
                }
                if (!answer.isEmpty()) {
                    notServed = false;
                    apply(answer);
                    return;
                }
            }
            apply(lookup.ipv4(host));
        } catch (Exception e) {
            // Discovery never fails a call; the next refresh tries again.
        } finally {
            synchronized (this) {
                if (notServed != null) {
                    nodes.notServed = notServed;
                }
                nodes.lastRefresh = now();
                refreshing = false;
                // Wakes the first calls waiting for the first lookup; queued calls look again.
                notifyAll();
            }
        }
    }

    /** The nodes to ask for {@code /nodes}: usable ones first. The caller holds the lock. */
    private List<String> askOrder() {
        Set<String> usable = new HashSet<>(selector.order(null));
        List<String> out = new ArrayList<>();
        for (String ip : nodes.ips()) {
            if (usable.contains(ip)) {
                out.add(ip);
            }
        }
        for (String ip : nodes.ips()) {
            if (!usable.contains(ip)) {
                out.add(ip);
            }
        }
        return out;
    }

    private synchronized void apply(List<String> ips) {
        if (nodes.merge(ips)) {
            selector.prune();
            release();
        }
    }

    private ApiUnavailableException unavailable(String why, DoubleCrawlException last) {
        return new ApiUnavailableException(
                "could not connect to " + host + ": " + why + "; retry later", last);
    }
}
