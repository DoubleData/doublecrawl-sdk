package com.doublecrawl;

import com.doublecrawl.errors.ConfigurationException;
import com.doublecrawl.errors.DoubleCrawlException;
import com.doublecrawl.errors.TargetUnreachedException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

/**
 * Client for the DoubleCrawl API. Thread-safe; share one instance and close it when done.
 *
 * <pre>{@code
 * try (DoubleCrawl client = DoubleCrawl.fromEnv()) {
 *     Page page = client.fetch("https://example.com/");
 *     System.out.println(page.text());
 * }
 * }</pre>
 */
public final class DoubleCrawl implements AutoCloseable {
    private static final String USER_AGENT = "doublecrawl-sdk-java/" + version();
    private static final MediaType JSON = MediaType.get("application/json");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String apiKey;
    private final HttpUrl requestUrl;
    private final Duration timeout;
    private final int maxRetries;
    private final OkHttpClient http;
    private final boolean ownsHttp;
    private final Billing billing;
    private volatile boolean closed;

    private DoubleCrawl(Builder b) {
        apiKey = key("apiKey", b.apiKey, b.env.apply("DOUBLECRAWL_API_KEY"));
        requestUrl = baseUrl("baseUrl", b.baseUrl).newBuilder().addPathSegment("request").build();
        HttpUrl billingUrl = baseUrl("billingBaseUrl", b.billingBaseUrl);
        timeout = b.timeout;
        maxRetries = b.maxRetries;
        ownsHttp = b.httpClient == null;
        // The service answers within its own 150 s budget, so the call timeout governs instead of
        // the read timeout. Redirects belong to the target and are relayed, never followed here.
        http =
                (ownsHttp ? new OkHttpClient.Builder() : b.httpClient.newBuilder())
                        .readTimeout(Duration.ZERO)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .retryOnConnectionFailure(false)
                        .build();
        String billingKey = key("billingKey", b.billingKey, b.env.apply("DOUBLECRAWL_BILLING_KEY"));
        billing =
                new Billing(http, billingKey, billingUrl, b.billingTimeout, maxRetries, USER_AGENT);
    }

    /**
     * @return a builder; keys not set on it are read from the environment
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a client with default settings and the keys from {@code DOUBLECRAWL_API_KEY} and
     * {@code DOUBLECRAWL_BILLING_KEY}.
     *
     * @return the client
     */
    public static DoubleCrawl fromEnv() {
        return builder().build();
    }

    /**
     * Fetches {@code url} with {@code GET} and default options.
     *
     * @param url absolute {@code http} or {@code https} URL of the target
     * @return the target's answer
     * @see #fetch(FetchRequest)
     */
    public Page fetch(String url) {
        return fetch(FetchRequest.builder(url).build());
    }

    /**
     * Sends {@code request} to the target through the service.
     *
     * @param request what to fetch
     * @return the target's answer, whatever its status
     * @throws com.doublecrawl.errors.ConfigurationException when no API key is configured
     * @throws com.doublecrawl.errors.ApiException when the service answers with an error
     * @throws com.doublecrawl.errors.ApiConnectionException when the service cannot be reached
     * @throws com.doublecrawl.errors.ApiTimeoutException when the call outlasts its timeout
     */
    public Page fetch(FetchRequest request) {
        Objects.requireNonNull(request, "request");
        if (closed) {
            throw new IllegalStateException("client is closed");
        }
        if (apiKey == null) {
            throw new ConfigurationException(
                    "no API key: set apiKey(..) on the builder or DOUBLECRAWL_API_KEY");
        }
        String requestId = request.requestId().orElseGet(DoubleCrawl::randomId);
        Duration callTimeout = request.timeout().orElse(timeout);
        long deadline = System.nanoTime() + callTimeout.toNanos();
        byte[] json = request.toJson();
        for (int attempt = 0; ; attempt++) {
            try {
                return send(
                        json,
                        request,
                        Retries.attemptId(requestId, attempt),
                        deadline,
                        callTimeout);
            } catch (DoubleCrawlException e) {
                long delayMs = Retries.fetchDelayMs();
                long leftAfterDelay =
                        deadline - System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(delayMs);
                if (attempt >= maxRetries
                        || leftAfterDelay < FetchRequest.MIN_TIMEOUT.toNanos()
                        || !Retries.retryable(e, request.method())) {
                    throw Retries.unwrap(e);
                }
                Retries.sleep(delayMs);
            }
        }
    }

