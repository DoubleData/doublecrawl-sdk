package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.ApiTimeoutException;
import com.doublecrawl.errors.AuthenticationException;
import com.doublecrawl.errors.ConfigurationException;
import com.doublecrawl.errors.PermissionDeniedException;
import com.doublecrawl.errors.RateLimitException;
import com.doublecrawl.model.Agent;
import com.doublecrawl.model.Balance;
import com.doublecrawl.model.Invoice;
import com.doublecrawl.model.InvoicePage;
import com.doublecrawl.model.Key;
import com.doublecrawl.model.Lot;
import com.doublecrawl.model.Usage;
import com.doublecrawl.model.UsageItem;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BillingTest {
    private static final String KEY = "dcb_secret_test_key";

    private MockWebServer server;
    private DoubleCrawl client;

    @BeforeEach
    void start() throws IOException {
        server = new MockWebServer();
        server.start();
        client = builder().billingKey(KEY).build();
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        server.close();
    }

    private DoubleCrawl.Builder builder() {
        return DoubleCrawl.builder()
                .billingBaseUrl(server.url("/api/v1").toString())
                .env(name -> null);
    }

    @Test
    void testBillingBalance() throws Exception {
        server.enqueue(Fixtures.billing("balance"));
        Balance balance = client.billing().balance();

        assertEquals(600L, balance.total());
        assertEquals(2, balance.lots().size());
        Lot bonus = balance.lots().get(0);
        assertEquals("139672ad-e90f-4a9c-8db4-af3a4fbc4287", bonus.id());
        assertEquals("bonus_2fa", bonus.source());
        assertEquals(100L, bonus.amount());
        assertEquals(100L, bonus.remaining());
        assertEquals(Optional.of(Instant.parse("2027-02-08T15:47:44.669Z")), bonus.expiresAt());
        assertEquals(Instant.parse("2026-11-10T15:47:44.669Z"), bonus.createdAt());
        assertEquals(Optional.empty(), balance.lots().get(1).expiresAt());

        RecordedRequest sent = server.takeRequest();
        assertEquals("GET", sent.getMethod());
        assertEquals("/api/v1/balance", sent.getPath());
        assertEquals("Bearer " + KEY, sent.getHeader("Authorization"));
        assertEquals(
                "doublecrawl-sdk-java/" + System.getProperty("doublecrawl.version"),
                sent.getHeader("User-Agent"));
    }

    @Test
    void testBillingUsage() {
        server.enqueue(Fixtures.billing("usage"));
        Usage usage = client.billing().usage();

        assertEquals(LocalDate.of(2026, 11, 3), usage.from());
        assertEquals(LocalDate.of(2026, 12, 3), usage.to());
        assertEquals("key", usage.by());
        UsageItem first = usage.items().get(0);
        assertEquals(Optional.of("261b9833168d2c13"), first.keyId());
        assertEquals(Optional.empty(), first.agentId());
        assertEquals("test", first.name());
        assertEquals(Optional.empty(), first.day());
        assertEquals(42L, first.requests());
        assertEquals(42L, first.credits());
        assertEquals(Optional.of("a7c41e0b92d35f68"), usage.items().get(1).agentId());
        assertEquals(49L, usage.totals().requests());
        assertEquals(51L, usage.totals().credits());
    }

    @Test
    void testBillingUsageByDay() throws Exception {
        server.enqueue(Fixtures.billing("usage-by-day"));
        Usage usage = client.billing().usage(UsageQuery.builder().byDay(true).build());

        assertEquals("day", usage.by());
        assertEquals(Optional.of(LocalDate.of(2026, 11, 30)), usage.items().get(0).day());
        assertEquals(Optional.of(LocalDate.of(2026, 12, 1)), usage.items().get(1).day());
        assertEquals(4L, usage.items().get(1).credits());
        assertEquals(9007199254740993L, usage.totals().credits());
        assertEquals("/api/v1/usage?by=day", server.takeRequest().getPath());
    }

    @Test
    void testUsageQueryParams() throws Exception {
        server.enqueue(Fixtures.billing("usage"));
        server.enqueue(Fixtures.billing("usage"));
        server.enqueue(Fixtures.billing("usage"));
        client.billing().usage();
        client.billing()
                .usage(
                        UsageQuery.builder()
                                .from(LocalDate.of(2026, 1, 5))
                                .to(LocalDate.of(2026, 2, 1))
                                .build());
        client.billing()
                .usage(UsageQuery.builder().from(LocalDate.of(2026, 11, 30)).byDay(false).build());

        assertEquals("/api/v1/usage", server.takeRequest().getPath());
        assertEquals("/api/v1/usage?from=2026-01-05&to=2026-02-01", server.takeRequest().getPath());
        assertEquals("/api/v1/usage?from=2026-11-30", server.takeRequest().getPath());
    }

    @Test
    void testBillingInvoicesPagination() throws Exception {
        server.enqueue(Fixtures.billing("invoices"));
        server.enqueue(Fixtures.billing("invoices-page2"));

        InvoicePage first = client.billing().invoices();
        assertEquals(Optional.of("in_2NfQxL8"), first.nextCursor());
        Invoice paid = first.items().get(0);
        assertEquals("in_1QaB2cD3eF4gH5iJ", paid.id());
        assertEquals(Instant.parse("2026-11-15T10:02:11Z"), paid.date());
        assertEquals(Optional.of("DC-0002"), paid.number());
        assertEquals(Optional.of("Credits top-up"), paid.description());
        assertEquals(4900L, paid.amountCents());
        assertEquals("paid", paid.status());
        assertEquals(
                Optional.of("https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ.pdf"),
                paid.pdfUrl());
        assertEquals(
                Optional.of("https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ"),
                paid.hostedUrl());
        Invoice voided = first.items().get(1);
        assertEquals(Optional.empty(), voided.number());
        assertEquals(Optional.empty(), voided.description());
        assertEquals(Optional.empty(), voided.pdfUrl());
        assertEquals(Optional.empty(), voided.hostedUrl());

        InvoicePage second = client.billing().invoices(first.nextCursor().get());
        assertEquals(Optional.empty(), second.nextCursor());
        assertEquals("refunded", second.items().get(0).status());

        assertEquals("/api/v1/invoices", server.takeRequest().getPath());
        assertEquals("/api/v1/invoices?cursor=in_2NfQxL8", server.takeRequest().getPath());
    }

    @Test
    void testBillingKeys() throws Exception {
        server.enqueue(Fixtures.billing("keys"));
        List<Key> keys = client.billing().keys();

        assertEquals(2, keys.size());
        Key key = keys.get(0);
        assertEquals("261b9833168d2c13", key.id());
        assertEquals("test", key.name());
        assertEquals("dev@example.com", key.owner());
        assertEquals("active", key.status());
        assertEquals(Instant.parse("2026-11-10T16:02:31.118Z"), key.createdAt());
        assertEquals(Optional.of(Instant.parse("2026-12-01T09:14:05.402Z")), key.lastUsedAt());
        assertEquals(Optional.empty(), keys.get(1).lastUsedAt());
        assertEquals("/api/v1/keys", server.takeRequest().getPath());
    }

    @Test
    void testBillingAgents() throws Exception {
        server.enqueue(Fixtures.billing("agents"));
        List<Agent> agents = client.billing().agents();

        assertEquals(2, agents.size());
        Agent agent = agents.get(0);
        assertEquals("a7c41e0b92d35f68", agent.id());
        assertEquals("Claude Code", agent.name());
        assertEquals("claude-code", agent.client());
        assertEquals(Optional.of("dev@example.com"), agent.owner());
        assertEquals("active", agent.status());
        assertEquals(Instant.parse("2026-11-12T11:20:00Z"), agent.createdAt());
        assertEquals(Optional.of(Instant.parse("2026-12-01T17:45:09.881Z")), agent.lastUsedAt());
        assertEquals(Optional.empty(), agents.get(1).owner());
        assertEquals(Optional.empty(), agents.get(1).lastUsedAt());
        assertEquals("/api/v1/agents", server.takeRequest().getPath());
    }

    @Test
    void testBillingProblemMapsToErrors() {
        server.enqueue(Fixtures.billing("problem-401"));
        AuthenticationException auth =
                assertThrows(AuthenticationException.class, () -> client.billing().balance());
        assertEquals(401, auth.status());
        assertEquals("invalid_billing_key", auth.code());
        assertEquals(
                "Invalid Billing API key: Send Authorization: Bearer dcb_… with an active"
                        + " Billing API key.",
                auth.getMessage());
        assertEquals(Optional.empty(), auth.requestId());
        assertFalse(auth.toString().contains(KEY));

        server.enqueue(Fixtures.billing("problem-403"));
        PermissionDeniedException denied =
                assertThrows(PermissionDeniedException.class, () -> client.billing().keys());
        assertEquals("insufficient_scope", denied.code());
        assertEquals(
                "Missing scope: The Billing API key lacks the billing:read scope.",
                denied.getMessage());

        server.enqueue(Fixtures.billing("problem-429"));
        server.enqueue(Fixtures.billing("problem-429"));
        RateLimitException limited =
                assertThrows(RateLimitException.class, () -> client.billing().agents());
        assertEquals("rate_limited", limited.code());
        assertEquals(OptionalLong.of(1000), limited.retryAfterMs());
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void testBillingRetryAfterHonoured() {
        server.enqueue(Fixtures.billing("problem-429").setHeader("Retry-After", "2"));
        server.enqueue(Fixtures.billing("balance"));
        long start = System.nanoTime();

        assertEquals(600L, client.billing().balance().total());

        assertEquals(2, server.getRequestCount());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() >= 2000);
    }

    @Test
    void testBillingNoRetryPastDeadline() {
        server.enqueue(Fixtures.billing("problem-429").setHeader("Retry-After", "60"));
        server.enqueue(Fixtures.billing("balance"));

        RateLimitException e =
                assertThrows(RateLimitException.class, () -> client.billing().balance());

        assertEquals(OptionalLong.of(60_000), e.retryAfterMs());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void testBillingWaitCappedAndDefaulted() {
        assertEquals(30_000, Billing.waitMs(OptionalLong.of(3_600_000), 0));
        assertEquals(0, Billing.waitMs(OptionalLong.of(0), 0));
        assertEquals(1000, Billing.waitMs(OptionalLong.empty(), 0));
        assertEquals(2000, Billing.waitMs(OptionalLong.empty(), 1));
        assertEquals(30_000, Billing.waitMs(OptionalLong.empty(), 70));
    }

    @Test
    void testBillingNegativeRetryAfterIgnored() {
        client.close();
        client = builder().billingKey(KEY).maxRetries(0).build();
        server.enqueue(Fixtures.billing("problem-429").setHeader("Retry-After", "-5"));

        RateLimitException e =
                assertThrows(RateLimitException.class, () -> client.billing().balance());

        assertEquals(OptionalLong.empty(), e.retryAfterMs());
    }

    @Test
    void testBillingOutOfRangeRetryAfterIsAbsent() {
        client.close();
        client = builder().billingKey(KEY).maxRetries(0).build();
        for (String value :
                new String[] {"1.5", "later", "9223372036854776", "99999999999999999999"}) {
            server.enqueue(Fixtures.billing("problem-429").setHeader("Retry-After", value));
            RateLimitException e =
                    assertThrows(RateLimitException.class, () -> client.billing().balance());
            assertEquals(OptionalLong.empty(), e.retryAfterMs(), value);
        }
    }

    @Test
    void testBillingRejectsNullOrMissingRequiredField() {
        server.enqueue(
                new MockResponse()
                        .setBody("{\"total\":null,\"lots\":[]}")
                        .addHeader("Content-Type", "application/json"));
        server.enqueue(
                new MockResponse()
                        .setBody("{\"items\":[{\"id\":\"k\",\"name\":\"n\"}]}")
                        .addHeader("Content-Type", "application/json"));

        assertEquals(
                OptionalInt.of(200),
                assertThrows(ApiConnectionException.class, () -> client.billing().balance())
                        .status());
        assertThrows(ApiConnectionException.class, () -> client.billing().keys());
    }

    @Test
    void testInterruptIsNotATimeout() {
        client.close();
        client = builder().billingKey(KEY).billingTimeout(Duration.ofMillis(500)).build();
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));

        Thread.currentThread().interrupt();
        ApiConnectionException e =
                assertThrows(ApiConnectionException.class, () -> client.billing().balance());

        assertTrue(Thread.interrupted());
        assertEquals(ApiConnectionException.class, e.getClass());
    }

    @Test
    void testBillingRetriesServiceUnavailableUpToMaxRetries() {
        client.close();
        client = builder().billingKey(KEY).maxRetries(2).build();
        for (int i = 0; i < 3; i++) {
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(503)
                            .addHeader("Retry-After", "0")
                            .setBody("unavailable"));
        }
        long start = System.nanoTime();

        ApiException e = assertThrows(ApiException.class, () -> client.billing().balance());
        assertEquals(503, e.status());
        assertEquals("unknown", e.code());
        assertEquals(OptionalLong.of(0), e.retryAfterMs());
        assertEquals(3, server.getRequestCount());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1000);
    }

    @Test
    void testBillingMissingKeyConfigurationError() {
        try (DoubleCrawl noKey = builder().apiKey("ddr_only_fetch").build()) {
            Billing billing = noKey.billing();
            assertThrows(ConfigurationException.class, billing::balance);
        }
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void testEnvBillingKeyUsed() throws Exception {
        server.enqueue(Fixtures.billing("keys"));
        try (DoubleCrawl fromEnv =
                builder()
                        .env(name -> "DOUBLECRAWL_BILLING_KEY".equals(name) ? "dcb_env" : null)
                        .build()) {
            fromEnv.billing().keys();
        }
        assertEquals("Bearer dcb_env", server.takeRequest().getHeader("Authorization"));
    }

    @Test
    void testBillingConnectTimeoutIsNotACallTimeout() {
        OkHttpClient http = RetryTest.connectTimeoutOnce(new AtomicInteger());
        try (DoubleCrawl timing = builder().billingKey(KEY).httpClient(http).build()) {
            ApiConnectionException e =
                    assertThrows(ApiConnectionException.class, () -> timing.billing().balance());
            assertEquals(ApiConnectionException.class, e.getClass());
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void testModelsPrintTheirFields() throws Exception {
        server.enqueue(Fixtures.billing("balance"));
        server.enqueue(Fixtures.billing("balance"));
        Balance first = client.billing().balance();
        Balance second = client.billing().balance();
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
        assertTrue(first.toString().startsWith("Balance{total=" + first.total()), first.toString());
        assertTrue(first.toString().contains(first.lots().get(0).id()), first.toString());
    }

    @Test
    void testTimeoutRaisesApiTimeoutError() {
        client.close();
        client = builder().billingKey(KEY).billingTimeout(Duration.ofMillis(500)).build();
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));

        assertThrows(ApiTimeoutException.class, () -> client.billing().balance());
    }
}
