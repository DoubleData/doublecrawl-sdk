<div align="center">

# DoubleCrawl SDKs

[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](./LICENSE)
[![CI](https://github.com/doubledata/doublecrawl-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/doubledata/doublecrawl-sdk/actions/workflows/ci.yml)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [CLI](https://github.com/doubledata/doublecrawl-cli)

</div>

DoubleCrawl fetches web pages for you through one API call. These are its official SDKs: give one a URL, get back
the page's status, headers and body, and the service's outcome.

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
  Every SDK replays one shared set of recorded answers in its tests.
- Retries: by default one retry, for a refused connection, for a `502 target_unreached` the service marks for an
  immediate retry, and for a `GET` or `HEAD` whose answer was lost or that met a server error. A retry needs 90
  seconds of the call's timeout left, so with the default 95 seconds only a failure in about the first 4 seconds
  is retried. Other failures are returned with the service's advice on when to ask again. Set the maximum to 0 to
  turn retries off.
- Dependencies: Node, Go and Ruby use their standard library only. Python uses httpx and pydantic, PHP uses
  Guzzle, Java uses OkHttp and Jackson.

## Contents

- [Install](#install)
- [Quickstart](#quickstart)
- [Pages and outcomes](#pages-and-outcomes)
- [Errors, retries and timeouts](#errors-retries-and-timeouts)
- [Sessions](#sessions)
- [Router nodes](#router-nodes)
- [Billing API](#billing-api)
- [Support](#support)
- [Security](#security)
- [Contributing](#contributing)
- [License](#license)

## Install

| Language | Install | Needs | Package | Guide |
| --- | --- | --- | --- | --- |
| Node.js | `npm install doublecrawl` | Node.js 18.14+ | [![npm](https://img.shields.io/npm/v/doublecrawl?color=2f6feb)](https://www.npmjs.com/package/doublecrawl) | [node](./node) |
| Python | `pip install doublecrawl` | Python 3.9+ | [![PyPI](https://img.shields.io/pypi/v/doublecrawl?color=2f6feb)](https://pypi.org/project/doublecrawl/) | [python](./python) |
| Go | `go get github.com/doubledata/doublecrawl-sdk/go` | Go 1.23+ | [![Go Reference](https://pkg.go.dev/badge/github.com/doubledata/doublecrawl-sdk/go.svg)](https://pkg.go.dev/github.com/doubledata/doublecrawl-sdk/go) | [go](./go) |
| PHP | `composer require doublecrawl/doublecrawl-sdk` | PHP 8.1+ | [![Packagist](https://img.shields.io/packagist/v/doublecrawl/doublecrawl-sdk?color=2f6feb)](https://packagist.org/packages/doublecrawl/doublecrawl-sdk) | [php](./php) |
| Ruby | `gem install doublecrawl` | Ruby 3.0+ | [![RubyGems](https://img.shields.io/gem/v/doublecrawl?color=2f6feb)](https://rubygems.org/gems/doublecrawl) | [ruby](./ruby) |
| Java | `com.doublecrawl:doublecrawl` (see [java](./java#install)) | Java 11+ | [![Maven Central](https://img.shields.io/maven-central/v/com.doublecrawl/doublecrawl?color=2f6feb)](https://central.sonatype.com/artifact/com.doublecrawl/doublecrawl) | [java](./java) |

## Quickstart

Create an API key in the [console](https://app.doublecrawl.com/keys) and export it as `DOUBLECRAWL_API_KEY`:

```sh
export DOUBLECRAWL_API_KEY=ddr_...
```

Each sample fetches a page and stops with an error unless it arrived.

<details open>
<summary><b>Node.js</b></summary>

Save it as `quickstart.mjs`.

```js
import { DoubleCrawl } from 'doublecrawl';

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
when it was delivered and raises an absent or refused error otherwise; the error carries the page. A page also
has its `request_id`, to look the call up in the console.

## Errors, retries and timeouts

Every SDK raises one error class per failure (`AuthenticationError`, `InsufficientCreditsError`,
`RateLimitError`, …) under one base class, checks arguments before sending so a bad URL is never sent, retries
at most once by default, and gives `fetch` a 95-second timeout that cannot go below 90 seconds. Each guide has
the full table in its language's spelling: [Node](./node#errors) · [Python](./python#errors) · [Go](./go#errors) ·
[PHP](./php#errors) · [Ruby](./ruby#errors) · [Java](./java#errors).

With the default 95-second timeout, a retry fits only when the first attempt failed within about 4 seconds;
a later failure is returned as an error. A `GET` or `HEAD` whose answer was lost may still have reached the
target. To turn retries off, set the maximum to 0: `maxRetries: 0` (Node, PHP), `max_retries=0`
(Python), `max_retries: 0` (Ruby), `WithMaxRetries(0)` (Go) or `maxRetries(0)` (Java).

## Sessions

Calls with the same `session_id` leave from the same exit address with the same fingerprint, for flows such as a
login or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one. DoubleCrawl does not store cookies; send them in the headers of each
call. A page's session state is `new`, `continued` or `rotated` (a new exit address); a session expires after 60
to 900 seconds idle, or 60 minutes after it began.

## Router nodes

The fetch API runs on several router nodes behind `api.doublecrawl.com`. `fetch` connects to them by address
itself (PHP only through curl, with `ext-curl`). The first call reads the hostname's IPv4 addresses; after that
the SDK asks a node for the current list every 30 seconds, every 5 seconds while a node is left out or a call
waits. In Node, Python, Go, Ruby and Java a call starts the refresh and does not wait for it; in PHP a call
makes the request before it sends, for at most 2 seconds and only while it has 92 seconds of its timeout left.
Calls with the same session id go to the same node while it is usable; a move to another node is not an error.

A node whose connection is refused, not made within 5 seconds, or fails the TLS handshake is left out for 5
seconds, then 10, 20 and 60, and the call moves on to the next node. In Node, Go, PHP and Java the 5
seconds include the TLS handshake; in Python and Ruby the handshake has another 5 seconds. A call is not moved
once its request was sent, because the node may have acted on it; the retry rules apply instead. A move needs
90 seconds of the call's timeout left, so with the default 95 seconds a connect that took the full 5 seconds
ends the call with the unavailable error below; a 100-second timeout leaves room to move on. With no usable
node a call waits at most 10 seconds (about 5 with the default timeout), then fails with that error, whose
cause is the last node's error. The certificate is always checked against the base URL's host.

Routing applies when the base URL is `https` with a hostname (not an IP address or `localhost`) and no proxy
applies; each guide lists the other cases that go by hostname. Billing calls always go by hostname. The node
list and its health belong to one client, so create one client and reuse it.

| Language | `nodes` option | Unavailable error (a connection error) |
| --- | --- | --- |
| Node.js | `{ nodes: [...] }` | `APIUnavailableError` |
| Python | `nodes=[...]` | `APIUnavailableError` |
| Go | `WithNodes(ips...)` | `KindUnavailable` (`ErrUnavailable`) |
| PHP | `nodes: [...]` | `ApiUnavailableException` |
| Ruby | `nodes: [...]` | `APIUnavailableError` |
| Java | `.nodes(List<String>)` | `ApiUnavailableException` |

A list of IPv4 addresses uses only those nodes, never refreshed, also with an `http://` base URL; an empty list
sends by hostname. A proxy wins over `nodes`. Details: [Node](./node#router-nodes) ·
[Python](./python#router-nodes) · [Go](./go#router-nodes) · [PHP](./php#router-nodes) ·
[Ruby](./ruby#router-nodes) · [Java](./java#router-nodes).

## Billing API

The SDKs use two keys, both created in the [console](https://app.doublecrawl.com):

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

0.x: the API may change between minor versions until 1.0.

## Security

Report a vulnerability privately, as described in [SECURITY.md](./SECURITY.md).

## Contributing

See [CONTRIBUTING.md](./CONTRIBUTING.md).

## License

[MIT](./LICENSE)
