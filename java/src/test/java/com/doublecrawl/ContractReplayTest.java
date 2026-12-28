package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.AuthenticationException;
import com.doublecrawl.errors.BadRequestException;
import com.doublecrawl.errors.InsufficientCreditsException;
import com.doublecrawl.errors.LimitReachedException;
import com.doublecrawl.errors.PermissionDeniedException;
import com.doublecrawl.errors.RateLimitException;
import com.doublecrawl.errors.ServerException;
import com.doublecrawl.errors.TargetBlockedException;
import com.doublecrawl.errors.TargetUnreachedException;
import com.doublecrawl.errors.ValidationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

class ContractReplayTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final String KEY = "ddr_contract_key";

    @TestFactory
    Stream<DynamicTest> testContractReplay() {
        return StreamSupport.stream(Fixtures.cases().spliterator(), false)
                .filter(c -> "/request".equals(c.at("/request/path").asText()))
                .filter(c -> "POST".equals(c.at("/request/method").asText()))
                .map(c -> DynamicTest.dynamicTest(c.get("name").asText(), () -> replay(c)));
    }

    private static void replay(JsonNode c) throws Exception {
        JsonNode request = c.get("request");
        JsonNode response = c.get("response");
        JsonNode expect = c.get("expect");
        byte[] responseBody = Base64.getDecoder().decode(response.get("bodyBase64").asText());

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(Fixtures.answer(c));
            server.start();

            JsonNode target = parseJson(request.path("body").asText(""));
            boolean ownTarget = target != null && target.isObject() && !target.has("expect");
            FetchRequest.Builder fetch =
                    FetchRequest.builder(
                            ownTarget ? target.get("url").asText() : "https://example.com/");
            if (ownTarget) {
                fetch.method(target.get("method").asText());
                target.get("headers")
                        .fields()
                        .forEachRemaining(
                                h ->
                                        h.getValue()
                                                .forEach(
                                                        v -> fetch.header(h.getKey(), v.asText())));
            }
            String requestId = request.path("headers").path("X-DD-Request-Id").textValue();
            String sessionId = request.path("headers").path("X-DD-Session-Id").textValue();
            boolean idsValid = valid(requestId) && (sessionId == null || valid(sessionId));
            if (valid(requestId)) {
                fetch.requestId(requestId);
            }
            if (sessionId != null) {
                fetch.sessionId(valid(sessionId) ? sessionId : "contract-session");
            }

            if (ownTarget
                    && "invalid_request".equals(expect.path("code").asText())
                    && (target.has("format") || target.has("content"))) {
                // A format or content the service rejects cannot be sent: it has no constant, or
                // build() rejects it.
                RuntimeException e =
                        assertThrows(RuntimeException.class, () -> options(fetch, target).build());
                assertTrue(
                        e instanceof IllegalArgumentException || e instanceof ValidationException,
                        e.toString());
                assertEquals(0, server.getRequestCount());
                return;
            }
            if (ownTarget) {
                options(fetch, target);
            }

            try (DoubleCrawl client =
                    DoubleCrawl.builder()
                            .apiKey(KEY)
                            .baseUrl(server.url("/").toString())
                            .maxRetries(0)
                            .build()) {
                if ("target".equals(expect.get("answeredBy").asText())) {
                    checkPage(client.fetch(fetch.build()), expect, response, responseBody);
                } else {
                    checkError(client, fetch.build(), expect, response);
                }
            }

            RecordedRequest received = server.takeRequest();
            if (ownTarget && idsValid && request.get("token").asBoolean()) {
                // The fixtures predate headerOrder: the SDK adds it in the order the headers
                // were given.
                ObjectNode expected = target.deepCopy();
                if (!target.get("headers").isEmpty()) {
                    target.get("headers")
                            .fieldNames()
                            .forEachRemaining(expected.putArray("headerOrder")::add);
                }
                assertEquals(expected, MAPPER.readTree(received.getBody().readUtf8()));
                assertEquals(requestId, received.getHeader("X-DD-Request-Id"));
                assertEquals(sessionId, received.getHeader("X-DD-Session-Id"));
                assertEquals("Bearer " + KEY, received.getHeader("Authorization"));
            }
        }
    }

    private static void checkPage(Page page, JsonNode expect, JsonNode response, byte[] body) {
        assertEquals(expect.get("targetOutcome").asText(), page.outcomeValue());
        assertEquals(expect.get("targetOutcome").asText(), page.outcome().value());
        assertEquals(expect.get("requestId").asText(), page.requestId());
        String encoding = header(response, "Content-Encoding");
        if ("br".equals(encoding) || "zstd".equals(encoding)) {
            assertArrayEquals(body, page.body());
            assertEquals(List.of(encoding), page.headers().get("content-encoding"));
        } else if (expect.has("bodyText")) {
            assertEquals(expect.get("bodyText").asText(), page.text());
        }
        if (expect.has("sessionId")) {
            assertEquals(Optional.of(expect.get("sessionId").asText()), page.sessionId());
        }
        if (expect.has("sessionState")) {
            assertEquals(Optional.of(expect.get("sessionState").asText()), page.sessionState());
        }
        if (expect.has("finalUrl")) {
            assertEquals(Optional.of(expect.get("finalUrl").asText()), page.finalUrl());
        }
        if (expect.has("redirects")) {
            assertEquals(OptionalInt.of(expect.get("redirects").asInt()), page.redirects());
        }
        if (expect.has("retryAfterMs")) {
            assertEquals(OptionalLong.of(expect.get("retryAfterMs").asLong()), page.retryAfterMs());
        }
        assertEquals(Optional.ofNullable(expect.path("format").textValue()), page.format());
        assertEquals(
                Optional.ofNullable(expect.path("formatReason").textValue()), page.formatReason());
    }

    private static FetchRequest.Builder options(FetchRequest.Builder fetch, JsonNode target) {
        if (target.has("format")) {
            fetch.format(Format.valueOf(target.get("format").asText().toUpperCase(Locale.ROOT)));
        }
        if (target.has("content")) {
            fetch.content(Content.valueOf(target.get("content").asText().toUpperCase(Locale.ROOT)));
        }
        return fetch;
    }

    private static void checkError(
            DoubleCrawl client, FetchRequest fetch, JsonNode expect, JsonNode response) {
        int status = response.get("status").asInt();
        String code = expect.get("code").asText();
        ApiException e = assertThrows(ApiException.class, () -> client.fetch(fetch));
        assertEquals(errorClass(status, code), e.getClass());
        assertEquals(code, e.code());
        assertEquals(status, e.status());
        // A null expected id means the id the answer carried.
        String expectedId =
                expect.get("requestId").isNull()
                        ? header(response, "X-DD-Request-Id")
                        : expect.get("requestId").asText();
        assertFalse(expectedId.isEmpty());
        assertEquals(Optional.of(expectedId), e.requestId());
        if (expect.has("retryAfterMs")) {
            assertEquals(OptionalLong.of(expect.get("retryAfterMs").asLong()), e.retryAfterMs());
        }
    }

    private static Class<? extends ApiException> errorClass(int status, String code) {
        switch (status) {
            case 400:
            case 404:
            case 405:
            case 408:
            case 413:
            case 422:
                return BadRequestException.class;
            case 401:
                return AuthenticationException.class;
            case 402:
                return "credits_exhausted".equals(code)
                        ? InsufficientCreditsException.class
                        : LimitReachedException.class;
            case 403:
                return "target_blocked".equals(code)
                        ? TargetBlockedException.class
                        : PermissionDeniedException.class;
            case 429:
                return RateLimitException.class;
            case 502:
                if ("target_unreached".equals(code)) {
                    return TargetUnreachedException.class;
                }
                return ServerException.class;
            default:
                return status >= 500 ? ServerException.class : ApiException.class;
        }
    }

    private static String header(JsonNode response, String name) {
        for (JsonNode header : response.get("headers")) {
            if (header.get(0).asText().equalsIgnoreCase(name)) {
                return header.get(1).asText();
            }
        }
        return null;
    }

    private static boolean valid(String id) {
        return id != null && ID.matcher(id).matches();
    }

    private static JsonNode parseJson(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException e) {
            return null;
        }
    }
}
