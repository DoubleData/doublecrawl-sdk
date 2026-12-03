package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.ServerException;
import com.doublecrawl.errors.TargetUnreachedException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class RetryTest {
    private static final String KEY = "ddr_retry_test_key";

    private MockWebServer server;
    private DoubleCrawl client;

    @BeforeEach
    void start() throws IOException {
        server = new MockWebServer();
        server.start();
        client = builder(local(server)).build();
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        server.close();
    }

    /** Pins the address: OkHttp tries another route, such as ::1, after a failed connection. */
    private static String local(MockWebServer server) {
        return "http://127.0.0.1:" + server.getPort() + "/";
    }

    private static DoubleCrawl.Builder builder(String baseUrl) {
        return DoubleCrawl.builder().apiKey(KEY).baseUrl(baseUrl).env(name -> null);
    }

    private static MockResponse delivered() {
        return new MockResponse()
                .addHeader("X-DD-Answered-By", "target")
                .addHeader("X-DD-Target-Outcome", "delivered")
                .setBody("ok");
    }

    private static MockResponse internalError() {
        return new MockResponse()
                .setResponseCode(500)
                .addHeader("X-DD-Answered-By", "double-router")
                .setBody("{\"code\":\"internal_error\",\"error\":\"internal error\"}");
    }

    @Test
    void testRetryInternalErrorGetOnce() throws Exception {
        server.enqueue(internalError());
        server.enqueue(delivered());

        Page page =
                client.fetch(FetchRequest.builder("https://example.com/").requestId("rid").build());

        assertEquals("ok", page.text());
        assertEquals(2, server.getRequestCount());
        assertEquals("rid", server.takeRequest().getHeader("X-DD-Request-Id"));
        assertEquals("rid.r1", server.takeRequest().getHeader("X-DD-Request-Id"));
    }

    @Test
    void testRetryAnyService500GetOnce() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(500)
                        .addHeader("X-DD-Answered-By", "double-router")
                        .setBody("{\"code\":\"something_new\"}"));
        server.enqueue(delivered());

        assertEquals("ok", client.fetch("https://example.com/").text());
        assertEquals(2, server.getRequestCount());
    }

    @Test
    void testNoRetryInternalErrorPost() {
        server.enqueue(internalError());
        server.enqueue(delivered());

        ServerException e =
                assertThrows(
                        ServerException.class,
                        () ->
                                client.fetch(
                                        FetchRequest.builder("https://example.com/")
                                                .method("POST")
                                                .build()));

        assertEquals("internal_error", e.code());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void testRetryMissingAnsweredBy5xxGetOnly() {
        server.enqueue(new MockResponse().setResponseCode(502).setBody("bad gateway"));
        server.enqueue(delivered());
        assertEquals("ok", client.fetch("https://example.com/").text());

        server.enqueue(new MockResponse().setResponseCode(502).setBody("bad gateway"));
        server.enqueue(delivered());
        assertThrows(
                ApiConnectionException.class,
                () ->
                        client.fetch(
                                FetchRequest.builder("https://example.com/")
                                        .method("PUT")
                                        .build()));
        assertEquals(3, server.getRequestCount());
    }

    @Test
    void testNoRetryUnderRotatedSession() throws IOException {
        MockResponse[] rotated = {
            internalError().addHeader("X-DD-Session-State", "rotated"),
            new MockResponse()
                    .setResponseCode(502)
                    .addHeader("X-DD-Answered-By", "double-router")
                    .addHeader("X-DD-Session-State", "rotated")
                    .addHeader("X-DD-Retry-After-Ms", "0")
                    .setBody("{\"code\":\"target_unreached\"}"),
        };
        for (MockResponse answer : rotated) {
            try (MockWebServer one = new MockWebServer();
                    DoubleCrawl fresh = builder(local(one)).build()) {
                one.enqueue(answer);
                one.enqueue(delivered());
                assertThrows(ApiException.class, () -> fresh.fetch("https://example.com/"));
                assertEquals(1, one.getRequestCount());
            }
        }
    }

    @Test
    void testRetryTargetUnreachedNow() throws Exception {
        JsonNode now =
                Fixtures.fetchCase(
                        "now: target unreached, budget exhausted beside an untried route with room");
        server.enqueue(Fixtures.answer(now));
        server.enqueue(delivered());

        Page page =
                client.fetch(
                        FetchRequest.builder("https://example.com/")
                                .method("POST")
                                .body("x")
                                .requestId("rid")
                                .build());

        assertEquals("ok", page.text());
        assertEquals(2, server.getRequestCount());
        server.takeRequest();
        assertEquals("rid.r1", server.takeRequest().getHeader("X-DD-Request-Id"));
    }

    @TestFactory
    Stream<DynamicTest> testNoRetryLaterCases() {
        return StreamSupport.stream(Fixtures.cases().spliterator(), false)
                .filter(c -> c.get("name").asText().startsWith("later:"))
                .map(c -> DynamicTest.dynamicTest(c.get("name").asText(), () -> noRetry(c)));
    }

    private static void noRetry(JsonNode c) throws IOException {
        JsonNode expect = c.get("expect");
        OptionalLong retryAfterMs = OptionalLong.of(expect.get("retryAfterMs").asLong());
        try (MockWebServer later = new MockWebServer()) {
            later.start();
            later.enqueue(Fixtures.answer(c));
            later.enqueue(delivered());
            FetchRequest request =
                    FetchRequest.builder("https://example.com/")
                            .method(c.at("/request/method").asText())
                            .build();

            try (DoubleCrawl client = builder(local(later)).build()) {
                check(client, request, expect, retryAfterMs);
            }
            assertEquals(1, later.getRequestCount());
        }
    }

    private static void check(
            DoubleCrawl client, FetchRequest request, JsonNode expect, OptionalLong retryAfterMs) {
        {
            if ("target".equals(expect.get("answeredBy").asText())) {
                Page page = client.fetch(request);
                assertEquals(expect.get("targetOutcome").asText(), page.outcomeValue());
                assertEquals(retryAfterMs, page.retryAfterMs());
            } else {
                ApiException e = assertThrows(ApiException.class, () -> client.fetch(request));
                assertEquals(expect.get("code").asText(), e.code());
                assertEquals(retryAfterMs, e.retryAfterMs());
            }
        }
    }

    /** A client whose first exchange fails the way an expired connect timeout does. */
    static OkHttpClient connectTimeoutOnce(AtomicInteger attempts) {
        return new OkHttpClient.Builder()
                .addInterceptor(
                        chain -> {
                            if (attempts.incrementAndGet() == 1) {
                                throw new SocketTimeoutException("connect timed out");
                            }
                            return chain.proceed(chain.request());
                        })
                .build();
    }

    @Test
    void testConnectTimeoutIsAConnectionFailure() {
        server.enqueue(delivered());
        AtomicInteger attempts = new AtomicInteger();
        OkHttpClient http = connectTimeoutOnce(attempts);
        try (DoubleCrawl timing = builder(local(server)).httpClient(http).build()) {
            assertEquals("ok", timing.fetch("https://example.com/").text());
            assertEquals(2, attempts.get());

            attempts.set(0);
            ApiConnectionException e =
                    assertThrows(
                            ApiConnectionException.class,
                            () ->
                                    timing.fetch(
                                            FetchRequest.builder("https://example.com/")
                                                    .method("POST")
                                                    .build()));
            assertEquals(ApiConnectionException.class, e.getClass());
            assertEquals(1, attempts.get());
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void testRetryConnectionRefused() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        AtomicInteger attempts = new AtomicInteger();
        OkHttpClient counting =
                new OkHttpClient.Builder()
                        .addInterceptor(
                                chain -> {
                                    attempts.incrementAndGet();
                                    return chain.proceed(chain.request());
                                })
                        .build();

        try (DoubleCrawl refused =
                builder("http://127.0.0.1:" + port + "/")
                        .maxRetries(2)
                        .httpClient(counting)
                        .build()) {
            ApiConnectionException e =
                    assertThrows(
                            ApiConnectionException.class,
                            () ->
                                    refused.fetch(
                                            FetchRequest.builder("https://example.com/")
                                                    .method("POST")
                                                    .build()));
            assertEquals(ApiConnectionException.class, e.getClass());
        } finally {
            counting.dispatcher().executorService().shutdown();
            counting.connectionPool().evictAll();
        }
        assertEquals(3, attempts.get());
    }

    @Test
    void testNoRetryWhenUnderFloor() {
        server.enqueue(internalError().setHeadersDelay(6, TimeUnit.SECONDS));
        server.enqueue(delivered());

        assertThrows(
                ServerException.class,
                () ->
                        client.fetch(
                                FetchRequest.builder("https://example.com/")
                                        .timeout(Duration.ofSeconds(95))
                                        .build()));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void testRetryResetGetOnly() {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        server.enqueue(delivered());
        assertEquals("ok", client.fetch("https://example.com/").text());

        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        server.enqueue(delivered());
        ApiConnectionException e =
                assertThrows(
                        ApiConnectionException.class,
                        () ->
                                client.fetch(
                                        FetchRequest.builder("https://example.com/")
                                                .method("POST")
                                                .build()));
        assertEquals(ApiConnectionException.class, e.getClass());
        assertEquals(3, server.getRequestCount());
    }

    @Test
    void testUnavailableWithZeroRetryAfterNotResent() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(503)
                        .addHeader("X-DD-Answered-By", "double-router")
                        .addHeader("Retry-After", "0")
                        .setBody("{\"code\":\"unavailable\",\"error\":\"try again\"}"));
        server.enqueue(delivered());

        ServerException e =
                assertThrows(
                        ServerException.class,
                        () ->
                                client.fetch(
                                        FetchRequest.builder("https://example.com/")
                                                .method("POST")
                                                .build()));

        assertEquals(OptionalLong.of(0), e.retryAfterMs());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void testRetryIdCutToFit() throws Exception {
        String longId = "a".repeat(128);
        server.enqueue(internalError());
        server.enqueue(delivered());

        client.fetch(FetchRequest.builder("https://example.com/").requestId(longId).build());

        assertEquals(longId, server.takeRequest().getHeader("X-DD-Request-Id"));
        String retryId = server.takeRequest().getHeader("X-DD-Request-Id");
        assertEquals(128, retryId.length());
        assertEquals("a".repeat(125) + ".r1", retryId);
    }

    @Test
    void testNoRetryTargetUnreachedWithBareRetryAfterZero() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(502)
                        .addHeader("X-DD-Answered-By", "double-router")
                        .addHeader("Retry-After", "0")
                        .setBody("{\"code\":\"target_unreached\",\"error\":\"unreached\"}"));
        server.enqueue(delivered());

        TargetUnreachedException e =
                assertThrows(
                        TargetUnreachedException.class,
                        () ->
                                client.fetch(
                                        FetchRequest.builder("https://example.com/")
                                                .method("POST")
                                                .build()));

        assertEquals(OptionalLong.of(0), e.retryAfterMs());
        assertEquals(1, server.getRequestCount());
    }
}
