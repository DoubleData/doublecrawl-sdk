package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.ApiTimeoutException;
import com.doublecrawl.errors.ApiUnavailableException;
import com.doublecrawl.errors.DoubleCrawlException;
import com.doublecrawl.errors.TargetUnreachedException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import okhttp3.Headers;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;

/**
 * Replays {@code contract/retry-advice.json} against the fetch retry rule, which is narrower than
 * the advice: a GET is sent again exactly for the {@code now} rows other than a rotated session; a
 * POST only after a refused connection or the untried-room 502.
 */
class RetryAdviceTest {
    private static final String NO_NODE = "no router node usable";
    private static final String REFUSED_ON_PIN =
            "differs from client: a target's answer is returned as a page, never retried";

    /** Rows this SDK cannot express or answers differently, with why. */
    private static final Map<String, String> ALLOWLIST =
            Map.of(
                    "the caller aborted",
                    "cannot be expressed: Java has no abort signal; an interrupted thread fails"
                            + " the wait before any retry",
                    "a refusal on the pin, session continued",
                    REFUSED_ON_PIN,
                    "a relayed 429 on the pin, session continued",
                    REFUSED_ON_PIN,
                    "a confined request error, relayed as a refusal on the pin",
                    REFUSED_ON_PIN,
                    "a refusal on the pin with a time: now carries none",
                    REFUSED_ON_PIN,
                    NO_NODE,
                    "differs from contract: nothing was written, retried at once");

    @Test
    void testRetryAdviceRows() throws IOException {
        List<String> mismatches = new ArrayList<>();
        Set<String> names = new HashSet<>();
        int checked = 0;
        for (JsonNode row : Fixtures.retryAdvice()) {
            String name = row.get("name").asText();
            names.add(name);
            if (ALLOWLIST.containsKey(name)) {
                continue;
            }
            JsonNode input = row.get("input");
            JsonNode advice = row.get("advice");
            String kind = input.at("/transport/kind").asText();
            boolean notReached = "connect".equals(kind);
            boolean now =
                    notReached
                            || !advice.isNull()
                                    && "now".equals(advice.get("when").asText())
                                    && !"session_rotated".equals(advice.get("why").asText());
            boolean postNow =
                    notReached
                            || (!advice.isNull()
                                    && "untried_room".equals(advice.get("why").asText()));
            DoubleCrawlException failure = failure(input);
            boolean get = failure != null && Retries.retryable(failure, "GET");
            boolean post = failure != null && Retries.retryable(failure, "POST");
            if (get != now || post != postNow) {
                mismatches.add(name + ": GET " + get + ", POST " + post);
            }
            checked++;
        }
        assertTrue(names.containsAll(ALLOWLIST.keySet()), "allowlist names a missing row");
        assertEquals(List.of(), mismatches);
        assertEquals(names.size() - ALLOWLIST.size(), checked);
    }

    /** The allowlisted no-node row still says {@code later}; this SDK sends it again at once. */
    @Test
    void testNoRouterNodeRowRetried() throws IOException {
        JsonNode row = null;
        for (JsonNode r : Fixtures.retryAdvice()) {
            if (NO_NODE.equals(r.get("name").asText())) {
                row = r;
            }
        }
        assertTrue(row != null, "missing row: " + NO_NODE);
        assertEquals("unavailable", row.at("/input/transport/kind").asText());
        assertEquals("later", row.at("/advice/when").asText());
        assertEquals("unavailable", row.at("/advice/why").asText());
        DoubleCrawlException failure = failure(row.get("input"));
        assertTrue(Retries.retryable(failure, "GET"));
        assertTrue(Retries.retryable(failure, "POST"));
    }

