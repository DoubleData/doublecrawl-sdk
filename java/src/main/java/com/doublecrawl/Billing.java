package com.doublecrawl;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.ConfigurationException;
import com.doublecrawl.model.Agent;
import com.doublecrawl.model.Balance;
import com.doublecrawl.model.InvoicePage;
import com.doublecrawl.model.Key;
import com.doublecrawl.model.Usage;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * The account's credits, usage, invoices, keys and agents, from the Billing API. Get it with {@link
 * DoubleCrawl#billing()}. Calls answered 429 or 503 are retried up to {@code maxRetries} times,
 * after the service's {@code Retry-After} or else 1 s, then 2 s, doubling, never more than 30 s.
 * Thread-safe. Calls fail with {@link IllegalStateException} once the client is closed.
 */
public final class Billing {
    private static final long MAX_WAIT_MS = 30_000;
    private static final String HELD_RETRY_AFTER = "X-DoubleCrawl-Retry-After";

    private final OkHttpClient http;
    private final String key;
    private final HttpUrl baseUrl;
    private final Duration timeout;
    private final int maxRetries;
    private final String userAgent;
    private volatile boolean closed;

    Billing(
            OkHttpClient http,
            String key,
            HttpUrl baseUrl,
            Duration timeout,
            int maxRetries,
            String userAgent) {
        this.http = http.newBuilder().addNetworkInterceptor(Billing::noSilentResend).build();
        this.key = key;
        this.baseUrl = baseUrl;
        this.timeout = timeout;
        this.maxRetries = maxRetries;
        this.userAgent = userAgent;
    }

    /**
     * @return the credits remaining and the lots they come from
     * @throws ConfigurationException when no billing key is configured
     * @throws ApiException when the service answers with an error
     * @throws ApiConnectionException when the service cannot be reached or its answer cannot be
     *     read
     */
    public Balance balance() {
        return get(url("balance"), strict(Answers.MAPPER.readerFor(Balance.class)));
    }

    /**
     * @return usage per key over the service's default period, the last 30 days, today included
     * @see #usage(UsageQuery)
     */
    public Usage usage() {
        return usage(UsageQuery.builder().build());
    }

    /**
     * @param query the period, {@code to} exclusive, and whether to split by day
     * @return the usage
     * @throws ConfigurationException when no billing key is configured
     * @throws ApiException when the service answers with an error
     * @throws ApiConnectionException when the service cannot be reached or its answer cannot be
     *     read
     */
    public Usage usage(UsageQuery query) {
        Objects.requireNonNull(query, "query");
        HttpUrl.Builder url = url("usage").newBuilder();
        query.from().ifPresent(day -> url.addQueryParameter("from", day.toString()));
        query.to().ifPresent(day -> url.addQueryParameter("to", day.toString()));
        if (query.byDay()) {
            url.addQueryParameter("by", "day");
        }
        return get(url.build(), strict(Answers.MAPPER.readerFor(Usage.class)));
    }

    /**
     * @return the first page of invoices
     * @see #invoices(String)
     */
    public InvoicePage invoices() {
        return invoices(null);
    }

    /**
     * @param cursor {@link InvoicePage#nextCursor()} of the previous page, or {@code null} for the
     *     first page
     * @return one page of invoices
     * @throws ConfigurationException when no billing key is configured
     * @throws ApiException when the service answers with an error
     * @throws ApiConnectionException when the service cannot be reached or its answer cannot be
     *     read
     */
    public InvoicePage invoices(String cursor) {
        HttpUrl.Builder url = url("invoices").newBuilder();
        if (cursor != null) {
            url.addQueryParameter("cursor", cursor);
        }
        return get(url.build(), strict(Answers.MAPPER.readerFor(InvoicePage.class)));
    }

    /**
     * @return the account's API keys, unmodifiable
     * @throws ConfigurationException when no billing key is configured
     * @throws ApiException when the service answers with an error
     * @throws ApiConnectionException when the service cannot be reached or its answer cannot be
     *     read
     */
    public List<Key> keys() {
        List<Key> keys =
                get(url("keys"), strict(Answers.MAPPER.readerForListOf(Key.class)).at("/items"));
        return List.copyOf(keys);
    }

