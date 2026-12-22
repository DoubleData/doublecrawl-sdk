package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.PermissionDeniedException;
import com.doublecrawl.errors.RateLimitException;
import com.doublecrawl.errors.TargetBlockedException;
import org.junit.jupiter.api.Test;

class TargetBlockedTest {
    @Test
    void targetBlockedIsAPermissionDenied() {
        ApiException e =
                Answers.apiError(
                        403,
                        "target_blocked",
                        "target domain is on the restricted list",
                        "r1",
                        null);
        assertInstanceOf(TargetBlockedException.class, e);
        assertInstanceOf(PermissionDeniedException.class, e);
    }

    @Test
    void otherForbiddenStaysPlain() {
        ApiException e = Answers.apiError(403, "requester_suspended", "suspended", "r1", null);
        assertInstanceOf(PermissionDeniedException.class, e);
        assertFalse(e instanceof TargetBlockedException);
    }

    @Test
    void targetRateLimitedIsARateLimit() {
        ApiException e = Answers.apiError(429, "target_rate_limited", "rate limited", "r1", 1000L);
        assertInstanceOf(RateLimitException.class, e);
    }
}
