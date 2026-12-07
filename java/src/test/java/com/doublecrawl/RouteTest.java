package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiUnavailableException;
import com.doublecrawl.errors.DoubleCrawlException;
import java.io.IOException;
import java.net.ConnectException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The scenarios S1-S18 of {@code contract/nodes.json} against a fake attempt, no sockets. */
class RouteTest {
    private static final String A = "10.0.0.1";
    private static final String B = "10.0.0.2";
    private static final String C = "10.0.0.3";
    private static final long FLOOR = FetchRequest.MIN_TIMEOUT.toMillis();
    private static final long[] SHORT_BACKOFF = {50, 100};
    private static final long[] LONG_BACKOFF = {60_000};

    /** A fake send: records the IPs it was given and fails as {@link #fail} says. */
    static final class Fake implements Route.Attempt<String> {
        final List<String> ips = Collections.synchronizedList(new ArrayList<>());
        volatile Map<String, Route.Kind> fail = Map.of();

        @Override
        public String send(String ip) throws Route.Failure {
            ips.add(String.valueOf(ip));
            Route.Kind kind = ip == null ? null : fail.get(ip);
            if (kind != null) {
                throw failure(kind);
            }
            return "answer from " + ip;
        }
    }

    static Route.Failure failure(Route.Kind kind) {
        IOException cause =
                kind == Route.Kind.CONNECT
                        ? new ConnectException("refused")
                        : new IOException(kind.name());
        return new Route.Failure(kind, new ApiConnectionException("failed: " + kind, cause));
    }

    private static Route fixed(long[] backoff, long queueWait, String... ips) {
        return new Route(
                "api.test",
                List.of(ips),
                ip -> null,
                h -> List.of(),
                new Random(1),
                backoff,
                queueWait);
    }

    private static long roomy() {
        return Route.now() + FLOOR + 60_000;
    }

    private static String send(Route route, String session, Fake fake) throws Route.Failure {
        return route.send(session, roomy(), true, null, fake);
    }

    private static boolean ejected(Route route, String ip) {
        synchronized (route) {
            return !route.selector.order(null).contains(ip);
        }
    }

    @Test
    void testS1SessionPinsANode() throws Exception {
        Route route = fixed(LONG_BACKOFF, 100, A, B, C);
        String first =
                new Selector(() -> List.of(A, B, C), () -> 0, new Random()).order("abc").get(0);
        Fake fake = new Fake();
        for (int i = 0; i < 10; i++) {
            assertEquals("answer from " + first, send(route, "abc", fake));
        }
        assertEquals(Collections.nCopies(10, first), fake.ips);
    }

    @Test
    void testNoSessionSpreadsAtRandom() throws Exception {
        Route route = fixed(LONG_BACKOFF, 100, A, B, C);
        Fake fake = new Fake();
        for (int i = 0; i < 30; i++) {
            send(route, null, fake);
        }
        assertEquals(Set.of(A, B, C), new HashSet<>(fake.ips));
    }

    @Test
    void testS2ToS4ConnectFailureFailsOver() throws Exception {
        Route route = fixed(LONG_BACKOFF, 100, A, B, C);
        List<String> order = new Selector(() -> List.of(A, B, C), () -> 0, new Random()).order("s");
        Fake fake = new Fake();
        fake.fail = Map.of(order.get(0), Route.Kind.CONNECT);
        assertEquals("answer from " + order.get(1), send(route, "s", fake));
        assertEquals(order.subList(0, 2), fake.ips);
        assertTrue(ejected(route, order.get(0)));
        assertFalse(ejected(route, order.get(1)));
    }

    @Test
    void testS5ResetGoesToTheRetryPolicy() {
        Route route = fixed(LONG_BACKOFF, 100, A, B);
        Fake fake = new Fake();
        fake.fail = Map.of(A, Route.Kind.RESET, B, Route.Kind.RESET);
        Route.Failure f = assertThrows(Route.Failure.class, () -> send(route, null, fake));
        assertEquals(Route.Kind.RESET, f.kind);
        assertEquals(1, fake.ips.size());
        assertTrue(ejected(route, fake.ips.get(0)));
    }