    private Page send(
            byte[] json,
            FetchRequest request,
            String requestId,
            long deadline,
            Duration callTimeout) {
        Request.Builder builder =
                new Request.Builder()
                        .url(requestUrl)
                        .header("Authorization", "Bearer " + apiKey)
                        .header("User-Agent", USER_AGENT)
                        .header("X-DD-Request-Id", requestId)
                        // Stops OkHttp from asking for gzip and then decoding the target's own
                        // Content-Encoding, which must reach the caller as relayed.
                        .header("Accept-Encoding", "identity")
                        .post(oneShot(json));
        request.sessionId().ifPresent(id -> builder.header("X-DD-Session-Id", id));
        Call call = http.newCall(builder.build());
        call.timeout().timeout(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        try (Response response = call.execute()) {
            try {
                return Answers.read(response, requestId);
            } catch (TargetUnreachedException e) {
                Long advisedMs = Answers.parseLong(response.header("X-DD-Retry-After-Ms"));
                throw advisedMs != null && advisedMs == 0 ? new Retries.Now(e) : e;
            }
        } catch (IOException e) {
            throw Answers.transportError(e, "the service", deadline, callTimeout);
        }
    }

    /**
     * @return the Billing API; its calls need a billing key
     */
    public Billing billing() {
        return billing;
    }

    /**
     * Releases the connections and threads of the HTTP client this client created; an {@link
     * OkHttpClient} passed to {@link Builder#httpClient(OkHttpClient)} stays open. Calls made after
     * this fail with {@link IllegalStateException}. Closing twice does nothing more.
     */
    @Override
    public void close() {
        closed = true;
        billing.close();
        if (ownsHttp) {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    /**
     * A one-shot body stops OkHttp from resending the call by itself, as it otherwise does for a
     * 503 with {@code Retry-After: 0} or an authenticator's challenge.
     */
    private static RequestBody oneShot(byte[] json) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return JSON;
            }

            @Override
            public long contentLength() {
                return json.length;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                sink.write(json);
            }

            @Override
            public boolean isOneShot() {
                return true;
            }
        };
    }