    /**
     * A POST's 502 target_unreached with X-DD-Retry-After-Ms 0, whose retry finds no node to try:
     * the unavailable error, caused by the retried 502, is sent again as nothing was reached.
     */
    @Test
    void testRetryNowThenNoNodeIsRetried() throws IOException {
        Headers.Builder headers =
                new Headers.Builder()
                        .add("X-DD-Answered-By", "double-router")
                        .add("X-DD-Retry-After-Ms", "0");
        DoubleCrawlException now =
                read(
                        502,
                        headers,
                        "{\"code\":\"target_unreached\"}".getBytes(StandardCharsets.UTF_8));
        assertTrue(Retries.retryable(now, "POST"));
        DoubleCrawlException previous = Retries.unwrap(now);
        assertInstanceOf(TargetUnreachedException.class, previous);

        Route route = new Route("api.test", List.of("192.0.2.1"), ip -> null, host -> List.of());
        synchronized (route) {
            route.selector.eject("192.0.2.1", Selector.Reason.BLACK_HOLE);
            route.waiting = Route.QUEUE_MAX;
        }
        ApiUnavailableException e =
                assertThrows(
                        ApiUnavailableException.class,
                        () ->
                                route.send(
                                        null,
                                        Route.now() + 120_000,
                                        false,
                                        previous,
                                        ip -> {
                                            throw new AssertionError("no node is usable");
                                        }));
        assertSame(previous, e.getCause());
        assertTrue(Retries.retryable(e, "POST"));
    }

    /** The failure a fetch sees for a row's input, or {@code null} for a page. */
    private static DoubleCrawlException failure(JsonNode input) throws IOException {
        Headers.Builder headers = new Headers.Builder();
        JsonNode transport = input.get("transport");
        if (transport != null) {
            switch (transport.get("kind").asText()) {
                case "connect":
                    return new ApiConnectionException("x", new ConnectException("refused"));
                case "reset":
                    return new ApiConnectionException("x", new SocketException("reset"));
                case "timeout":
                    return new ApiTimeoutException("x", new SocketTimeoutException());
                case "unavailable":
                    return unavailable();
                case "not-api":
                    return read(transport.get("status").asInt(), headers, new byte[0]);
                default:
                    throw new IllegalArgumentException(transport.toString());
            }
        }
        JsonNode service = input.get("service");
        if (service != null) {
            headers.add("X-DD-Answered-By", "double-router");
            if (service.has("sessionState")) {
                headers.add("X-DD-Session-State", service.get("sessionState").asText());
            }
            if (service.has("apiOutcome")) {
                headers.add("X-DD-Api-Outcome", service.get("apiOutcome").asText());
            }
            addAll(headers, service.get("headers"));
            String body = "{\"code\":\"" + service.get("code").asText() + "\"}";
            return read(
                    service.get("status").asInt(), headers, body.getBytes(StandardCharsets.UTF_8));
        }
        JsonNode target = input.get("target");
        addAll(headers, target.get("headers"));
        return read(target.get("status").asInt(), headers, new byte[0]);
    }

    /** The one node refuses; with only the 90 s floor left the call does not queue. */
    private static DoubleCrawlException unavailable() {
        Route route = new Route("api.test", List.of("192.0.2.1"), ip -> null, host -> List.of());
        try {
            route.send(
                    null,
                    Route.now() + 90_000,
                    true,
                    null,
                    ip -> {
                        throw new Route.Failure(
                                Route.Kind.CONNECT,
                                new ApiConnectionException("x", new ConnectException("refused")));
                    });
        } catch (ApiUnavailableException e) {
            return e;
        } catch (Route.Failure e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("expected ApiUnavailableException");
    }

    private static void addAll(Headers.Builder headers, JsonNode pairs) {
        if (pairs != null) {
            for (JsonNode pair : pairs) {
                headers.add(pair.get(0).asText(), pair.get(1).asText());
            }
        }
    }

    private static DoubleCrawlException read(int status, Headers.Builder headers, byte[] body)
            throws IOException {
        Response answer =
                new Response.Builder()
                        .request(new Request.Builder().url("http://127.0.0.1/request").build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(status)
                        .message("x")
                        .headers(headers.build())
                        .body(ResponseBody.create(body, null))
                        .build();
        try {
            Answers.read(answer, "rid");
            return null;
        } catch (ApiException e) {
            return Retries.mark(e, answer);
        } catch (DoubleCrawlException e) {
            return e;
        }
    }
}
