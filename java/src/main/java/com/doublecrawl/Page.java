package com.doublecrawl;

import com.doublecrawl.errors.AbsentException;
import com.doublecrawl.errors.DoubleCrawlException;
import com.doublecrawl.errors.RefusedException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/** The target's answer, relayed by the service. Immutable. */
public final class Page {
    /** {@link #sessionState()} of a session's first call. */
    public static final String SESSION_NEW = "new";

    /** {@link #sessionState()} when the session was kept. */
    public static final String SESSION_CONTINUED = "continued";

    /** {@link #sessionState()} when the session moved to a new exit address. */
    public static final String SESSION_ROTATED = "rotated";

    private final int status;
    private final Map<String, List<String>> headers;
    private final byte[] body;
    private final String outcomeValue;
    private final String requestId;
    private final String finalUrl;
    private final Long redirects;
    private final String sessionId;
    private final String sessionState;
    private final String format;
    private final String formatReason;

    private final Long retryAfterMs;

    Page(int status, Map<String, List<String>> headers, byte[] body, String sentRequestId) {
        this.status = status;
        this.headers = headers;
        this.body = body;
        outcomeValue = Answers.first(headers, "X-DD-Target-Outcome");
        String echoed = Answers.first(headers, "X-DD-Request-Id");
        requestId = echoed == null ? sentRequestId : echoed;
        finalUrl = Answers.first(headers, "X-DD-Final-Url");
        redirects = Answers.parseLong(Answers.first(headers, "X-DD-Redirects"));
        sessionId = Answers.first(headers, "X-DD-Session-Id");
        sessionState = Answers.first(headers, "X-DD-Session-State");
        format = Answers.first(headers, "X-DD-Format");
        formatReason = Answers.first(headers, "X-DD-Format-Reason");
        retryAfterMs = Answers.retryAfter(Answers.first(headers, "X-DD-Retry-After-Ms"));
    }

    /**
     * @return the target's HTTP status
     */
    public int status() {
        return status;
    }

    /**
     * The target's headers. Lookup ignores case; each value of a repeated header, such as {@code
     * Set-Cookie}, is kept separately. When the SDK decoded a gzip or deflate body, {@code
     * Content-Encoding} and {@code Content-Length} are removed.
     *
     * @return the headers, unmodifiable
     */
    public Map<String, List<String>> headers() {
        return headers;
    }

    /**
     * @return a copy of the body bytes, decoded when the target sent gzip or deflate
     */
    public byte[] body() {
        return body.clone();
    }

    /**
     * @return the body as UTF-8; invalid sequences become U+FFFD
     */
    public String text() {
        return new String(body, StandardCharsets.UTF_8);
    }

    /**
     * Parses the body as JSON.
     *
     * @param type class to bind to, such as {@code Map.class}
     * @param <T> the result type
     * @return the parsed body
     * @throws DoubleCrawlException when the body is not JSON of that shape
     */
    public <T> T json(Class<T> type) {
        try {
            return Answers.MAPPER.readValue(body, type);
        } catch (IOException e) {
            throw new DoubleCrawlException("body is not JSON of type " + type.getName(), e);
        }
    }

    /**
     * @return what the target's answer meant
     */
    public Outcome outcome() {
        return Outcome.of(outcomeValue);
    }

    /**
     * @return the raw {@code X-DD-Target-Outcome} value, also for values this SDK version does not
     *     know; {@code null} when the service sent none
     */
    public String outcomeValue() {
        return outcomeValue;
    }

    /**
     * @return the request id, as echoed by the service
     */
    public String requestId() {
        return requestId;
    }

    /**
     * @return the URL the target finally answered from, after redirects
     */
    public Optional<String> finalUrl() {
        return Optional.ofNullable(finalUrl);
    }

    /**
     * @return how many redirects were followed
     */
    public OptionalInt redirects() {
        return redirects == null ? OptionalInt.empty() : OptionalInt.of(redirects.intValue());
    }

    /**
     * @return the session id the service used
     */
    public Optional<String> sessionId() {
        return Optional.ofNullable(sessionId);
    }

    /**
     * @return {@link #SESSION_NEW}, {@link #SESSION_CONTINUED} or {@link #SESSION_ROTATED}, for
     *     session requests
     */
    public Optional<String> sessionState() {
        return Optional.ofNullable(sessionState);
    }

    /**
     * Whether the body is Markdown, from {@code X-DD-Format}. New values may appear.
     *
     * @return {@code "markdown"} when the body was converted, {@code "raw"} when it is as the
     *     website sent it; empty when Markdown was not asked for
     */
    public Optional<String> format() {
        return Optional.ofNullable(format);
    }

    /**
     * @return why the body is {@code "raw"}, such as {@code "not_html"}; new values may appear
     */
    public Optional<String> formatReason() {
        return Optional.ofNullable(formatReason);
    }

    /**
     * The service's advice on when to try again, from {@code X-DD-Retry-After-Ms}. The target's own
     * {@code Retry-After} is in {@link #headers()} and is not read.
     *
     * @return the advised wait in milliseconds
     */
    public OptionalLong retryAfterMs() {
        return retryAfterMs == null ? OptionalLong.empty() : OptionalLong.of(retryAfterMs);
    }

    /**
     * @return this page when the outcome is {@link Outcome#DELIVERED}
     * @throws AbsentException when the outcome is {@link Outcome#ABSENT}
     * @throws RefusedException for any other outcome
     */
    public Page raiseForOutcome() {
        Outcome outcome = outcome();
        if (outcome == Outcome.DELIVERED) {
            return this;
        }
        if (outcome == Outcome.ABSENT) {
            throw new AbsentException(this);
        }
        throw new RefusedException(this);
    }

    /** Status, outcome, request id and body size only: never the body or header values. */
    @Override
    public String toString() {
        return "Page{status="
                + status
                + ", outcome="
                + outcomeValue
                + ", requestId="
                + requestId
                + ", bodyBytes="
                + body.length
                + "}";
    }
}