    private static String randomId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder hex = new StringBuilder(32);
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    /**
     * @return the key set on the builder, else the one from the environment, trimmed; {@code null}
     *     when both are blank
     */
    private static String key(String option, String given, String fromEnv) {
        String key = given == null || given.isBlank() ? fromEnv : given;
        if (key == null || key.isBlank()) {
            return null;
        }
        key = key.strip();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c <= ' ' || c > '~') {
                throw new ConfigurationException(
                        option + " contains a character that cannot be sent in a header");
            }
        }
        return key;
    }

    /**
     * Base URLs pass {@link Urls#isHttp}, carry no query or fragment, and must also be URLs OkHttp
     * can parse and send to.
     */
    private static HttpUrl baseUrl(String option, String url) {
        HttpUrl parsed = Urls.isHttp(url) ? HttpUrl.parse(url) : null;
        if (parsed == null) {
            throw new ConfigurationException(option + " must be an http or https URL with a host");
        }
        if (url.indexOf('?') >= 0 || url.indexOf('#') >= 0) {
            throw new ConfigurationException(option + " must not have a query or fragment");
        }
        return parsed;
    }

    private static String version() {
        try (InputStream in = DoubleCrawl.class.getResourceAsStream("version.properties")) {
            Properties properties = new Properties();
            properties.load(Objects.requireNonNull(in, "version.properties"));
            return properties.getProperty("version");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Configures a {@link DoubleCrawl} client. */
    public static final class Builder {
        private String apiKey;
        private String billingKey;
        private String baseUrl = "https://api.doublecrawl.com";
        private String billingBaseUrl = "https://app.doublecrawl.com/api/v1";
        private Duration timeout = Duration.ofSeconds(165);
        private Duration billingTimeout = Duration.ofSeconds(30);
        private int maxRetries = 1;
        private OkHttpClient httpClient;
        private Function<String, String> env = System::getenv;

        private Builder() {}

        /**
         * @param apiKey fetch API key, trimmed; when unset or blank, {@code DOUBLECRAWL_API_KEY}
         * @return this builder
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * @param billingKey Billing API key, trimmed; when unset or blank, {@code
         *     DOUBLECRAWL_BILLING_KEY}
         * @return this builder
         */
        public Builder billingKey(String billingKey) {
            this.billingKey = billingKey;
            return this;
        }

        /**
         * @param baseUrl fetch API base URL; defaults to {@code https://api.doublecrawl.com}
         * @return this builder
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * @param billingBaseUrl Billing API base URL; defaults to {@code
         *     https://app.doublecrawl.com/api/v1}
         * @return this builder
         */
        public Builder billingBaseUrl(String billingBaseUrl) {
            this.billingBaseUrl = billingBaseUrl;
            return this;
        }

        /**
         * @param timeout time for a whole fetch call, retries included, from 155 seconds to 24
         *     hours; defaults to 165 seconds
         * @return this builder
         */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * @param billingTimeout time for a whole Billing API call, retries included, positive and
         *     at most 24 hours; defaults to 30 seconds
         * @return this builder
         */
        public Builder billingTimeout(Duration billingTimeout) {
            this.billingTimeout = billingTimeout;
            return this;
        }

        /**
         * Fetch retries happen only when the target was not reached, the service says it is worth
         * trying again now, and at least 155 s of the call's timeout would remain after the 1 s
         * wait. Billing retries happen on 429 and 503.
         *
         * @param maxRetries how many times a failed call may be retried; defaults to 1
         * @return this builder
         */
        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        /**
         * Uses {@code httpClient}'s connection pool, dispatcher and interceptors. The SDK turns off
         * its redirects, connection retries and read timeout, and does not close it.
         *
         * @param httpClient the OkHttp client to build on
         * @return this builder
         */
        public Builder httpClient(OkHttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        Builder env(Function<String, String> env) {
            this.env = env;
            return this;
        }

        /**
         * @return the client
         * @throws ConfigurationException when an option is invalid: a timeout under 155 seconds, a
         *     billing timeout that is not positive, a negative {@code maxRetries}, a base URL that
         *     is not an http or https URL with a host, or a key with characters a header cannot
         *     carry
         */
        public DoubleCrawl build() {
            if (timeout == null || timeout.compareTo(FetchRequest.MIN_TIMEOUT) < 0) {
                throw new ConfigurationException(FetchRequest.TIMEOUT_FLOOR);
            }
            if (timeout.compareTo(FetchRequest.MAX_TIMEOUT) > 0) {
                throw new ConfigurationException(FetchRequest.TIMEOUT_CEILING);
            }
            if (billingTimeout == null || billingTimeout.isNegative() || billingTimeout.isZero()) {
                throw new ConfigurationException("billingTimeout must be positive");
            }
            if (billingTimeout.compareTo(FetchRequest.MAX_TIMEOUT) > 0) {
                throw new ConfigurationException("billingTimeout must be at most 24 h");
            }
            if (maxRetries < 0) {
                throw new ConfigurationException("maxRetries must not be negative");
            }
            return new DoubleCrawl(this);
        }
    }
}
