import com.doublecrawl.DoubleCrawl;
import com.doublecrawl.FetchRequest;
import com.doublecrawl.Outcome;
import com.doublecrawl.Page;
import com.doublecrawl.UsageQuery;
import com.doublecrawl.errors.AbsentException;
import com.doublecrawl.errors.AuthenticationException;
import com.doublecrawl.errors.ValidationException;
import com.doublecrawl.model.Balance;
import com.doublecrawl.model.Lot;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Live checks of the Java SDK against the production API. Reads DOUBLECRAWL_API_KEY and
 * DOUBLECRAWL_BILLING_KEY.
 */
public final class Check {
    interface Run {
        void run() throws Exception;
    }

    private static final DoubleCrawl CLIENT = DoubleCrawl.fromEnv();
    private static final String SID =
            String.format("sdk-verify-java-%08x", new SecureRandom().nextInt());

    public static void main(String[] args) {
        Map<String, Run> checks = new LinkedHashMap<>();
        checks.put("fetch example.com", Check::fetchExample);
        checks.put("post to httpbin", Check::postToHttpbin);
        checks.put("missing page is absent", Check::missingPage);
        checks.put("session is kept", Check::session);
        checks.put("country is accepted", Check::country);
        checks.put("connections: an unreachable API server is passed over", Check::unreachableNode);
        checks.put("connections: by hostname", Check::nodesOff);
        checks.put("local validation", Check::validation);
        checks.put("invalid api key", Check::invalidApiKey);
        checks.put("billing", Check::billing);
        checks.put("invalid billing key", Check::invalidBillingKey);

        boolean failed = false;
        try (CLIENT) {
            int n = 0;
            for (Map.Entry<String, Run> check : checks.entrySet()) {
                n++;
                try {
                    check.getValue().run();
                    System.out.println("ok " + n + " " + check.getKey());
                } catch (Exception e) {
                    System.out.println("FAIL " + n + " " + check.getKey() + ": " + e);
                    failed = true;
                    break;
                }
            }
        }
        if (failed) {
            System.exit(1);
        }
    }

    private static void fetchExample() {
        Page page = CLIENT.fetch("https://example.com/");
        check(page.outcome() == Outcome.DELIVERED, "outcome " + page.outcomeValue());
        check(page.status() == 200, "status " + page.status());
        check(page.text().contains("Example Domain"), "body has no \"Example Domain\"");
        check(!page.requestId().isEmpty(), "no request id");
    }

    @SuppressWarnings("unchecked")
    private static void postToHttpbin() {
        Page page =
                CLIENT.fetch(
                        FetchRequest.builder("https://httpbin.org/anything")
                                .method("POST")
                                .header("X-Sdk-Check", "yes")
                                .header("Content-Type", "text/plain")
                                .body("hello sdk")
                                .build());
        check(page.outcome() == Outcome.DELIVERED, "outcome " + page.outcomeValue());
        Map<String, Object> echo = page.json(Map.class);
        check("POST".equals(echo.get("method")), "method " + echo.get("method"));
        check("hello sdk".equals(echo.get("data")), "data " + echo.get("data"));
        Map<String, Object> headers = (Map<String, Object>) echo.get("headers");
        Object marker = headers.get("X-Sdk-Check");
        check("yes".equals(marker), "X-Sdk-Check " + marker);
    }

    private static void unreachableNode() throws Exception {
        // 192.0.2.1 is a documentation address that never answers; 100 s leaves room to move on
        // after its 5 s.
        List<String> nodes = new ArrayList<>(List.of("192.0.2.1"));
        for (InetAddress address : InetAddress.getAllByName("api.doublecrawl.com")) {
            if (address instanceof Inet4Address) {
                nodes.add(address.getHostAddress());
            }
        }
        try (DoubleCrawl client =
                DoubleCrawl.builder().nodes(nodes).timeout(Duration.ofSeconds(100)).build()) {
            for (String sessionId : Arrays.asList(null, SID + "-nodes")) {
                FetchRequest.Builder request = FetchRequest.builder("https://example.com/");
                if (sessionId != null) {
                    request.sessionId(sessionId);
                }
                Page page = client.fetch(request.build());
                check(page.outcome() == Outcome.DELIVERED, "outcome " + page.outcomeValue());
            }
        }
    }

