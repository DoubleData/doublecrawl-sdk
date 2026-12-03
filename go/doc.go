// Package doublecrawl is the Go client for the DoubleCrawl fetch and Billing APIs.
//
// A Client sends each Fetch through the DoubleCrawl service, which reaches the
// target and relays its answer as a Page. Errors are *Error values; match them
// with errors.Is against the sentinels (ErrAuthentication, ErrInsufficientCredits, ...)
// or read Kind after errors.As. Client.Billing reads credits, usage, invoices, keys
// and agents with the Billing API key (DOUBLECRAWL_BILLING_KEY); each Billing call
// has its own timeout (WithBillingTimeout, default 30 s).
//
// A Fetch is retried (WithMaxRetries, default 1) only on failures safe to repeat at
// once, and only while 155 s of its timeout remain; otherwise Error.RetryAfter and
// Page.RetryAfter carry the service's advice on when to ask again.
//
//	client, err := doublecrawl.New() // key from DOUBLECRAWL_API_KEY
//	if err != nil {
//		return err
//	}
//	page, err := client.Fetch(ctx, "https://example.com/", nil)
//	if err != nil {
//		return err
//	}
//	if err := page.CheckOutcome(); err != nil {
//		return err
//	}
//	fmt.Println(page.Status, page.Text())
package doublecrawl
