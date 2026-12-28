package readme;

import com.doublecrawl.Content;
import com.doublecrawl.DoubleCrawl;
import com.doublecrawl.FetchRequest;
import com.doublecrawl.Format;
import com.doublecrawl.Page;
import com.doublecrawl.UsageQuery;
import com.doublecrawl.errors.AbsentException;
import com.doublecrawl.errors.ApiException;
import com.doublecrawl.errors.InsufficientCreditsException;
import com.doublecrawl.model.Balance;
import com.doublecrawl.model.Invoice;
import com.doublecrawl.model.InvoicePage;
import com.doublecrawl.model.Usage;
import com.doublecrawl.model.UsageItem;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;

/**
 * The code samples of README.md, kept here so the build proves they compile. Each method body is
 * one sample, copied verbatim into the README. Nothing calls them.
 */
@SuppressWarnings({"unused", "unchecked"})
final class ReadmeSamples {
    private ReadmeSamples() {}

    static void hero() {
        try (DoubleCrawl client = DoubleCrawl.fromEnv()) { // reads DOUBLECRAWL_API_KEY
            Page page = client.fetch("https://example.com/");
            System.out.println(page.status() + " " + page.outcomeValue()); // 200 delivered
        }
    }

    static void quickstart() {
        try (DoubleCrawl client = DoubleCrawl.fromEnv()) {
            // Fetch a page. You get the target's answer whatever its status.
            Page page = client.fetch("https://example.com/");
            System.out.println(page.status() + " " + page.outcome() + " " + page.requestId());
            System.out.println(page.text().substring(0, 80));

            // Send a POST with headers and a body.
            Page echo =
                    client.fetch(
                            FetchRequest.builder("https://httpbin.org/anything")
                                    .method("POST")
                                    .header("Content-Type", "application/json")
                                    .body("{\"hello\":\"world\"}")
                                    .build());
            Map<String, Object> json = echo.json(Map.class);
            System.out.println(json.get("json")); // {hello=world}

            // See your credits.
            Balance balance = client.billing().balance();
            System.out.println(balance.total() + " credits left");
        }
    }

    static void configuration() {
        try (DoubleCrawl client =
                DoubleCrawl.builder()
                        .apiKey("ddr_...")
                        .billingKey("dcb_...")
                        .timeout(Duration.ofSeconds(180))
                        .billingTimeout(Duration.ofSeconds(10))
                        .maxRetries(2)
                        .build()) {
            client.fetch("https://example.com/");
        }
    }

    static void ownHttpClient() {
        OkHttpClient http = new OkHttpClient();
        try (DoubleCrawl client = DoubleCrawl.builder().httpClient(http).build()) {
            client.fetch("https://example.com/");
        }
        // The SDK does not close a client you pass in.
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    static void multiValueHeader(DoubleCrawl client) {
        // A header with two values, sent in order
        client.fetch(
                FetchRequest.builder("https://httpbin.org/headers")
                        .header("Accept", "text/html")
                        .header("Accept", "application/json")
                        .build());
    }

    static void markdown(DoubleCrawl client) {
        Page page =
                client.fetch(
                        FetchRequest.builder("https://example.com/")
                                .format(Format.MARKDOWN)
                                .content(Content.MAIN)
                                .build());
        if ("markdown".equals(page.format().orElse(""))) {
            String markdown = page.text();
        } else {
            byte[] raw = page.body(); // as the website sent it; page.formatReason() says why
        }
    }

    static void raiseForOutcome(DoubleCrawl client) {
        try {
            Page page =
                    client.fetch("https://example.com/doublecrawl-sdk-missing").raiseForOutcome();
            System.out.println(page.text());
        } catch (AbsentException e) {
            System.out.println("no such page: " + e.page().status()); // no such page: 404
        }
    }

    static void errors(DoubleCrawl client) {
        try {
            client.fetch("https://example.com/");
        } catch (InsufficientCreditsException e) {
            System.out.println("top up at https://app.doublecrawl.com");
        } catch (ApiException e) {
            System.out.println(
                    e.status() + " " + e.code() + " " + e.requestId() + " " + e.retryAfterMs());
        }
    }

    static void timeouts(DoubleCrawl client) {
        Page page =
                client.fetch(
                        FetchRequest.builder("https://example.com/")
                                .timeout(Duration.ofSeconds(180))
                                .build());
    }

    static void sessions(DoubleCrawl client) {
        FetchRequest request =
                FetchRequest.builder("https://example.com/").sessionId("checkout-42").build();
        Page first = client.fetch(request);
        Page second = client.fetch(request);
        System.out.println(
                first.sessionState().orElse("") + " " + second.sessionState().orElse(""));
        // new continued
    }

    static void routerNodes() {
        // Only these nodes, never refreshed; also with an http:// base URL.
        DoubleCrawl pinned =
                DoubleCrawl.builder().nodes(List.of("192.0.2.10", "192.0.2.11")).build();
        // By hostname, as without routing.
        DoubleCrawl plain = DoubleCrawl.builder().nodes(List.of()).build();
    }

    static void billing(DoubleCrawl client) {
        // Credits spent per day in November 2026
        Usage usage =
                client.billing()
                        .usage(
                                UsageQuery.builder()
                                        .from(LocalDate.of(2026, 11, 1))
                                        .to(LocalDate.of(2026, 12, 1))
                                        .byDay(true)
                                        .build());
        for (UsageItem item : usage.items()) {
            System.out.println(item.day().orElseThrow() + " " + item.name() + " " + item.credits());
        }
        System.out.println("total " + usage.totals().credits());

        // Every invoice, page by page
        String cursor = null;
        do {
            InvoicePage page = client.billing().invoices(cursor);
            for (Invoice invoice : page.items()) {
                System.out.println(
                        invoice.date() + " " + invoice.amountCents() + " " + invoice.status());
            }
            cursor = page.nextCursor().orElse(null);
        } while (cursor != null);
    }
}