    private static void nodesOff() {
        try (DoubleCrawl client = DoubleCrawl.builder().nodes(List.of()).build()) {
            Page page = client.fetch("https://example.com/");
            check(page.outcome() == Outcome.DELIVERED, "outcome " + page.outcomeValue());
        }
    }

    private static void missingPage() {
        Page page = CLIENT.fetch("https://example.com/doublecrawl-sdk-missing");
        check(page.status() == 404, "status " + page.status());
        check(page.outcome() == Outcome.ABSENT, "outcome " + page.outcomeValue());
        expectThrows(AbsentException.class, page::raiseForOutcome);
    }

    private static void session() {
        FetchRequest request = FetchRequest.builder("https://example.com/").sessionId(SID).build();
        Page first = CLIENT.fetch(request);
        Page second = CLIENT.fetch(request);
        check(
                first.sessionId().equals(Optional.of(SID))
                        && second.sessionId().equals(Optional.of(SID)),
                "session ids " + first.sessionId() + ", " + second.sessionId());
        check(
                first.sessionState().equals(Optional.of("new")),
                "first session state " + first.sessionState());
        check(
                second.sessionState().equals(Optional.of("continued")),
                "second session state " + second.sessionState());
    }

    private static void country() {
        Page page =
                CLIENT.fetch(FetchRequest.builder("https://example.com/").country("DE").build());
        check(page.outcome() == Outcome.DELIVERED, "outcome " + page.outcomeValue());
    }

    private static void validation() {
        expectThrows(ValidationException.class, () -> CLIENT.fetch("ftp://example.com/"));
        expectThrows(
                ValidationException.class,
                () ->
                        CLIENT.fetch(
                                FetchRequest.builder("https://example.com/")
                                        .timeout(Duration.ofSeconds(10))
                                        .build()));
    }

    private static void invalidApiKey() {
        try (DoubleCrawl invalid = DoubleCrawl.builder().apiKey("ddr_invalid").build()) {
            AuthenticationException e =
                    expectThrows(
                            AuthenticationException.class,
                            () -> invalid.fetch("https://example.com/"));
            check(e.requestId().filter(id -> !id.isEmpty()).isPresent(), "no request id");
        }
    }

    private static void billing() {
        Balance balance = CLIENT.billing().balance();
        check(balance.total() >= 0, "total " + balance.total());
        for (Lot lot : balance.lots()) {
            check(lot.remaining() <= lot.amount(), "lot " + lot.id() + " exceeds its amount");
        }
        CLIENT.billing().usage();
        String by = CLIENT.billing().usage(UsageQuery.builder().byDay(true).build()).by();
        check("day".equals(by), "by " + by);
        CLIENT.billing().invoices();
        check(!CLIENT.billing().keys().isEmpty(), "no keys");
        CLIENT.billing().agents();
    }

    private static void invalidBillingKey() {
        try (DoubleCrawl invalid = DoubleCrawl.builder().billingKey("dcb_invalid").build()) {
            expectThrows(AuthenticationException.class, () -> invalid.billing().balance());
        }
    }

    private static void check(boolean condition, String why) {
        if (!condition) {
            throw new IllegalStateException(why);
        }
    }

    private static <E extends Exception> E expectThrows(Class<E> type, Run run) {
        try {
            run.run();
        } catch (Exception e) {
            check(e.getClass() == type, "expected " + type.getSimpleName() + ", got " + e);
            return type.cast(e);
        }
        throw new IllegalStateException("expected " + type.getSimpleName() + ", got no error");
    }
}
