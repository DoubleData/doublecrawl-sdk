<div align="center">

# DoubleCrawl SDKs

[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](./LICENSE)
[![CI](https://github.com/doubledata/doublecrawl-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/doubledata/doublecrawl-sdk/actions/workflows/ci.yml)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [CLI](https://github.com/doubledata/doublecrawl-cli)

</div>

DoubleCrawl fetches web pages for you through one API call. These are its official SDKs: give one a URL, get back
the page's status, headers and body, and the service's outcome.

You get the site's own page: DoubleCrawl picks the route, exit address and browser identity and retries failed tries.
Refused and unreachable pages are not billed ([docs](https://doublecrawl.com/docs/)).

```sh
pip install doublecrawl
export DOUBLECRAWL_API_KEY=ddr_...   # create a key at https://app.doublecrawl.com/keys
python3 -c 'from doublecrawl import DoubleCrawl; p = DoubleCrawl().fetch("https://example.com/"); print(p.status, p.outcome); print(p.text()[:200])'
```

Install commands for every SDK are under [Install](#install).

---

## What the SDKs do

- Fetch: `fetch` sends a URL to DoubleCrawl and returns the target's status, headers and body, plus the
  service's outcome. One option asks for an exit country; the service applies it when it can.
- Languages: Node, Python, Go, PHP, Ruby and Java have the same client, `Page`, error classes and Billing API.
- Retries: at most one retry, only when it is safe: a refused connection, a lost `GET` or `HEAD`, or when the
  service asks for it. Details in each guide.
- Dependencies: Node, Go and Ruby use their standard library only. Python uses httpx and pydantic, PHP uses
  Guzzle, Java uses OkHttp and Jackson.

## Contents

- [Install](#install)
- [Quickstart](#quickstart)
- [Fetch options](#fetch-options)
- [Pages and outcomes](#pages-and-outcomes)
- [Errors, retries and timeouts](#errors-retries-and-timeouts)
- [Sessions](#sessions)
- [Connections](#connections)
- [Billing API](#billing-api)
- [Support](#support)
- [Security](#security)
- [Contributing](#contributing)
- [License](#license)

## Install

| Language | Install | Needs | Package | Guide |
| --- | --- | --- | --- | --- |
| Node.js | `npm install @doublecrawl/sdk` | Node.js 18.14+ | [![npm](https://img.shields.io/npm/v/@doublecrawl/sdk?color=2f6feb)](https://www.npmjs.com/package/@doublecrawl/sdk) | [node](./node) |
| Python | `pip install doublecrawl` | Python 3.9+ | [![PyPI](https://img.shields.io/pypi/v/doublecrawl?color=2f6feb)](https://pypi.org/project/doublecrawl/) | [python](./python) |
| Go | `go get github.com/doubledata/doublecrawl-sdk/go` | Go 1.23+ | [![Go Reference](https://pkg.go.dev/badge/github.com/doubledata/doublecrawl-sdk/go.svg)](https://pkg.go.dev/github.com/doubledata/doublecrawl-sdk/go) | [go](./go) |
| PHP | `composer require doublecrawl/doublecrawl-sdk` | PHP 8.1+ | [![Packagist](https://img.shields.io/packagist/v/doublecrawl/doublecrawl-sdk?color=2f6feb)](https://packagist.org/packages/doublecrawl/doublecrawl-sdk) | [php](./php) |
| Ruby | `gem install doublecrawl` | Ruby 3.0+ | [![RubyGems](https://img.shields.io/gem/v/doublecrawl?color=2f6feb)](https://rubygems.org/gems/doublecrawl) | [ruby](./ruby) |
| Java | `com.doublecrawl:doublecrawl` (see [java](./java#install)) | Java 11+ | [![Maven Central](https://img.shields.io/maven-central/v/com.doublecrawl/doublecrawl?color=2f6feb)](https://central.sonatype.com/artifact/com.doublecrawl/doublecrawl) | [java](./java) |

0.x: the API may change between minor versions until 1.0.

## Quickstart

Create an API key in the [console](https://app.doublecrawl.com/keys) and export it as `DOUBLECRAWL_API_KEY`. It
fetches pages only; reading your balance needs a separate billing key (see [Billing API](#billing-api)).

```sh
export DOUBLECRAWL_API_KEY=ddr_...
```

Each sample fetches a page and stops with an error unless it arrived.

<details open>
<summary><b>Node.js</b></summary>

Save it as `quickstart.mjs`.

```js
import { DoubleCrawl } from '@doublecrawl/sdk';

const client = new DoubleCrawl();
const page = (await client.fetch('https://example.com/')).raiseForOutcome();
console.log(page.status, page.outcome, page.requestId);
console.log(page.text().slice(0, 200));
```

</details>

<details>
<summary><b>Python</b></summary>

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:
    page = client.fetch("https://example.com/").raise_for_outcome()
    print(page.status, page.outcome, page.request_id)
    print(page.text()[:200])
```

</details>

<details>
<summary><b>Go</b></summary>

```go
package main

import (
	"context"
	"fmt"
	"log"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

func main() {
	client, err := doublecrawl.New()
	if err != nil {
		log.Fatal(err)
	}
	page, err := client.Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		log.Fatal(err)
	}
	if err := page.CheckOutcome(); err != nil {
		log.Fatal(err)
	}
	fmt.Println(page.Status, page.Outcome, page.RequestID)
	text := page.Text()
	fmt.Println(text[:min(200, len(text))])
}
```

</details>

<details>
<summary><b>PHP</b></summary>

```php
<?php

require __DIR__ . '/vendor/autoload.php';

use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl();
$page = $client->fetch('https://example.com/')->raiseForOutcome();
echo $page->status, ' ', $page->outcome, ' ', $page->requestId, "\n";
echo substr($page->text(), 0, 200), "\n";
```

</details>

<details>
<summary><b>Ruby</b></summary>

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new
page = client.fetch("https://example.com/").raise_for_outcome
puts "#{page.status} #{page.outcome} #{page.request_id}"
puts page.text[0, 200]
```

</details>

<details>
<summary><b>Java</b></summary>

```java
import com.doublecrawl.DoubleCrawl;
import com.doublecrawl.Page;

public class Quickstart {
    public static void main(String[] args) {
        try (DoubleCrawl client = DoubleCrawl.fromEnv()) {
            Page page = client.fetch("https://example.com/").raiseForOutcome();
            System.out.println(page.status() + " " + page.outcomeValue() + " " + page.requestId());
            String text = page.text();
            System.out.println(text.substring(0, Math.min(200, text.length())));
        }
    }
}
```

</details>

## Fetch options

`fetch(url, ...)` takes the URL first, then these per-call options. The names are the same in every SDK except
where a column says otherwise.

| Option | Node, PHP | Python, Ruby | Go (`*FetchOptions`) | Java (`FetchRequest.builder(url)`) |
| --- | --- | --- | --- | --- |
| HTTP method | `method` | `method` | `Method` | `method(..)` |
| Headers, sent in the order given | `headers` | `headers` | `Header`, order in `HeaderOrder` | `header(name, value)`, in call order |
| Body | `body` | `body` | `Body` | `body(..)` |
| Exit country | `country` | `country` | `Country` | `country(..)` |
| Session | `sessionId` | `session_id` | `SessionID` | `sessionId(..)` |
| Return a redirect instead of following it | `redirect: 'manual'` | `redirect="manual"` (Ruby `redirect: "manual"`) | `Redirect: "manual"` | `redirect(Redirect.MANUAL)` |
| Your request id | `requestId` | `request_id` | `RequestID` | `requestId(..)` |
| Timeout of this call | `timeoutMs` (Node, ms), `timeout` (PHP, s) | `timeout` (s) | `Timeout` | `timeout(Duration)` |

Node's `fetch` returns a promise and also takes `signal`, an `AbortSignal`. Python has a blocking `DoubleCrawl`
and an asyncio `AsyncDoubleCrawl` with the same methods. Go's `Fetch` takes a `context.Context` first, and the
call ends when it is done. PHP, Ruby and Java calls block until they return.

## Pages and outcomes

`fetch` returns a page for every answer from the target, a 404 or a 500 included. The page carries the target's
`status`, headers and body, and the service's verdict, its `outcome`:

| Outcome | Meaning |
| --- | --- |
| `delivered` | You got the page |
| `absent` | The target says the page does not exist |
| another value, such as `refused` or `unreached` | The page did not arrive |

New values may appear, so treat any outcome other than `delivered` and `absent` as not delivered.

`raise_for_outcome()` (`raiseForOutcome()` in Node, PHP and Java, `CheckOutcome()` in Go) returns the page
when it was delivered and raises an absent or refused error otherwise; the error carries the page. The refused
error covers every outcome other than `delivered` and `absent`. When the service cannot reach the target at all,
`fetch` raises the target-unreached error (`502 target_unreached`) instead of returning a page. A page also has
its `request_id`, to look the call up in the console; a retried call's id ends in `.r1`.

## Errors, retries and timeouts

Every SDK raises one error class per failure (`AuthenticationError`, `InsufficientCreditsError`,
`RateLimitError`, …) under one base class, checks arguments before sending so a bad URL is never sent, retries
at most once by default, and gives `fetch` a 95-second timeout that cannot go below 90 seconds. Each guide has
the full table in its language's spelling: [Node](./node#errors) · [Python](./python#errors) · [Go](./go#errors) ·
[PHP](./php#errors) · [Ruby](./ruby#errors) · [Java](./java#errors).

A `429 target_rate_limited` means the target's domain is paced: government sites get at most 2 requests per
second per domain across all DoubleCrawl users, and no slot came free in time. It raises the rate-limit error, the
same class as `429 concurrency_limit_reached`, and is not billed. Wait the `Retry-After` it carries (1 second) and
send it again; `fetch` does not retry it on its own.

Older routers refused those domains with `403 target_blocked` instead; the SDKs still handle it. It
raises the target-blocked error, a subclass of the permission-denied error, and is never retried. A domain on the
list is refused before any fetch and not billed. A URL that redirected to a restricted domain (a link shortener too), or
a page that declares itself on one, was already fetched: that fetch is billed, but its content is withheld.

With the default 95-second timeout, a retry fits only when the first attempt failed within about 4 seconds;
a later failure is returned as an error. A `GET` or `HEAD` whose answer was lost may still have reached the
target. To turn retries off, set the maximum to 0: `maxRetries: 0` (Node, PHP), `max_retries=0`
(Python), `max_retries: 0` (Ruby), `WithMaxRetries(0)` (Go) or `maxRetries(0)` (Java).

Why 90 seconds: the service may work on a request for up to 85 seconds, and a client that hangs up earlier gets
no page while the request is still charged. To stop waiting sooner, use Node's `signal`, Go's `ctx`, or Python's
`asyncio.wait_for` with `AsyncDoubleCrawl`; PHP, Ruby, Java and Python's blocking client cannot cancel a call.

## Sessions

Calls with the same `session_id` leave from the same exit address with the same browser identity, for flows such as
pagination or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one. DoubleCrawl does not store cookies; send them in the headers of each
call. A page's session state is `new`, `continued` or `rotated` (a new exit address); a session expires after 60
to 900 seconds idle, or 60 minutes after it began.

## Connections

`fetch` spreads calls over several API servers behind `api.doublecrawl.com` and skips one that does not answer. A
server that refuses the connection is skipped at once. One that does not connect within 5 seconds is skipped by
later calls; the same call moves on to another server only when its timeout is at least 100 seconds, because a
call needs 90 seconds left to start an attempt (at the default 95 seconds it ends with the unavailable error).
Create one client and reuse it: it remembers which servers answer and reuses its connections. An empty `nodes`
list (`WithNodes()` in Go, `nodes(List.of())` in Java) sends every call by hostname, for proxies or custom TLS
setups. When no server can be reached, `fetch` raises the unavailable error (`APIUnavailableError`,
`ApiUnavailableException` in PHP and Java, `KindUnavailable` in Go); its cause is the last connection error.
Details: [Node](./node#connections) · [Python](./python#connections) · [Go](./go#connections) ·
[PHP](./php#connections) · [Ruby](./ruby#connections) · [Java](./java#connections).

## Billing API

The SDKs use two keys, both created on the [console's Keys page](https://app.doublecrawl.com/keys). The API
key cannot read your balance or usage: the Billing API needs a separate billing key.

| Key | Environment variable | For |
| --- | --- | --- |
| API key (`ddr_…`) | `DOUBLECRAWL_API_KEY` | `fetch` |
| Billing API key (`dcb_…`) | `DOUBLECRAWL_BILLING_KEY` | `billing.*` |

A client needs only the key of what it calls: a fetch-only program needs no billing key.

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:
    print(client.billing.balance().total, "credits left")
```

The Billing API has `balance`, `usage`, `invoices`, `keys` and `agents`; see your language's guide. `usage`
covers the last 30 days, today included, unless you pass a period; its end date is exclusive. Credits are whole
numbers.

## Support

- [Docs](https://doublecrawl.com/docs/)
- [Console](https://app.doublecrawl.com)
- [Issues](https://github.com/doubledata/doublecrawl-sdk/issues)

## Security

Report a vulnerability privately, as described in [SECURITY.md](./SECURITY.md).

## Contributing

See [CONTRIBUTING.md](./CONTRIBUTING.md).

## License

[MIT](./LICENSE)