    @Test
    void testS6ReadTimeoutAndTheBlackHoleWindow() throws Exception {
        Route silent = fixed(LONG_BACKOFF, 100, A);
        Fake fake = new Fake();
        fake.fail = Map.of(A, Route.Kind.TIMEOUT, B, Route.Kind.TIMEOUT);
        assertEquals(
                Route.Kind.TIMEOUT,
                assertThrows(Route.Failure.class, () -> send(silent, null, fake)).kind);
        assertTrue(ejected(silent, A), "no success in the last 10 s: a black hole");

        Route answered = fixed(LONG_BACKOFF, 100, B);
        answered.send(null, roomy(), true, null, new Fake());
        assertThrows(Route.Failure.class, () -> send(answered, null, fake));
        assertFalse(ejected(answered, B), "a success within 10 s");
    }

    @Test
    void testS7AnyAnswerIsASuccess() throws Exception {
        Route route = fixed(LONG_BACKOFF, 100, A);
        Fake fake = new Fake();
        assertEquals("answer from " + A, send(route, null, fake));
        fake.fail = Map.of(A, Route.Kind.TIMEOUT);
        assertThrows(Route.Failure.class, () -> send(route, null, fake));
        assertFalse(ejected(route, A), "a timeout right after an answer is no black hole");
    }

