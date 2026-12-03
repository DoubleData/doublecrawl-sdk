// Command check runs the live checks of the Go SDK against the production API.
// It reads DOUBLECRAWL_API_KEY and DOUBLECRAWL_BILLING_KEY.
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"strings"
	"time"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

type check struct {
	name string
	run  func(ctx context.Context, c *doublecrawl.Client) error
}

func main() {
	client, err := doublecrawl.New()
	if err != nil {
		fmt.Println("FAIL 0 client:", err)
		os.Exit(1)
	}
	for i, ch := range checks() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
		err := ch.run(ctx, client)
		cancel()
		if err != nil {
			fmt.Printf("FAIL %d %s: %v\n", i+1, ch.name, err)
			os.Exit(1)
		}
		fmt.Printf("ok %d %s\n", i+1, ch.name)
	}
}

func checks() []check {
	return []check{
		{"fetch example.com", func(ctx context.Context, c *doublecrawl.Client) error {
			page, err := c.Fetch(ctx, "https://example.com/", nil)
			if err != nil {
				return err
			}
			return all(
				expect(page.Outcome == "delivered", "outcome %q", page.Outcome),
				expect(page.Status == 200, "status %d", page.Status),
				expect(strings.Contains(page.Text(), "Example Domain"), "body has no %q", "Example Domain"),
				expect(page.RequestID != "", "no request id"),
			)
		}},
		{"post to httpbin", func(ctx context.Context, c *doublecrawl.Client) error {
			page, err := c.Fetch(ctx, "https://httpbin.org/anything", &doublecrawl.FetchOptions{
				Method: "POST",
				Header: http.Header{"X-Sdk-Check": {"yes"}, "Content-Type": {"text/plain"}},
				Body:   []byte("hello sdk"),
			})
			if err != nil {
				return err
			}
			if err := page.CheckOutcome(); err != nil {
				return err
			}
			var echo struct {
				Method  string            `json:"method"`
				Data    string            `json:"data"`
				Headers map[string]string `json:"headers"`
			}
			if err := page.JSON(&echo); err != nil {
				return err
			}
			return all(
				expect(echo.Method == "POST", "method %q", echo.Method),
				expect(echo.Data == "hello sdk", "data %q", echo.Data),
				expect(echo.Headers["X-Sdk-Check"] == "yes", "X-Sdk-Check %q", echo.Headers["X-Sdk-Check"]),
			)
		}},
		{"missing page is absent", func(ctx context.Context, c *doublecrawl.Client) error {
			page, err := c.Fetch(ctx, "https://example.com/doublecrawl-sdk-missing", nil)
			if err != nil {
				return err
			}
			return all(
				expect(page.Status == 404, "status %d", page.Status),
				expect(page.Outcome == "absent", "outcome %q", page.Outcome),
				isKind(page.CheckOutcome(), doublecrawl.ErrAbsent),
			)
		}},
		{"session is kept", func(ctx context.Context, c *doublecrawl.Client) error {
			sid := "sdk-verify-go-" + randomHex(4)
			opts := &doublecrawl.FetchOptions{SessionID: sid}
			first, err := c.Fetch(ctx, "https://example.com/", opts)
			if err != nil {
				return err
			}
			second, err := c.Fetch(ctx, "https://example.com/", opts)
			if err != nil {
				return err
			}
			return all(
				expect(first.SessionID == sid && second.SessionID == sid, "session ids %q, %q", first.SessionID, second.SessionID),
				expect(first.SessionState == "new", "first session state %q", first.SessionState),
				expect(second.SessionState == "continued", "second session state %q", second.SessionState),
			)
		}},
		{"country is accepted", func(ctx context.Context, c *doublecrawl.Client) error {
			page, err := c.Fetch(ctx, "https://example.com/", &doublecrawl.FetchOptions{Country: "DE"})
			if err != nil {
				return err
			}
			return page.CheckOutcome()
		}},
		{"connections: an unreachable API server is passed over", func(ctx context.Context, _ *doublecrawl.Client) error {
			ips, err := net.DefaultResolver.LookupHost(ctx, "api.doublecrawl.com")
			if err != nil {
				return err
			}
			// 192.0.2.1 is a documentation address that never answers; 100 s leaves room to move on after its 5 s.
			nodes := []string{"192.0.2.1"}
			for _, ip := range ips {
				if parsed := net.ParseIP(ip); parsed != nil && parsed.To4() != nil {
					nodes = append(nodes, ip)
				}
			}
			c, err := doublecrawl.New(doublecrawl.WithNodes(nodes...), doublecrawl.WithTimeout(100*time.Second))
			if err != nil {
				return err
			}
			for _, sid := range []string{"", "sdk-verify-go-nodes-" + randomHex(4)} {
				page, err := c.Fetch(ctx, "https://example.com/", &doublecrawl.FetchOptions{SessionID: sid})
				if err != nil {
					return err
				}
				if err := page.CheckOutcome(); err != nil {
					return err
				}
			}
			return nil
		}},
		{"connections: by hostname", func(ctx context.Context, _ *doublecrawl.Client) error {
			c, err := doublecrawl.New(doublecrawl.WithNodes())
			if err != nil {
				return err
			}
			page, err := c.Fetch(ctx, "https://example.com/", nil)
			if err != nil {
				return err
			}
			return page.CheckOutcome()
		}},
		{"local validation", func(ctx context.Context, c *doublecrawl.Client) error {
			_, ftpErr := c.Fetch(ctx, "ftp://example.com/", nil)
			_, timeoutErr := c.Fetch(ctx, "https://example.com/", &doublecrawl.FetchOptions{Timeout: 10 * time.Second})
			return all(isKind(ftpErr, doublecrawl.ErrValidation), isKind(timeoutErr, doublecrawl.ErrValidation))
		}},
		{"invalid api key", func(ctx context.Context, _ *doublecrawl.Client) error {
			invalid, err := doublecrawl.New(doublecrawl.WithAPIKey("ddr_invalid"))
			if err != nil {
				return err
			}
			_, err = invalid.Fetch(ctx, "https://example.com/", nil)
			var e *doublecrawl.Error
			return all(isKind(err, doublecrawl.ErrAuthentication), expect(errors.As(err, &e) && e.RequestID != "", "no request id"))
		}},
		{"billing", func(ctx context.Context, c *doublecrawl.Client) error {
			b := c.Billing()
			balance, err := b.Balance(ctx)
			if err != nil {
				return err
			}
			if balance.Total < 0 {
				return fmt.Errorf("total %d", balance.Total)
			}
			for _, lot := range balance.Lots {
				if lot.Remaining > lot.Amount {
					return fmt.Errorf("lot %s has %d remaining of %d", lot.ID, lot.Remaining, lot.Amount)
				}
			}
			if _, err := b.Usage(ctx, nil); err != nil {
				return err
			}
			byDay, err := b.Usage(ctx, &doublecrawl.UsageOptions{ByDay: true})
			if err != nil {
				return err
			}
			if byDay.By != "day" {
				return fmt.Errorf("by %q", byDay.By)
			}
			if _, err := b.Invoices(ctx, ""); err != nil {
				return err
			}
			keys, err := b.Keys(ctx)
			if err != nil {
				return err
			}
			if len(keys) == 0 {
				return errors.New("no keys")
			}
			_, err = b.Agents(ctx)
			return err
		}},
		{"invalid billing key", func(ctx context.Context, _ *doublecrawl.Client) error {
			invalid, err := doublecrawl.New(doublecrawl.WithBillingKey("dcb_invalid"))
			if err != nil {
				return err
			}
			_, err = invalid.Billing().Balance(ctx)
			return isKind(err, doublecrawl.ErrAuthentication)
		}},
	}
}

// expect returns nil when ok, else an error built from format and args.
func expect(ok bool, format string, args ...any) error {
	if ok {
		return nil
	}
	return fmt.Errorf(format, args...)
}

// all returns the first non-nil error.
func all(errs ...error) error {
	for _, err := range errs {
		if err != nil {
			return err
		}
	}
	return nil
}

func isKind(err error, sentinel error) error {
	if errors.Is(err, sentinel) {
		return nil
	}
	return fmt.Errorf("want %v, got %v", sentinel, err)
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
