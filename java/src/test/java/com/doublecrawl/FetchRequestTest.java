package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.doublecrawl.errors.ValidationException;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class FetchRequestTest {
    private static FetchRequest.Builder valid() {
        return FetchRequest.builder("https://example.com/");
    }

    @Test
    void testValidationRejectsUrl() {
        for (String url :
                new String[] {
                    "ftp://example.com/",
                    "example.com",
                    "https://",
                    "https://:80/",
                    "https://user@/",
                    "https://e.com:abc/",
                    "https://e.com:0/",
                    "https://e.com:70000/",
                    "https://e.com:123456/",
                    "https://e.com:80:90/",
                    "https://[::1]:99999/",
                    "https://[::1]x/",
                    "https://example.com/a b",
                    " https://example.com/",
                    "https://example.com/\n",
                    "https://exa\tmple.com/",
                    "https://example.com/\u0000",
                    "https://example.com/\u007f",
                    "/path",
                    "",
                    null
                }) {
            assertThrows(
                    ValidationException.class, () -> FetchRequest.builder(url).build(), "" + url);
        }
    }

    @Test
    void testValidationRejectsHeaderName() {
        for (String name : new String[] {"Bad Header", "", "X:Y", "Ünicode"}) {
            assertThrows(ValidationException.class, () -> valid().header(name, "v").build(), name);
        }
    }

    @Test
    void testValidationRejectsSessionId() {
        for (String id : new String[] {"has spaces", "", "a".repeat(129), "a/b"}) {
            assertThrows(ValidationException.class, () -> valid().sessionId(id).build(), id);
        }
    }

    @Test
    void testValidationRejectsRequestId() {
        for (String id : new String[] {"has spaces", "", "a".repeat(129), "a/b"}) {
            assertThrows(ValidationException.class, () -> valid().requestId(id).build(), id);
        }
    }

    @Test
    void testValidationRejectsCountry() {
        for (String country : new String[] {"DEU", "D", "1A", ""}) {
            assertThrows(
                    ValidationException.class, () -> valid().country(country).build(), country);
        }
    }

    @Test
    void testValidationRejectsRedirect() {
        assertEquals("follow", Redirect.FOLLOW.value());
        assertEquals("manual", Redirect.MANUAL.value());
        assertFalse(
                new String(valid().redirect(null).build().toJson(), StandardCharsets.UTF_8)
                        .contains("redirect"));
    }

    @Test
    void testValidationRejectsContentMainWithoutMarkdown() {
        assertThrows(ValidationException.class, () -> valid().content(Content.MAIN).build());
        assertThrows(
                ValidationException.class,
                () -> valid().format(Format.RAW).content(Content.MAIN).build());
        valid().format(Format.MARKDOWN).content(Content.MAIN).build();
        valid().format(Format.RAW).content(Content.FULL).build();
    }

    @Test
    void testValidationRejectsTimeout() {
        ValidationException e =
                assertThrows(
                        ValidationException.class,
                        () -> valid().timeout(Duration.ofSeconds(10)).build());
        assertTrue(e.getMessage().contains("85 s"), e.getMessage());
        assertThrows(
                ValidationException.class,
                () -> valid().timeout(Duration.ofMillis(89_999)).build());
        assertThrows(ValidationException.class, () -> valid().timeout(Duration.ZERO).build());
        assertThrows(
                ValidationException.class,
                () -> valid().timeout(Duration.ofHours(24).plusNanos(1)).build());
        assertThrows(
                ValidationException.class,
                () -> valid().timeout(Duration.ofSeconds(Long.MAX_VALUE)).build());
        valid().timeout(Duration.ofHours(24)).build();
    }

    @Test
    void testHeaderOrderKeepsTheFirst64Names() throws Exception {
        FetchRequest.Builder b = valid();
        for (int i = 0; i < 70; i++) {
            b.header("X-H" + i, "v");
        }
        JsonNode order = Fixtures.MAPPER.readTree(b.build().toJson()).get("headerOrder");
        assertEquals(64, order.size());
        for (int i = 0; i < 64; i++) {
            assertEquals("X-H" + i, order.get(i).asText());
        }
    }

    @Test
    void testEmptyMethodIsGet() throws Exception {
        JsonNode json = Fixtures.MAPPER.readTree(valid().method("").build().toJson());
        assertEquals("GET", json.get("method").asText());
    }
}