    @Test
    void testS8AllFailedWaitsUntilABackoffEnds() throws Exception {
        Route route = fixed(SHORT_BACKOFF, 5_000, A, B);
        Fake fake = new Fake();
        AtomicInteger calls = new AtomicInteger();
        Route.Attempt<String> refusedTwice =
                ip -> {
                    if (calls.incrementAndGet() <= 2) {
                        throw failure(Route.Kind.CONNECT);
                    }
                    return fake.send(ip);
                };
        long start = System.nanoTime();
        assertTrue(route.send(null, roomy(), true, null, refusedTwice).startsWith("answer"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(ms >= 40 && ms < 2_000, "released after the 50 ms backoff, took " + ms);
        synchronized (route) {
            assertEquals(0, route.waiting);
        }
    }

    /**
     * A node this call failed that another call's success makes usable again does not send the call
     * round the nodes again at once: each pass waits for a backoff end.
     */
    @Test
    void testQueueDoesNotSpinOnNodesThisPassTried() throws Exception {
        Route route = fixed(SHORT_BACKOFF, 5_000, A, B);
        AtomicInteger calls = new AtomicInteger();
        Route.Attempt<String> refusedSixTimes =
                ip -> {
                    if (calls.incrementAndGet() > 1) {
                        // Another call's success on the node this pass tried before this one.
                        synchronized (route) {
                            route.selector.succeeded(A.equals(ip) ? B : A);
                        }
                    }
                    if (calls.get() <= 6) {
                        throw failure(Route.Kind.CONNECT);
                    }
                    return "answer from " + ip;
                };
        long start = System.nanoTime();
        assertTrue(route.send(null, roomy(), true, null, refusedSixTimes).startsWith("answer"));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals(7, calls.get());
        assertTrue(ms >= 100, "each pass waited for a backoff end, took " + ms);
    }

    @Test
    void testS9QueueFullFailsAtOnce() {
        Route route = fixed(LONG_BACKOFF, 5_000, A);
        synchronized (route) {
            route.waiting = Route.QUEUE_MAX;
        }
        Fake fake = new Fake();
        fake.fail = Map.of(A, Route.Kind.CONNECT);
        long start = System.nanoTime();
        ApiUnavailableException e =
                assertThrows(ApiUnavailableException.class, () -> send(route, null, fake));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_000);
        assertEquals(
                "could not connect to api.test: 1000 calls already wait for one; retry later",
                e.getMessage());
        assertTrue(e.getCause().getCause() instanceof ConnectException);
    }

    @Test
    void testS10WaitRunsOutConnectEjectedTriedAgain() throws Exception {
        Route route = fixed(LONG_BACKOFF, 100, A, B);
        AtomicInteger calls = new AtomicInteger();
        Route.Attempt<String> refusedTwice =
                ip -> {
                    if (calls.incrementAndGet() <= 2) {
                        throw failure(Route.Kind.CONNECT);
                    }
                    return "ok";
                };
        assertEquals("ok", route.send(null, roomy(), true, null, refusedTwice));
        assertEquals(3, calls.get());
    }

    @Test
    void testWaitRunsOutNoneProbeable() throws Exception {
        Route route = fixed(LONG_BACKOFF, 100, A, B);
        Fake fake = new Fake();
        fake.fail = Map.of(A, Route.Kind.RESET, B, Route.Kind.RESET);
        assertThrows(Route.Failure.class, () -> send(route, null, fake));
        assertThrows(Route.Failure.class, () -> send(route, null, fake));
        assertEquals(Set.of(A, B), new HashSet<>(fake.ips));
        // Both are out for a reset: they may have acted on a call, so the wait does not probe them.
        ApiUnavailableException e =
                assertThrows(ApiUnavailableException.class, () -> send(route, null, fake));
        assertEquals(2, fake.ips.size());
        assertTrue(e.getMessage().contains("none came back"), e.getMessage());
    }

    @Test
    void testS11WaitCannotStart() {
        Route route = fixed(LONG_BACKOFF, 5_000, A, B);
        Fake fake = new Fake();
        fake.fail = Map.of(A, Route.Kind.CONNECT, B, Route.Kind.CONNECT);
        long deadline = Route.now() + FLOOR + 30;
        ApiUnavailableException e =
                assertThrows(
                        ApiUnavailableException.class,
                        () -> route.send(null, deadline, true, null, fake));
        assertEquals(Set.of(A, B), new HashSet<>(fake.ips));
        assertEquals(
                2, fake.ips.size(), "every node tried, then no wait with under 50 ms to spare");
        assertTrue(e.getMessage().contains("less than 90000 ms"), e.getMessage());
        assertTrue(e.getCause().getCause() instanceof ConnectException);
    }

    @Test
    void testS12DnsGivesNothing() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        Route route =
                new Route(
                        "api.test",
                        null,
                        ip -> null,
                        h -> {
                            lookups.incrementAndGet();
                            return List.of();
                        });
        Fake fake = new Fake();
        assertEquals("answer from null", send(route, null, fake));
        assertEquals("answer from null", send(route, null, fake));
        assertEquals(1, lookups.get(), "not due again within 5 s");
        synchronized (route) {
            long last = route.nodes.lastRefresh;
            assertFalse(route.nodes.due(false, last + NodeSet.URGENT_REFRESH_MS - 1));
            assertTrue(route.nodes.due(false, last + NodeSet.URGENT_REFRESH_MS));
        }
    }

    @Test
    void testFirstLookupFeedsTheFirstCall() throws Exception {
        Route route = new Route("api.test", null, ip -> null, h -> List.of(A));
        Fake fake = new Fake();
        assertEquals("answer from " + A, send(route, null, fake));
    }