    /**
     * @return the account's agents, unmodifiable
     * @throws ConfigurationException when no billing key is configured
     * @throws ApiException when the service answers with an error
     * @throws ApiConnectionException when the service cannot be reached or its answer cannot be
     *     read
     */
    public List<Agent> agents() {
        List<Agent> agents =
                get(
                        url("agents"),
                        strict(Answers.MAPPER.readerForListOf(Agent.class)).at("/items"));
        return List.copyOf(agents);
    }

    /**
     * OkHttp resends a 503 carrying {@code Retry-After: 0} by itself, outside {@code maxRetries}.
     * The value moves to a private header OkHttp does not read, so the SDK's own retry decides.
     */
    private static Response noSilentResend(Interceptor.Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        Long retryAfter = Answers.parseLong(response.header("Retry-After"));
        if (response.code() == 503 && retryAfter != null && retryAfter == 0) {
            return response.newBuilder()
                    .removeHeader("Retry-After")
                    .header(HELD_RETRY_AFTER, "0")
                    .build();
        }
        return response;
    }

    private HttpUrl url(String path) {
        return baseUrl.newBuilder().addPathSegment(path).build();
    }

    void close() {
        closed = true;
    }

    private <T> T get(HttpUrl url, ObjectReader reader) {
        if (closed) {
            throw new IllegalStateException("client is closed");
        }
        if (key == null) {
            throw new ConfigurationException(
                    "no billing key: pass billingKey(..) to the builder or set DOUBLECRAWL_BILLING_KEY"
                            + " (create one at https://app.doublecrawl.com/keys)");
        }
        Request request =
                new Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer " + key)
                        .header("User-Agent", userAgent)
                        .build();
        long deadline = System.nanoTime() + timeout.toNanos();
        for (int attempt = 0; ; attempt++) {
            Call call = http.newCall(request);
            call.timeout().timeout(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            ApiException problem;
            try (Response response = call.execute()) {
                byte[] body = response.body().bytes();
                if (response.isSuccessful()) {
                    return bind(reader, body, response.code());
                }
                String retryAfter = response.header("Retry-After");
                if (retryAfter == null) {
                    retryAfter = response.header(HELD_RETRY_AFTER);
                }
                problem = problem(response.code(), retryAfter, body);
            } catch (IOException e) {
                throw Answers.transportError(e, "the billing service", deadline, timeout);
            }
            boolean busy = problem.status() == 429 || problem.status() == 503;
            long waitMs = waitMs(problem.retryAfterMs(), attempt);
            long leftAfterWait =
                    deadline - System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(waitMs + 1000);
            if (attempt >= maxRetries || !busy || leftAfterWait < 0) {
                throw problem;
            }
            Retries.sleep(waitMs);
        }
    }

    /**
     * @return how long to wait before retry {@code attempt + 1}: the advised time, else 1 s, 2 s,
     *     doubling; never more than 30 s
     */
    static long waitMs(OptionalLong advisedMs, int attempt) {
        long ms = advisedMs.orElse(1000L << Math.min(attempt, 5));
        return Math.max(0, Math.min(ms, MAX_WAIT_MS));
    }

    /** Nulls and gaps where the Billing API promises a value are errors, not zeros. */
    private static ObjectReader strict(ObjectReader reader) {
        return reader.with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    }

    private static <T> T bind(ObjectReader reader, byte[] body, int status) {
        try {
            return reader.readValue(body);
        } catch (IOException e) {
            ApiConnectionException error =
                    new ApiConnectionException(
                            "unexpected billing answer: " + e.getMessage(), status);
            error.initCause(e);
            throw error;
        }
    }

    /** Maps an {@code application/problem+json} answer to its exception. */
    private static ApiException problem(int status, String retryAfter, byte[] body) {
        JsonNode json = Answers.parseJson(body);
        String code = json.path("code").textValue();
        if (code == null) {
            code = "unknown";
        }
        String title = json.path("title").textValue();
        String detail = json.path("detail").textValue();
        String message = title == null ? code : detail == null ? title : title + ": " + detail;
        return Answers.apiError(
                status, code, message, null, Answers.retryAfterSecondsInMs(retryAfter));
    }
}
