package doublecrawl_test

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/http/httptest"
	"time"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

// exampleService stands in for DoubleCrawl so the runnable examples need no network.
func exampleService() *httptest.Server {
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/request":
			w.Header().Set("X-DD-Answered-By", "target")
			w.Header().Set("X-DD-Target-Outcome", "delivered")
			w.Header().Set("X-DD-Request-Id", r.Header.Get("X-DD-Request-Id"))
			w.Header().Set("Content-Type", "text/html")
			fmt.Fprint(w, "<title>Example Domain</title>")
		case "/api/v1/balance":
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprint(w, `{"total":"600","lots":[`+
				`{"id":"lot-1","source":"signup","amount":"500","remaining":"500","expiresAt":null,"createdAt":"2026-11-09T23:23:59Z"},`+
				`{"id":"lot-2","source":"bonus_2fa","amount":"100","remaining":"100","expiresAt":"2027-02-08T15:47:44Z","createdAt":"2026-11-10T15:47:44Z"}]}`)
		default:
			http.NotFound(w, r)
		}
	}))
}

func ExampleClient_Fetch() {
	srv := exampleService()
	defer srv.Close()

	client, err := doublecrawl.New(doublecrawl.WithAPIKey("ddr_example"), doublecrawl.WithBaseURL(srv.URL))
	if err != nil {
		log.Fatal(err)
	}
	page, err := client.Fetch(context.Background(), "https://example.com/", &doublecrawl.FetchOptions{RequestID: "example-1"})
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(page.Status, page.Outcome, page.RequestID)
	fmt.Println(page.Text())
	// Output:
	// 200 delivered example-1
	// <title>Example Domain</title>
}

func ExampleBilling_Balance() {
	srv := exampleService()
	defer srv.Close()

	client, err := doublecrawl.New(doublecrawl.WithBillingKey("dcb_example"), doublecrawl.WithBillingBaseURL(srv.URL+"/api/v1"))
	if err != nil {
		log.Fatal(err)
	}
	balance, err := client.Billing().Balance(context.Background())
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(balance.Total, "credits")
	for _, lot := range balance.Lots {
		expires := "never"
		if lot.ExpiresAt != nil {
			expires = lot.ExpiresAt.Format(time.DateOnly)
		}
		fmt.Println(lot.Source, lot.Remaining, expires)
	}
	// Output:
	// 600 credits
	// signup 500 never
	// bonus_2fa 100 2027-02-08
}

// The examples below call the live service, so they are compiled but not run.

func Example() {
	ctx := context.Background()
	client, err := doublecrawl.New() // reads DOUBLECRAWL_API_KEY and DOUBLECRAWL_BILLING_KEY
	if err != nil {
		log.Fatal(err)
	}

	// Fetch a page. Any answer from the target is a Page, whatever its status.
	page, err := client.Fetch(ctx, "https://example.com/", nil)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(page.Status, page.Outcome, page.RequestID)

	// Send a POST with headers and a body.
	echo, err := client.Fetch(ctx, "https://httpbin.org/anything", &doublecrawl.FetchOptions{
		Method: "POST",
		Header: http.Header{"Content-Type": {"application/json"}},
		Body:   []byte(`{"hello":"world"}`),
	})
	if err != nil {
		log.Fatal(err)
	}
	var reply struct {
		JSON map[string]string `json:"json"`
	}
	if err := echo.JSON(&reply); err != nil {
		log.Fatal(err)
	}
	fmt.Println(reply.JSON["hello"])

	// See your credits.
	balance, err := client.Billing().Balance(ctx)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(balance.Total, "credits left")
}

func ExampleFetchOptions() {
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	page, err := client.Fetch(context.Background(), "https://httpbin.org/headers", &doublecrawl.FetchOptions{
		// Two Accept headers, sent in this order.
		Header:  http.Header{"Accept": {"text/html", "application/json"}},
		Country: "DE",
		Timeout: 3 * time.Minute,
	})
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(page.Status)
}

func ExamplePage_CheckOutcome() {
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	page, err := client.Fetch(context.Background(), "https://example.com/doublecrawl-sdk-missing", nil)
	if err != nil {
		log.Fatal(err)
	}
	if err := page.CheckOutcome(); errors.Is(err, doublecrawl.ErrAbsent) {
		fmt.Println("no such page:", page.Status) // no such page: 404
	} else if err != nil {
		log.Fatal(err)
	}
}

func ExampleError() {
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	_, err = client.Fetch(context.Background(), "https://example.com/", nil)
	var e *doublecrawl.Error
	switch {
	case err == nil:
		fmt.Println("fetched")
	case errors.Is(err, doublecrawl.ErrInsufficientCredits):
		fmt.Println("top up at https://app.doublecrawl.com")
	case errors.Is(err, doublecrawl.ErrAPI) && errors.As(err, &e):
		fmt.Println(e.Status, e.Code, e.RequestID)
		if e.RetryAfter != nil {
			fmt.Println("the service advises asking again in", *e.RetryAfter)
		}
	default:
		log.Fatal(err)
	}
}

func ExampleFetchOptions_session() {
	ctx := context.Background()
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	opts := &doublecrawl.FetchOptions{SessionID: "checkout-42"}
	first, err := client.Fetch(ctx, "https://example.com/", opts)
	if err != nil {
		log.Fatal(err)
	}
	second, err := client.Fetch(ctx, "https://example.com/", opts)
	if err != nil {
		log.Fatal(err)
	}
	fmt.Println(first.SessionState, second.SessionState) // new continued
}

func ExampleFetchOptions_markdown() {
	ctx := context.Background()
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	page, err := client.Fetch(ctx, "https://example.com/", &doublecrawl.FetchOptions{Format: "markdown", Content: "main"})
	if err != nil {
		log.Fatal(err)
	}
	if page.Format == "markdown" {
		fmt.Println(page.Text())
	} else {
		fmt.Println("kept as sent:", page.FormatReason) // such as not_html
	}
}

func ExampleBilling_Usage() {
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	// Credits spent per day in November 2026: To is exclusive.
	usage, err := client.Billing().Usage(context.Background(), &doublecrawl.UsageOptions{
		From:  time.Date(2026, time.November, 1, 0, 0, 0, 0, time.UTC),
		To:    time.Date(2026, time.December, 1, 0, 0, 0, 0, time.UTC),
		ByDay: true,
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, item := range usage.Items {
		fmt.Println(item.Day.Format(time.DateOnly), item.Name, item.Credits)
	}
	fmt.Println("total", usage.Totals.Credits)
}

func ExampleBilling_Invoices() {
	ctx := context.Background()
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	// Every invoice, page by page.
	cursor := ""
	for {
		page, err := client.Billing().Invoices(ctx, cursor)
		if err != nil {
			log.Fatal(err)
		}
		for _, invoice := range page.Items {
			fmt.Println(invoice.Date.Format(time.DateOnly), invoice.AmountCents, invoice.Status)
		}
		if page.NextCursor == "" {
			break
		}
		cursor = page.NextCursor
	}
}
