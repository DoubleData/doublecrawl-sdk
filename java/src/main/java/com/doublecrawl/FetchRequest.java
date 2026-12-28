package com.doublecrawl;

import com.doublecrawl.errors.ValidationException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * One request for the service to send to a target. Build it with {@link #builder(String)}.
 * Immutable and thread-safe, so one request can be sent many times.
 */
public final class FetchRequest {
    static final Duration MIN_TIMEOUT = Duration.ofSeconds(90);
    static final Duration MAX_TIMEOUT = Duration.ofHours(24);
    static final String TIMEOUT_CEILING = "timeout must be at most 24 h";

    private static final int MAX_HEADER_ORDER = 64;
    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$");
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Pattern COUNTRY = Pattern.compile("^[A-Za-z]{2}$");

    private final String url;
    private final String method;
    private final Map<String, List<String>> headers;
    private final byte[] body;
    private final String country;
    private final String sessionId;
    private final Redirect redirect;
    private final Format format;
    private final Content content;
    private final String requestId;
    private final Duration timeout;

    private FetchRequest(Builder b) {
        url = b.url;
        method = b.method.isEmpty() ? "GET" : b.method.toUpperCase(Locale.ROOT);
        Map<String, List<String>> copy = new LinkedHashMap<>();
        b.headers.forEach((name, values) -> copy.put(name, List.copyOf(values)));
        headers = Collections.unmodifiableMap(copy);
        body = b.body;
        country = b.country == null ? null : b.country.toLowerCase(Locale.ROOT);
        sessionId = b.sessionId;
        redirect = b.redirect;
        format = b.format;
        content = b.content;
        requestId = b.requestId;
        timeout = b.timeout;
    }

    /**
     * Starts a request for {@code url}, by default a {@code GET} with no headers.
     *
     * @param url absolute {@code http} or {@code https} URL of the target
     * @return a builder
     */
    public static Builder builder(String url) {
        return new Builder(url);
    }

    String method() {
        return method;
    }

    Optional<String> sessionId() {
        return Optional.ofNullable(sessionId);
    }

    Optional<String> requestId() {
        return Optional.ofNullable(requestId);
    }

    Optional<Duration> timeout() {
        return Optional.ofNullable(timeout);
    }

    byte[] toJson() {
        ObjectNode json = Answers.MAPPER.createObjectNode();
        json.put("url", url);
        json.put("method", method);
        ObjectNode headerJson = json.putObject("headers");
        headers.forEach((name, values) -> values.forEach(headerJson.putArray(name)::add));
        if (!headers.isEmpty()) {
            // The order the headers were added in, kept by the service for application headers.
            // The service accepts at most 64 names in headerOrder; it places unlisted headers
            // after the listed ones, so the first 64 suffice.
            headers.keySet().stream()
                    .limit(MAX_HEADER_ORDER)
                    .forEach(json.putArray("headerOrder")::add);
        }
        if (body != null) {
            json.put("body", Base64.getEncoder().encodeToString(body));
        }
        if (country != null) {
            json.put("country", country);
        }
        if (redirect == Redirect.MANUAL) {
            json.put("redirect", redirect.value());
        }
        if (format != null) {
            json.put("format", format.value());
        }
        if (content != null) {
            json.put("content", content.value());
        }
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Method, URL, header names and body size: never header values or the body. */
    @Override
    public String toString() {
        return "FetchRequest{method="
                + method
                + ", url="
                + url
                + ", headers="
                + headers.keySet()
                + ", bodyBytes="
                + (body == null ? 0 : body.length)
                + "}";
    }

    /**
     * Builds a {@link FetchRequest}. Validation happens in {@link #build()}. Optional settings left
     * unset, or set to {@code null}, take their defaults. Not thread-safe.
     */
    public static final class Builder {
        private final String url;
        private String method = "GET";
        private final Map<String, List<String>> headers = new LinkedHashMap<>();
        private byte[] body;
        private String country;
        private String sessionId;
        private Redirect redirect;
        private Format format;
        private Content content;
        private String requestId;
        private Duration timeout;

        private Builder(String url) {
            this.url = url;
        }

        /**
         * @param method HTTP method for the target; upper-cased when sent, empty for {@code GET}
         * @return this builder
         */
        public Builder method(String method) {
            this.method = Objects.requireNonNull(method, "method");
            return this;
        }

        /**
         * Adds a header for the target. Calling it again with the same name adds another value;
         * values are sent in the order given, and so is the order in which names first appear.
         *
         * @param name header name
         * @param value header value
         * @return this builder
         */
        public Builder header(String name, String value) {
            Objects.requireNonNull(value, "header value");
            headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            return this;
        }

        /**
         * @param body request body for the target
         * @return this builder
         */
        public Builder body(byte[] body) {
            this.body = body == null ? null : body.clone();
            return this;
        }

        /**
         * @param body request body for the target, sent as UTF-8
         * @return this builder
         */
        public Builder body(String body) {
            this.body = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
            return this;
        }

        /**
         * @param country two-letter country code to fetch from; sent, and takes effect when the
         *     service honours it
         * @return this builder
         */
        public Builder country(String country) {
            this.country = country;
            return this;
        }

        /**
         * @param sessionId id that sends requests from one exit address, 1-128 characters of {@code
         *     [A-Za-z0-9._-]}
         * @return this builder
         */
        public Builder sessionId(String sessionId) {
            this.sessionId = sessionId;
            return this;
        }

        /**
         * @param redirect what to do with a redirect from the target; {@link Redirect#FOLLOW} when
         *     not set
         * @return this builder
         */
        public Builder redirect(Redirect redirect) {
            this.redirect = redirect;
            return this;
        }

        /**
         * @param format the form the body comes back in; {@link Format#RAW} when not set
         * @return this builder
         */
        public Builder format(Format format) {
            this.format = format;
            return this;
        }

        /**
         * @param content how much of the page the Markdown keeps; needs {@link Format#MARKDOWN}.
         *     {@link Content#FULL} when not set
         * @return this builder
         */
        public Builder content(Content content) {
            this.content = content;
            return this;
        }

        /**
         * @param requestId id for this request, 1-128 characters of {@code [A-Za-z0-9._-]}; random
         *     when not set
         * @return this builder
         */
        public Builder requestId(String requestId) {
            this.requestId = requestId;
            return this;
        }

        /**
         * @param timeout time for the whole call, from 90 seconds to 24 hours; the client's when
         *     not set
         * @return this builder
         */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * @return the request
         * @throws ValidationException when an argument is invalid
         */
        public FetchRequest build() {
            if (!Urls.isHttp(url)) {
                throw new ValidationException(
                        "url must be an absolute http or https URL with a host");
            }
            for (String name : headers.keySet()) {
                if (name == null || !HEADER_NAME.matcher(name).matches()) {
                    throw new ValidationException("invalid header name: " + name);
                }
            }
            if (country != null && !COUNTRY.matcher(country).matches()) {
                throw new ValidationException("country must be a two-letter code");
            }
            if (content == Content.MAIN && format != Format.MARKDOWN) {
                throw new ValidationException("content MAIN needs format MARKDOWN");
            }
            checkId("sessionId", sessionId);
            checkId("requestId", requestId);
            checkTimeout(timeout);
            return new FetchRequest(this);
        }

        private static void checkId(String field, String id) {
            if (id != null && !ID.matcher(id).matches()) {
                throw new ValidationException(
                        field + " must be 1-128 characters of [A-Za-z0-9._-]");
            }
        }
    }

    static final String TIMEOUT_FLOOR =
            "timeout must be at least 90 s: the service spends up to 85 s per request";

    private static void checkTimeout(Duration timeout) {
        if (timeout != null && timeout.compareTo(MIN_TIMEOUT) < 0) {
            throw new ValidationException(TIMEOUT_FLOOR);
        }
        if (timeout != null && timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new ValidationException(TIMEOUT_CEILING);
        }
    }
}