    @Test
    void testS13NodesNotServed() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        Route route =
                new Route(
                        "api.test",
                        null,
                        ip -> NodeSet.NOT_SERVED,
                        h -> {
                            lookups.incrementAndGet();
                            return List.of(A);
                        });
        send(route, null, new Fake());
        refreshAgain(route);
        assertEquals(2, lookups.get(), "DNS stays the source");
        synchronized (route) {
            assertTrue(route.nodes.notServed);
            long last = route.nodes.lastRefresh;
            assertFalse(route.nodes.due(true, last + NodeSet.URGENT_REFRESH_MS));
            assertTrue(route.nodes.due(true, last + NodeSet.STEADY_REFRESH_MS));
        }
    }

    @Test
    void testS14NodesBecomesTheSource() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        Route route =
                new Route(
                        "api.test",
                        null,
                        ip -> List.of(A, B),
                        h -> {
                            lookups.incrementAndGet();
                            return List.of(A);
                        });
        send(route, null, new Fake());
        refreshAgain(route);
        refreshAgain(route);
        assertEquals(1, lookups.get());
        synchronized (route) {
            assertEquals(Set.of(A, B), new HashSet<>(route.nodes.ips()));
            assertFalse(route.nodes.notServed);
        }
    }

    /** Makes a refresh due, starts it with a call, and waits for it to end. */
    private static void refreshAgain(Route route) throws Exception {
        // send returns once it knows a node, possibly before the refresh it started finishes and
        // stamps lastRefresh, which would overwrite the backdating below.
        awaitRefreshed(route);
        synchronized (route) {
            route.nodes.lastRefresh = Route.now() - NodeSet.STEADY_REFRESH_MS;
        }
        send(route, null, new Fake());
        awaitRefreshed(route);
    }

    private static void awaitRefreshed(Route route) throws InterruptedException {
        long end = Route.now() + 5_000;
        synchronized (route) {
            while (route.refreshing && Route.now() < end) {
                route.wait(10);
            }
            assertFalse(route.refreshing);
        }
    }

    @Test
    void testS15NodesAnswerEndsAConnectEjection() throws Exception {
        CountDownLatch queued = new CountDownLatch(1);
        AtomicInteger asked = new AtomicInteger();
        Route route =
                new Route(
                        "api.test",
                        null,
                        ip -> {
                            asked.incrementAndGet();
                            queued.await();
                            return List.of(A, B);
                        },
                        h -> List.of(A, B),
                        new Random(1),
                        LONG_BACKOFF,
                        5_000);
        AtomicInteger calls = new AtomicInteger();
        Route.Attempt<String> refusedTwice =
                ip -> {
                    if (calls.incrementAndGet() <= 2) {
                        throw failure(Route.Kind.CONNECT);
                    }
                    return "ok";
                };
        send(route, null, new Fake());
        awaitRefreshed(route);
        synchronized (route) {
            route.nodes.lastRefresh = Route.now() - NodeSet.STEADY_REFRESH_MS;
        }
        Thread opener =
                new Thread(
                        () -> {
                            try {
                                while (true) {
                                    synchronized (route) {
                                        if (route.waiting > 0) {
                                            break;
                                        }
                                    }
                                    Thread.sleep(5);
                                }
                            } catch (InterruptedException e) {
                                return;
                            }
                            queued.countDown();
                        });
        opener.start();
        long start = System.nanoTime();
        assertEquals("ok", route.send(null, roomy(), true, null, refusedTwice));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(ms < 2_000, "released by the /nodes answer, not the 5 s wait: " + ms);
        assertTrue(asked.get() >= 1);
        opener.join();
    }

    @Test
    void testS16NoFailoverUnderTheFloor() {
        Route route = fixed(LONG_BACKOFF, 5_000, A, B);
        Fake fake = new Fake();
        fake.fail = Map.of(A, Route.Kind.CONNECT, B, Route.Kind.CONNECT);
        DoubleCrawlException previous = failure(Route.Kind.CONNECT).error();
        long deadline = Route.now() + FLOOR - 1_000;
        ApiUnavailableException later =
                assertThrows(
                        ApiUnavailableException.class,
                        () -> route.send(null, deadline, false, previous, fake));
        assertEquals(List.of(), fake.ips);
        assertSame(previous, later.getCause());

        ApiUnavailableException first =
                assertThrows(
                        ApiUnavailableException.class,
                        () -> route.send(null, deadline, true, previous, fake));
        assertEquals(1, fake.ips.size(), "the first send is exempt");
        assertTrue(first.getMessage().contains("less than 90000 ms"), first.getMessage());
    }

    @Test
    void testS18ARetryIsANewSend() throws Exception {
        Route route = fixed(LONG_BACKOFF, 5_000, A, B, C);
        List<String> order = new Selector(() -> List.of(A, B, C), () -> 0, new Random()).order("s");
        Fake fake = new Fake();
        fake.fail = Map.of(order.get(0), Route.Kind.RESET, order.get(1), Route.Kind.CONNECT);
        Route.Failure reset = assertThrows(Route.Failure.class, () -> send(route, "s", fake));
        assertEquals(
                "answer from " + order.get(2),
                route.send("s", roomy(), false, reset.error(), fake));
        assertEquals(order, fake.ips);
    }

    @Test
    void testEightThreadsShareOneRoute() throws Exception {
        Route route =
                new Route(
                        "api.test",
                        List.of(A, B, C, "10.0.0.4"),
                        ip -> null,
                        h -> List.of(),
                        new Random(),
                        new long[] {1, 2},
                        50);
        Route.Kind[] kinds = Route.Kind.values();
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> answered = new ConcurrentHashMap<>();
        Route.Attempt<String> flaky =
                ip -> {
                    if (ThreadLocalRandom.current().nextInt(10) < 3) {
                        throw failure(kinds[ThreadLocalRandom.current().nextInt(kinds.length)]);
                    }
                    answered.merge(ip, 1, Integer::sum);
                    return ip;
                };
        List<Thread> threads = new ArrayList<>();
        for (int n = 0; n < 8; n++) {
            threads.add(
                    new Thread(
                            () -> {
                                for (int i = 0; i < 300; i++) {
                                    String session = i % 2 == 0 ? null : String.valueOf(i % 7);
                                    try {
                                        route.send(
                                                session,
                                                Route.now() + FLOOR + 200,
                                                true,
                                                null,
                                                flaky);
                                    } catch (Route.Failure | ApiUnavailableException e) {
                                        // expected outcomes of a flaky node
                                    } catch (Throwable e) {
                                        errors.add(e);
                                    }
                                }
                            }));
        }
        threads.forEach(Thread::start);
        for (Thread t : threads) {
            t.join();
        }
        assertEquals(List.of(), errors);
        assertFalse(answered.isEmpty());
        synchronized (route) {
            assertEquals(0, route.waiting);
        }
    }

    @Test
    void testUnavailableIsRetriedAsItsLastNodeError() {
        assertTrue(Retries.retryable(new ApiUnavailableException("none", null), "POST"));
        DoubleCrawlException refused = failure(Route.Kind.CONNECT).error();
        assertTrue(Retries.retryable(new ApiUnavailableException("none", refused), "POST"));
        DoubleCrawlException reset = failure(Route.Kind.RESET).error();
        assertFalse(Retries.retryable(new ApiUnavailableException("none", reset), "POST"));
        assertTrue(Retries.retryable(new ApiUnavailableException("none", reset), "GET"));
        DoubleCrawlException rejected =
                new ApiConnectionException(
                        "bad cert",
                        new javax.net.ssl.SSLPeerUnverifiedException(
                                "Hostname api.test not verified"));
        assertFalse(Retries.retryable(rejected, "GET"), "a rejected certificate is never retried");
        assertFalse(Retries.retryable(new ApiUnavailableException("none", rejected), "GET"));
        DoubleCrawlException untrusted =
                new ApiConnectionException(
                        "bad cert",
                        new javax.net.ssl.SSLHandshakeException("PKIX path building failed"));
        untrusted.getCause().initCause(new java.security.cert.CertificateException("untrusted"));
        assertFalse(Retries.retryable(untrusted, "GET"));
    }
}
