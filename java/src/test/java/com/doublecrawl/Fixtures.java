package com.doublecrawl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import okhttp3.mockwebserver.MockResponse;
import okio.Buffer;
import org.junit.jupiter.api.Assumptions;

/**
 * Reads the shared contract data into fake-server answers. Tests that need it are skipped when the
 * data is not next to this directory, as in a copy of the package outside the repository.
 */
final class Fixtures {
    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CONTRACT = "../contract";

    private Fixtures() {}

    static JsonNode cases() {
        return read(CONTRACT + "/fixtures.json").get("cases");
    }

    static JsonNode nodes() {
        return read(CONTRACT + "/nodes.json");
    }

    static JsonNode fetchCase(String name) {
        for (JsonNode c : cases()) {
            if (name.equals(c.get("name").asText())) {
                return c;
            }
        }
        throw new IllegalArgumentException("no fixture named " + name);
    }

    /** The rows of {@code retry-advice.json}. */
    static JsonNode retryAdvice() {
        return read(CONTRACT + "/retry-advice.json").get("rows");
    }

    /** The recorded router answer of a {@code fixtures.json} case. */
    static MockResponse answer(JsonNode c) {
        JsonNode response = c.get("response");
        MockResponse answer = new MockResponse().setResponseCode(response.get("status").asInt());
        for (JsonNode header : response.get("headers")) {
            answer.addHeader(header.get(0).asText(), header.get(1).asText());
        }
        byte[] body = Base64.getDecoder().decode(response.get("bodyBase64").asText());
        return answer.setBody(new Buffer().write(body));
    }

    /** The recorded Billing answer in {@code contract/billing/<name>.json}. */
    static MockResponse billing(String name) {
        JsonNode envelope = read(CONTRACT + "/billing/" + name + ".json");
        MockResponse answer = new MockResponse().setResponseCode(envelope.get("status").asInt());
        for (JsonNode header : envelope.get("headers")) {
            answer.addHeader(header.get(0).asText(), header.get(1).asText());
        }
        return answer.setBody(envelope.get("body").toString());
    }

    private static JsonNode read(String path) {
        Assumptions.assumeTrue(
                new File(CONTRACT).isDirectory(),
                "skipped: the shared contract data is not at " + CONTRACT);
        try {
            return MAPPER.readTree(new File(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
