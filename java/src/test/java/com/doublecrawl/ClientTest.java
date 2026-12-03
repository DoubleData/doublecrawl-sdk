package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.doublecrawl.errors.ConfigurationException;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.function.UnaryOperator;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClientTest {
    private MockWebServer server;

    @BeforeEach
    void start() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    private DoubleCrawl.Builder builder(Map<String, String> env) {
        return DoubleCrawl.builder()
                .baseUrl(server.url("/").toString())
                .billingBaseUrl(server.url("/api/v1").toString())
                .env(env::get);
    }

    private void delivered() {
        server.enqueue(
                new MockResponse()
                        .addHeader("X-DD-Answered-By", "target")
                        .addHeader("X-DD-Target-Outcome", "delivered")
                        .setBody("ok"));
    }

    @Test
    void testClientOptionsConfigurationError() {
        Map<String, UnaryOperator<DoubleCrawl.Builder>> bad =
                Map.of(
                        "timeout under 155 s",
                        b -> b.timeout(Duration.ofMillis(154_999)),
                        "null timeout",
                        b -> b.timeout(null),
                        "zero billingTimeout",
                        b -> b.billingTimeout(Duration.ZERO),
                        "negative billingTimeout",
                        b -> b.billingTimeout(Duration.ofSeconds(-1)),
                        "negative maxRetries",
                        b -> b.maxRetries(-1),
                        "timeout over 24 h",
                        b -> b.timeout(Duration.ofHours(24).plusNanos(1)),
                        "endless timeout",
                        b -> b.timeout(Duration.ofSeconds(Long.MAX_VALUE)),
                        "billingTimeout over 24 h",
                        b -> b.billingTimeout(Duration.ofHours(24).plusNanos(1)));
        builder(Map.of())
                .timeout(Duration.ofHours(24))
                .billingTimeout(Duration.ofHours(24))
                .build()
                .close();
        bad.forEach(
                (name, option) ->
                        assertThrows(
                                ConfigurationException.class,
                                () -> option.apply(builder(Map.of())).build(),
                                name));
    }

    @Test
    void testTimeoutOfExactly155Accepted() {
        delivered();
        delivered();
        try (DoubleCrawl client =
                builder(Map.of()).apiKey("ddr_test_key").timeout(Duration.ofSeconds(155)).build()) {
            client.fetch("https://example.com/");
            client.fetch(
                    FetchRequest.builder("https://example.com/")
                            .timeout(Duration.ofSeconds(155))
                            .build());
        }
        assertEquals(2, server.getRequestCount());
    }

    @Test
    void testKeysTrimmed() throws Exception {
        delivered();
        server.enqueue(new MockResponse().setBody("{\"items\":[]}"));
        try (DoubleCrawl client =
                builder(Map.of()).apiKey(" ddr_padded\r\n").billingKey("\tdcb_padded ").build()) {
            client.fetch("https://example.com/");
            client.billing().keys();
        }
        assertEquals("Bearer ddr_padded", server.takeRequest().getHeader("Authorization"));
        assertEquals("Bearer dcb_padded", server.takeRequest().getHeader("Authorization"));
    }

    @Test
    void testBlankKeyCountsAsMissing() throws Exception {
        delivered();
        try (DoubleCrawl client =
                builder(Map.of("DOUBLECRAWL_API_KEY", "ddr_env")).apiKey("").build()) {
            client.fetch("https://example.com/");
        }
        assertEquals("Bearer ddr_env", server.takeRequest().getHeader("Authorization"));
        try (DoubleCrawl client = builder(Map.of()).apiKey("  ").billingKey("").build()) {
            assertThrows(ConfigurationException.class, () -> client.fetch("https://example.com/"));
            assertThrows(ConfigurationException.class, () -> client.billing().balance());
        }
    }

    @Test
    void testKeyWithControlCharacterRejected() {
        ConfigurationException e =
                assertThrows(
                        ConfigurationException.class,
                        () -> builder(Map.of()).apiKey("ddr_sec\u0000ret").build());
        assertFalse(e.getMessage().contains("ddr_sec"), e.getMessage());
        for (String key :
                new String[] {"dcb_a\nb", " dcb_tab\tkey ", "dcb_del\u007f", "\tdcb_c\u0001\n"}) {
            ConfigurationException billing =
                    assertThrows(
                            ConfigurationException.class,
                            () -> builder(Map.of()).billingKey(key).build());
            assertFalse(billing.getMessage().contains("dcb_"), billing.getMessage());
        }
        ConfigurationException fromEnv =
                assertThrows(
                        ConfigurationException.class,
                        () -> builder(Map.of("DOUBLECRAWL_API_KEY", "ddr_env\u0007")).build());
        assertFalse(fromEnv.getMessage().contains("ddr_env"), fromEnv.getMessage());
    }

    @Test
    void testCallsAfterCloseFail() {
        DoubleCrawl client = builder(Map.of()).apiKey("ddr_k").billingKey("dcb_k").build();
        client.close();
        client.close();
        assertThrows(IllegalStateException.class, () -> client.fetch("https://example.com/"));
        assertThrows(IllegalStateException.class, () -> client.billing().balance());
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void testCloseLeavesCallersHttpClientOpen() throws IOException {
        OkHttpClient http = new OkHttpClient();
        try {
            builder(Map.of()).apiKey("ddr_k").httpClient(http).build().close();
            server.enqueue(new MockResponse().setBody("still open"));
            try (Response response =
                    http.newCall(new Request.Builder().url(server.url("/")).build()).execute()) {
                assertEquals("still open", response.body().string());
            }
            assertFalse(http.dispatcher().executorService().isShutdown());
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }
}
