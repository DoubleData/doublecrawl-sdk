package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.doublecrawl.errors.AbsentException;
import com.doublecrawl.errors.AuthenticationException;
import com.doublecrawl.errors.ConfigurationException;
import com.doublecrawl.errors.RateLimitException;
import com.doublecrawl.errors.RefusedException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DoubleCrawlTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KEY = "ddr_secret_test_key";

    private MockWebServer server;
    private DoubleCrawl client;

    @BeforeEach
    void start() throws IOException {
        server = new MockWebServer();
        server.start();
        client = builder().apiKey(KEY).build();
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        server.close();
    }

    private DoubleCrawl.Builder builder() {
        return DoubleCrawl.builder().baseUrl(server.url("/").toString()).env(name -> null);
    }

    private void answer(String outcome, byte[] body, String... headers) {
        MockResponse response =
                new MockResponse()
                        .addHeader("X-DD-Answered-By", "target")
                        .addHeader("X-DD-Request-Id", "rid-1")
                        .addHeader("X-DD-Target-Outcome", outcome)
                        .setBody(new Buffer().write(body));
        for (int i = 0; i < headers.length; i += 2) {
            response.addHeader(headers[i], headers[i + 1]);
        }
        server.enqueue(response);
    }

    private void delivered(String body) {
        answer("delivered", body.getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode sentJson() throws Exception {
        return MAPPER.readTree(server.takeRequest().getBody().readUtf8());
    }

    @Test
    void testRequestBodyShape() throws Exception {
        delivered("ok");
        delivered("ok");
        delivered("ok");
        client.fetch(
                FetchRequest.builder("https://example.com/")
                        .method("post")
                        .header("X-A", "1")
                        .body("hi")
                        .country("DE")
                        .redirect(Redirect.MANUAL)
                        .sessionId("s-1")
                        .requestId("r-1")
                        .build());
        client.fetch("https://example.com/");
        client.fetch(
                FetchRequest.builder("https://example.com/")
                        .body(new byte[] {1, 2})
                        .redirect(Redirect.FOLLOW)
                        .build());

        RecordedRequest full = server.takeRequest();
        assertEquals("/request", full.getPath());
        assertEquals("POST", full.getMethod());
        assertEquals(
                "{\"url\":\"https://example.com/\",\"method\":\"POST\",\"headers\":{\"X-A\":[\"1\"]},"
                        + "\"headerOrder\":[\"X-A\"],\"body\":\"aGk=\",\"country\":\"de\",\"redirect\":\"manual\"}",
                full.getBody().readUtf8());
        assertEquals("application/json", full.getHeader("Content-Type"));
        assertEquals("r-1", full.getHeader("X-DD-Request-Id"));
        assertEquals("s-1", full.getHeader("X-DD-Session-Id"));

        RecordedRequest minimal = server.takeRequest();
        assertEquals(
                "{\"url\":\"https://example.com/\",\"method\":\"GET\",\"headers\":{}}",
                minimal.getBody().readUtf8());
        assertTrue(minimal.getHeader("X-DD-Request-Id").matches("[0-9a-f]{32}"));
        assertEquals(null, minimal.getHeader("X-DD-Session-Id"));

        assertEquals(
                "{\"url\":\"https://example.com/\",\"method\":\"GET\",\"headers\":{},\"body\":\"AQI=\"}",
                server.takeRequest().getBody().readUtf8());
    }

    @Test
    void testNonAsciiUrlSentUnchanged() throws Exception {
        String[] urls = {"https://example.com/żółw", "HTTPS://żółw.example/ścieżka?q=ą"};
        for (String url : urls) {
            delivered("ok");
            client.fetch(url);
            assertEquals(url, sentJson().get("url").textValue());
        }
    }

    @Test
    void testLenientUrlsSentUnchanged() throws Exception {
        String[] urls = {
            "https://🍕.ws/",
            "https://example.com/%zz",
            "https://example.com/50%-off#a%",
            "http://user:pw@[::1]:8080/x?y=%",
            "https://e.com:/",
            "https://e.com:1/",
            "https://e.com:65535/",
        };
        for (String url : urls) {
            delivered("ok");
            client.fetch(url);
            assertEquals(url, sentJson().get("url").textValue());
        }
    }

    @Test
    void testBaseUrlPathKept() throws Exception {
        delivered("ok");
        try (DoubleCrawl prefixed =
                builder().apiKey(KEY).baseUrl(server.url("/api/").toString()).build()) {
            prefixed.fetch("https://example.com/");
        }
        assertEquals("/api/request", server.takeRequest().getPath());
    }

    @Test
    void testOutOfRangeRetryAfterIsAbsent() {
        for (String value : new String[] {"-1", "1.5", "soon", "9223372036854775808"}) {
            answer("refused", new byte[0], "X-DD-Retry-After-Ms", value);
            Page page = client.fetch("https://example.com/");
            assertEquals(OptionalLong.empty(), page.retryAfterMs(), value);
        }
        String[][] cases = {
            {"X-DD-Retry-After-Ms", "-1"},
            {"X-DD-Retry-After-Ms", "2.5"},
            {"Retry-After", "-5"},
            {"Retry-After", "9223372036854776"},
            {"Retry-After", "99999999999999999999"},
        };
        for (String[] header : cases) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(429)
                            .addHeader("X-DD-Answered-By", "double-router")
                            .addHeader(header[0], header[1])
                            .setBody("{\"code\":\"rate_limited\",\"error\":\"slow down\"}"));
            RateLimitException e =
                    assertThrows(
                            RateLimitException.class, () -> client.fetch("https://example.com/"));
            assertEquals(OptionalLong.empty(), e.retryAfterMs(), header[0] + ": " + header[1]);
        }
    }

    @Test
    void testSetCookieValuesKeptSeparate() {
        answer(
                "delivered",
                new byte[0],
                "Set-Cookie",
                "a=1; Path=/",
                "set-cookie",
                "b=2, c=3; Expires=Wed, 21 Oct 2026 07:28:00 GMT");
        Page page = client.fetch("https://example.com/");
        assertEquals(
                List.of("a=1; Path=/", "b=2, c=3; Expires=Wed, 21 Oct 2026 07:28:00 GMT"),
                page.headers().get("SET-COOKIE"));
    }

    @Test
    void testToStringHidesSecrets() {
        answer(
                "delivered",
                "secret body".getBytes(StandardCharsets.UTF_8),
                "Set-Cookie",
                "session=secret-cookie");
        Page page = client.fetch("https://example.com/");
        String text = page.toString();
        assertTrue(text.contains("200") && text.contains("delivered"), text);
        assertTrue(text.contains("rid-1"), text);
        assertFalse(text.contains("secret"), text);

        String request =
                FetchRequest.builder("https://example.com/")
                        .header("Authorization", "Bearer target-secret")
                        .body("body-secret")
                        .build()
                        .toString();
        assertTrue(request.contains("https://example.com/") && request.contains("Authorization"));
        assertFalse(request.contains("secret"), request);
    }

    @Test
    void testInvalidBaseUrlsConfigurationError() {
        String[] bad = {
            "ftp://api.example.com",
            "api.example.com",
            "https://",
            "https://:80/",
            "https://api.example.com:abc/",
            "https://api.example.com:0/",
            "https://api.example.com:70000/",
            "https://[::1]:99999/",
            "https://api.example.com/?v=1",
            "https://api.example.com/api#top",
            "https://api.example.com/?",
            "https://api.example.com/ ",
            "https://api.example.com/\r\n",
            "https://api.example.com/\u007f",
            "",
            null
        };
        for (String url : bad) {
            assertThrows(
                    ConfigurationException.class,
                    () -> DoubleCrawl.builder().baseUrl(url).build(),
                    "baseUrl " + url);
            assertThrows(
                    ConfigurationException.class,
                    () -> DoubleCrawl.builder().billingBaseUrl(url).build(),
                    "billingBaseUrl " + url);
        }
    }

    @Test
    void testBuiltRequestUnaffectedByLaterBuilderCalls() throws Exception {
        delivered("ok");
        FetchRequest.Builder builder =
                FetchRequest.builder("https://example.com/").header("Accept", "text/html");
        FetchRequest request = builder.build();
        builder.header("Bad Name", "x").header("Accept", "application/json");
        client.fetch(request);
        assertEquals(MAPPER.readTree("{\"Accept\":[\"text/html\"]}"), sentJson().get("headers"));
    }

    @Test
    void testFormatAndContentSentAndRead() throws Exception {
        answer("delivered", new byte[0], "X-DD-Format", "raw", "X-DD-Format-Reason", "not_html");
        delivered("ok");
        Page page =
                client.fetch(
                        FetchRequest.builder("https://example.com/")
                                .format(Format.MARKDOWN)
                                .content(Content.MAIN)
                                .build());
        assertEquals(Optional.of("raw"), page.format());
        assertEquals(Optional.of("not_html"), page.formatReason());
        JsonNode sent = sentJson();
        assertEquals("markdown", sent.get("format").asText());
        assertEquals("main", sent.get("content").asText());

        page = client.fetch("https://example.com/");
        assertEquals(Optional.empty(), page.format());
        assertEquals(Optional.empty(), page.formatReason());
        sent = sentJson();
        assertFalse(sent.has("format"));
        assertFalse(sent.has("content"));
    }

    @Test
    void testEveryKnownOutcomeMapped() {
        for (String value :
                new String[] {"delivered", "absent", "refused", "unreached", "request_error"}) {
            answer(value, new byte[0]);
            assertEquals(value, client.fetch("https://example.com/").outcome().value());
        }
    }

    @Test
    void testUnknownOutcomeKeptRaw() {
        answer("someday", new byte[0]);
        Page page = client.fetch("https://example.com/");
        assertEquals(Outcome.UNKNOWN, page.outcome());
        assertEquals("someday", page.outcomeValue());
        RefusedException e = assertThrows(RefusedException.class, page::raiseForOutcome);
        assertTrue(e.getMessage().contains("someday"), e.getMessage());
    }

    @Test
    void testJsonIgnoresUnknownProperties() {
        delivered("{\"method\":\"POST\",\"extra\":1}");
        assertEquals("POST", client.fetch("https://example.com/").json(Echo.class).method);
    }

    static final class Echo {
        public String method;
    }

    @Test
    void testTextReplacesInvalidUtf8() {
        answer("delivered", new byte[] {'c', 'a', 'f', (byte) 0xE9});
        assertEquals("caf�", client.fetch("https://example.com/").text());
    }

    @Test
    void testBinaryBodyBytesExact() {
        byte[] body = new byte[256];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) i;
        }
        answer("delivered", body, "Content-Type", "image/png");
        assertArrayEquals(body, client.fetch("https://example.com/").body());
    }

    @Test
    void testMultiValueHeadersSentInOrder() throws Exception {
        delivered("ok");
        client.fetch(
                FetchRequest.builder("https://example.com/")
                        .header("Accept", "text/html")
                        .header("Cookie", "a=1")
                        .header("Accept", "application/json")
                        .header("Cookie", "b=2")
                        .build());
        JsonNode headers = sentJson().get("headers");
        assertEquals(
                MAPPER.readTree(
                        "{\"Accept\":[\"text/html\",\"application/json\"],\"Cookie\":[\"a=1\",\"b=2\"]}"),
                headers);
    }

    @Test
    void testHeaderOrderSentAsGiven() throws Exception {
        delivered("ok");
        client.fetch(
                FetchRequest.builder("https://example.com/")
                        .header("X-Zeta", "z")
                        .header("Cookie", "a=1")
                        .header("Accept", "text/html")
                        .header("Cookie", "b=2")
                        .build());
        assertEquals(
                MAPPER.readTree("[\"X-Zeta\",\"Cookie\",\"Accept\"]"),
                sentJson().get("headerOrder"));
    }

    @Test
    void testNoHeaderOrderWithoutHeaders() throws Exception {
        delivered("ok");
        client.fetch("https://example.com/");
        assertFalse(sentJson().has("headerOrder"));
    }

    @Test
    void testNoAcceptEncodingByDefault() throws Exception {
        delivered("ok");
        client.fetch("https://example.com/");
        RecordedRequest request = server.takeRequest();
        JsonNode headers = MAPPER.readTree(request.getBody().readUtf8()).get("headers");
        assertFalse(headers.has("Accept-Encoding"));
        assertEquals("identity", request.getHeader("Accept-Encoding"));
    }

    @Test
    void testGzipDecodedAndHeadersCleaned() throws IOException {
        byte[] text = "hello gzip".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream gzip = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gzip)) {
            out.write(text);
        }
        answer(
                "delivered",
                gzip.toByteArray(),
                "Content-Encoding",
                "gzip",
                "Content-Type",
                "text/plain");
        Page page = client.fetch("https://example.com/");
        assertEquals("hello gzip", page.text());
        assertFalse(page.headers().containsKey("Content-Encoding"));
        assertFalse(page.headers().containsKey("Content-Length"));
        assertEquals(List.of("text/plain"), page.headers().get("content-type"));

        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (DeflaterOutputStream out =
                new DeflaterOutputStream(raw, new Deflater(Deflater.DEFAULT_COMPRESSION, true))) {
            out.write(text);
        }
        answer("delivered", raw.toByteArray(), "Content-Encoding", "deflate");
        assertEquals("hello gzip", client.fetch("https://example.com/").text());
    }

    @Test
    void testBodyDecodingPast16MiBKeptAsSent() throws IOException {
        ByteArrayOutputStream gzip = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gzip)) {
            out.write(new byte[(16 << 20) + 1]);
        }
        answer("delivered", gzip.toByteArray(), "Content-Encoding", "gzip");
        Page page = client.fetch("https://example.com/");
        assertArrayEquals(gzip.toByteArray(), page.body());
        assertEquals(List.of("gzip"), page.headers().get("Content-Encoding"));
    }

    @Test
    void testRaiseForOutcome() {
        delivered("ok");
        Page page = client.fetch("https://example.com/");
        assertSame(page, page.raiseForOutcome());

        answer("absent", new byte[0]);
        Page absent = client.fetch("https://example.com/");
        assertSame(absent, assertThrows(AbsentException.class, absent::raiseForOutcome).page());

        for (String outcome : new String[] {"refused", "request_error"}) {
            answer(outcome, new byte[0]);
            Page refused = client.fetch("https://example.com/");
            assertSame(
                    refused, assertThrows(RefusedException.class, refused::raiseForOutcome).page());
        }

        server.enqueue(new MockResponse().addHeader("X-DD-Answered-By", "target"));
        Page noOutcome = client.fetch("https://example.com/");
        assertEquals(
                "target answered 200 (no outcome)",
                assertThrows(RefusedException.class, noOutcome::raiseForOutcome).getMessage());
    }

    @Test
    void testEmptyErrorCodeIsUnknown() {
        for (String body : new String[] {"{\"code\":\"\"}", "{}", "not json"}) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(401)
                            .addHeader("X-DD-Answered-By", "double-router")
                            .setBody(body));
            AuthenticationException e =
                    assertThrows(
                            AuthenticationException.class,
                            () -> client.fetch("https://example.com/"));
            assertEquals("unknown", e.code(), body);
        }
    }

    @Test
    void testErrorTextHasNoKey() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(401)
                        .addHeader("X-DD-Answered-By", "double-router")
                        .addHeader("X-DD-Request-Id", "rid-401")
                        .setBody(
                                "{\"code\":\"unauthorized\",\"error\":\"missing or unknown bearer token\",\"requestId\":\"rid-401\"}"));
        AuthenticationException e =
                assertThrows(
                        AuthenticationException.class, () -> client.fetch("https://example.com/"));
        assertEquals("missing or unknown bearer token", e.getMessage());
        assertTrue(
                e.toString().endsWith("(status 401, code unauthorized, request id rid-401)"),
                e.toString());
        assertFalse(e.toString().contains(KEY));
        assertFalse(e.getMessage().contains(KEY));
    }

    @Test
    void testMissingApiKeyConfigurationError() {
        try (DoubleCrawl noKey = builder().build()) {
            assertThrows(ConfigurationException.class, () -> noKey.fetch("https://example.com/"));
        }
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void testEnvApiKeyUsed() throws Exception {
        delivered("ok");
        delivered("ok");
        Map<String, String> env = Map.of("DOUBLECRAWL_API_KEY", "ddr_from_env");
        try (DoubleCrawl fromEnv = builder().env(env::get).build();
                DoubleCrawl explicit = builder().env(env::get).apiKey("ddr_option").build()) {
            fromEnv.fetch("https://example.com/");
            explicit.fetch("https://example.com/");
        }
        assertEquals("Bearer ddr_from_env", server.takeRequest().getHeader("Authorization"));
        assertEquals("Bearer ddr_option", server.takeRequest().getHeader("Authorization"));
    }

    @Test
    void testUserAgent() throws Exception {
        delivered("ok");
        client.fetch("https://example.com/");
        String version = System.getProperty("doublecrawl.version");
        assertTrue(version != null && !version.isEmpty(), "doublecrawl.version not set");
        assertEquals(
                "doublecrawl-sdk-java/" + version, server.takeRequest().getHeader("User-Agent"));
    }
}
