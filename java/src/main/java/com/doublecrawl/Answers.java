package com.doublecrawl;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.ApiTimeoutException;
import com.doublecrawl.errors.AuthenticationException;
import com.doublecrawl.errors.BadRequestException;
import com.doublecrawl.errors.InsufficientCreditsException;
import com.doublecrawl.errors.LimitReachedException;
import com.doublecrawl.errors.PermissionDeniedException;
import com.doublecrawl.errors.RateLimitException;
import com.doublecrawl.errors.ServerException;
import com.doublecrawl.errors.TargetBlockedException;
import com.doublecrawl.errors.TargetUnreachedException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import okhttp3.Headers;
import okhttp3.Response;

/** Turns the service's answers into pages and exceptions. */
final class Answers {
    /**
     * Decoded bodies larger than this are kept as sent, so a small hostile body cannot exhaust
     * memory.
     */
    private static final int MAX_DECODED_BYTES = 16 << 20;

    static final ObjectMapper MAPPER =
            new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private Answers() {}

    static Page read(Response response, String sentRequestId) throws IOException {
        int status = response.code();
        byte[] body = response.body().bytes();
        String answeredBy = response.header("X-DD-Answered-By");
        if ("target".equals(answeredBy)) {
            Map<String, List<String>> headers = headers(response.headers());
            body = decode(headers, body);
            return new Page(status, Collections.unmodifiableMap(headers), body, sentRequestId);
        }
        if ("double-router".equals(answeredBy)) {
            throw serviceError(response, body);
        }
        throw new ApiConnectionException(
                "answer without X-DD-Answered-By (HTTP " + status + ")", status);
    }

    static ApiException apiError(
            int status, String code, String message, String requestId, Long retryAfterMs) {
        switch (status) {
            case 400:
            case 404:
            case 405:
            case 408:
            case 413:
            case 422:
                return new BadRequestException(status, code, message, requestId, retryAfterMs);
            case 401:
                return new AuthenticationException(status, code, message, requestId, retryAfterMs);
            case 402:
                if ("credits_exhausted".equals(code)) {
                    return new InsufficientCreditsException(
                            status, code, message, requestId, retryAfterMs);
                }
                return new LimitReachedException(status, code, message, requestId, retryAfterMs);
            case 403:
                if ("target_blocked".equals(code)) {
                    return new TargetBlockedException(
                            status, code, message, requestId, retryAfterMs);
                }
                return new PermissionDeniedException(
                        status, code, message, requestId, retryAfterMs);
            case 429:
                return new RateLimitException(status, code, message, requestId, retryAfterMs);
            default:
                if (status == 502 && "target_unreached".equals(code)) {
                    return new TargetUnreachedException(
                            status, code, message, requestId, retryAfterMs);
                }
                if (status >= 500) {
                    return new ServerException(status, code, message, requestId, retryAfterMs);
                }
                return new ApiException(status, code, message, requestId, retryAfterMs);
        }
    }

    /**
     * Maps a failed exchange with {@code service} to the exception the caller sees. Only the call's
     * own deadline makes it a timeout; an earlier connect or write timeout is a connection failure
     * like any other.
     */
    static ApiConnectionException transportError(
            IOException e, String service, long deadline, Duration timeout) {
        if (Thread.currentThread().isInterrupted()) {
            return new ApiConnectionException("interrupted while calling " + service, e);
        }
        if (System.nanoTime() - deadline >= 0) {
            return new ApiTimeoutException(
                    "no answer from " + service + " within " + timeout.toMillis() + " ms", e);
        }
        return new ApiConnectionException("could not reach " + service + ": " + e.getMessage(), e);
    }

    static String first(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        return values == null ? null : values.get(0);
    }

    /**
     * @return a retry advice header as a non-negative integer; a negative, non-integer or too large
     *     value counts as absent
     */
    static Long retryAfter(String value) {
        Long parsed = parseLong(value);
        return parsed == null || parsed < 0 ? null : parsed;
    }

    /**
     * @return {@code Retry-After} seconds in milliseconds, absent when the value is invalid or when
     *     the product does not fit a {@code long}
     */
    static Long retryAfterSecondsInMs(String value) {
        Long seconds = retryAfter(value);
        try {
            return seconds == null ? null : Math.multiplyExact(seconds, 1000L);
        } catch (ArithmeticException e) {
            return null;
        }
    }

    static Long parseLong(String value) {
        try {
            return value == null ? null : Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static ApiException serviceError(Response response, byte[] body) {
        JsonNode json = parseJson(body);
        String code = json.path("code").textValue();
        String error = json.path("error").textValue();
        String requestId = response.header("X-DD-Request-Id");
        if (requestId == null) {
            requestId = json.path("requestId").textValue();
        }
        Long retryAfterMs = retryAfter(response.header("X-DD-Retry-After-Ms"));
        if (retryAfterMs == null) {
            retryAfterMs = retryAfterSecondsInMs(response.header("Retry-After"));
        }
        if (code == null || code.isEmpty()) {
            code = "unknown";
        }
        return apiError(
                response.code(), code, error == null ? code : error, requestId, retryAfterMs);
    }

    static JsonNode parseJson(byte[] body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            return MAPPER.missingNode();
        }
    }

    private static Map<String, List<String>> headers(Headers raw) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < raw.size(); i++) {
            headers.computeIfAbsent(raw.name(i), k -> new ArrayList<>()).add(raw.value(i));
        }
        headers.replaceAll((name, values) -> List.copyOf(values));
        return headers;
    }

    /**
     * Decodes a gzip or deflate body and drops the headers that described the encoded form. A body
     * that fails to decode or would decode to more than 16 MiB, and any other encoding, is kept as
     * sent.
     */
    private static byte[] decode(Map<String, List<String>> headers, byte[] body) {
        String encoding = first(headers, "Content-Encoding");
        byte[] decoded = null;
        if ("gzip".equalsIgnoreCase(encoding)) {
            decoded = gunzip(body);
        } else if ("deflate".equalsIgnoreCase(encoding)) {
            decoded = inflate(body, false);
            if (decoded == null) {
                decoded = inflate(body, true);
            }
        }
        if (decoded == null) {
            return body;
        }
        headers.remove("Content-Encoding");
        headers.remove("Content-Length");
        return decoded;
    }

    private static byte[] gunzip(byte[] body) {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return capped(in.readNBytes(MAX_DECODED_BYTES + 1));
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] capped(byte[] decoded) {
        return decoded.length > MAX_DECODED_BYTES ? null : decoded;
    }

    /** Inflates a zlib-wrapped body, or a raw deflate one when {@code raw}. */
    private static byte[] inflate(byte[] body, boolean raw) {
        Inflater inflater = new Inflater(raw);
        try (InputStream in = new InflaterInputStream(new ByteArrayInputStream(body), inflater)) {
            byte[] out = capped(in.readNBytes(MAX_DECODED_BYTES + 1));
            return inflater.finished() ? out : null;
        } catch (IOException e) {
            return null;
        } finally {
            inflater.end();
        }
    }
}
