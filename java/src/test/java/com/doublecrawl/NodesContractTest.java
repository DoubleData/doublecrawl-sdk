package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import okhttp3.Headers;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Replays {@code contract/nodes.json}: rendezvous order, {@code /nodes} answers, merge, health. */
class NodesContractTest {
    @Test
    void testConstants() {
        JsonNode c = Fixtures.nodes().get("constants");
        assertEquals(c.get("steadyRefreshMs").asLong(), NodeSet.STEADY_REFRESH_MS);
        assertEquals(c.get("urgentRefreshMs").asLong(), NodeSet.URGENT_REFRESH_MS);
        assertEquals(c.get("absencesBeforeDrop").asInt(), NodeSet.ABSENCES_BEFORE_DROP);
        long[] backoff = new long[c.get("backoffMs").size()];
        for (int i = 0; i < backoff.length; i++) {
            backoff[i] = c.get("backoffMs").get(i).asLong();
        }
        assertArrayEquals(backoff, Selector.BACKOFF_MS);
        assertEquals(c.get("blackHoleWindowMs").asLong(), Selector.BLACK_HOLE_WINDOW_MS);
        assertEquals(c.get("queueWaitMs").asLong(), Route.QUEUE_WAIT_MS);
        assertEquals(c.get("queueMax").asInt(), Route.QUEUE_MAX);
        assertEquals(c.get("nodesTimeoutMs").asLong(), NodeSet.NODES_TIMEOUT_MS);
        assertEquals(c.get("nodesConnectTimeoutMs").asLong(), NodeSet.NODES_CONNECT_TIMEOUT_MS);
        assertEquals(c.get("connectTimeoutMs").asLong(), NodeSet.CONNECT_TIMEOUT_MS);
        assertEquals(c.get("maxNodes").asInt(), NodeSet.MAX_NODES);
        assertEquals(c.get("floorMarginMs").asLong(), Route.FLOOR_MARGIN_MS);
    }

    @TestFactory
    Stream<DynamicTest> testRendezvous() {
        return cases("rendezvous")
                .map(
                        r ->
                                DynamicTest.dynamicTest(
                                        r.get("name").asText(),
                                        () -> {
                                            List<String> ips = strings(r.get("ips"));
                                            Selector selector =
                                                    new Selector(() -> ips, () -> 0, new Random());
                                            assertEquals(
                                                    strings(r.get("order")),
                                                    selector.order(r.get("sessionId").asText()));
                                        }));
    }

    @TestFactory
    Stream<DynamicTest> testAnswers() {
        return cases("answers")
                .map(
                        a ->
                                DynamicTest.dynamicTest(
                                        a.get("name").asText(),
                                        () -> {
                                            Headers.Builder headers = new Headers.Builder();
                                            for (JsonNode h : a.get("headers")) {
                                                headers.add(h.get(0).asText(), h.get(1).asText());
                                            }
                                            List<String> got =
                                                    NodeSet.read(
                                                            a.get("status").asInt(),
                                                            headers.build(),
                                                            a.get("body")
                                                                    .asText()
                                                                    .getBytes(
                                                                            StandardCharsets
                                                                                    .UTF_8));
                                            JsonNode result = a.get("result");
                                            if (result.has("nodes")) {
                                                assertEquals(strings(result.get("nodes")), got);
                                            } else if (result.has("notServed")) {
                                                assertSame(NodeSet.NOT_SERVED, got);
                                            } else {
                                                assertNull(got);
                                            }
                                        }));
    }

    @TestFactory
    Stream<DynamicTest> testMerge() {
        return cases("merge")
                .map(
                        m ->
                                DynamicTest.dynamicTest(
                                        m.get("name").asText(),
                                        () -> {
                                            NodeSet set = new NodeSet(strings(m.get("start")));
                                            List<List<String>> sets = new ArrayList<>();
                                            for (JsonNode answer : m.get("answers")) {
                                                set.merge(strings(answer));
                                                sets.add(byIp(set.ips()));
                                            }
                                            List<List<String>> want = new ArrayList<>();
                                            m.get("sets").forEach(s -> want.add(strings(s)));
                                            assertEquals(want, sets);
                                        }));
    }

    @TestFactory
    Stream<DynamicTest> testHealth() {
        return cases("health")
                .map(h -> DynamicTest.dynamicTest(h.get("name").asText(), () -> health(h)));
    }

    private static void health(JsonNode h) {
        AtomicReference<List<String>> set = new AtomicReference<>(strings(h.get("ips")));
        long[] now = {0};
        Selector selector = new Selector(set::get, () -> now[0], new Random());
        for (JsonNode e : h.get("events")) {
            now[0] = e.get("at").asLong();
            String op = e.get("op").asText();
            String where = "at " + now[0] + " " + op;
            String ip = e.path("ip").asText(null);
            switch (op) {
                case "eject":
                    assertEquals(
                            e.get("returns").asBoolean(),
                            selector.eject(ip, reason(e.get("reason").asText())),
                            where);
                    break;
                case "success":
                    selector.succeeded(ip);
                    break;
                case "timeout":
                    assertEquals(e.get("returns").asBoolean(), selector.timedOut(ip), where);
                    break;
                case "reachable":
                    assertEquals(e.get("returns").asBoolean(), selector.reachable(ip), where);
                    break;
                case "prune":
                    set.set(strings(e.get("ips")));
                    selector.prune();
                    break;
                case "check":
                    assertEquals(strings(e.get("usable")), byIp(selector.order(null)), where);
                    JsonNode expiry = e.get("nextExpiry");
                    assertEquals(
                            expiry.isNull() ? null : expiry.asLong(), selector.nextExpiry(), where);
                    break;
                default:
                    throw new AssertionError("unknown op " + op);
            }
        }
    }

    private static Selector.Reason reason(String name) {
        switch (name) {
            case "connect":
                return Selector.Reason.CONNECT;
            case "reset":
                return Selector.Reason.RESET;
            case "black-hole":
                return Selector.Reason.BLACK_HOLE;
            default:
                throw new AssertionError("unknown reason " + name);
        }
    }

    private static Stream<JsonNode> cases(String section) {
        return StreamSupport.stream(Fixtures.nodes().get(section).spliterator(), false);
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(x -> out.add(x.asText()));
        return out;
    }

    private static List<String> byIp(List<String> ips) {
        List<String> sorted = new ArrayList<>(ips);
        sorted.sort(null);
        return sorted;
    }
}
