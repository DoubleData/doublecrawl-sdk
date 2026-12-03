"""Live checks of the Python SDK against the production API, each run with `DoubleCrawl` and
`AsyncDoubleCrawl`. Reads DOUBLECRAWL_API_KEY and DOUBLECRAWL_BILLING_KEY."""

import asyncio
import inspect
import secrets
import socket
import sys

from doublecrawl import (
    AbsentError,
    AsyncDoubleCrawl,
    AuthenticationError,
    DoubleCrawl,
    ValidationError,
)


async def done(value):
    """The result of a sync call, or of an async call once awaited."""
    return await value if inspect.isawaitable(value) else value


def check(condition, why):
    if not condition:
        raise AssertionError(why)


async def raises(call, error_class):
    try:
        await done(call())
    except error_class as err:
        return err
    except Exception as err:
        raise AssertionError(f"expected {error_class.__name__}, got {err!r}") from err
    raise AssertionError(f"expected {error_class.__name__}, got no error")


async def fetch_example(client):
    page = await done(client.fetch("https://example.com/"))
    check(page.outcome == "delivered", f"outcome {page.outcome}")
    check(page.status == 200, f"status {page.status}")
    check("Example Domain" in page.text(), 'body has no "Example Domain"')
    check(page.request_id, "no request id")


async def post_to_httpbin(client):
    page = await done(
        client.fetch(
            "https://httpbin.org/anything",
            method="POST",
            headers={"X-Sdk-Check": "yes", "Content-Type": "text/plain"},
            body="hello sdk",
        )
    )
    check(page.outcome == "delivered", f"outcome {page.outcome}")
    echo = page.json()
    check(echo["method"] == "POST", f"method {echo['method']}")
    check(echo["data"] == "hello sdk", f"data {echo['data']!r}")
    check(echo["headers"].get("X-Sdk-Check") == "yes", f"headers {echo['headers']}")


async def missing_page_is_absent(client):
    page = await done(client.fetch("https://example.com/doublecrawl-sdk-missing"))
    check(page.status == 404, f"status {page.status}")
    check(page.outcome == "absent", f"outcome {page.outcome}")
    await raises(page.raise_for_outcome, AbsentError)


async def session_is_kept(client):
    sid = f"sdk-verify-python-{secrets.token_hex(4)}"
    first = await done(client.fetch("https://example.com/", session_id=sid))
    second = await done(client.fetch("https://example.com/", session_id=sid))
    ids = (first.session_id, second.session_id)
    check(ids == (sid, sid), f"session ids {ids}")
    check(first.session_state == "new", f"first session state {first.session_state}")
    check(second.session_state == "continued", f"second session state {second.session_state}")


async def country_is_accepted(client):
    page = await done(client.fetch("https://example.com/", country="DE"))
    check(page.outcome == "delivered", f"outcome {page.outcome}")


async def unreachable_node_is_passed_over(client):
    for session_id in (None, f"py-nodes-{secrets.token_hex(4)}"):
        page = await done(client.fetch("https://example.com/", session_id=session_id))
        check(page.outcome == "delivered", f"outcome {page.outcome}")


async def local_validation(client):
    await raises(lambda: client.fetch("ftp://example.com/"), ValidationError)
    await raises(lambda: client.fetch("https://example.com/", timeout=10), ValidationError)


async def invalid_api_key(client):
    err = await raises(lambda: client.fetch("https://example.com/"), AuthenticationError)
    check(err.request_id, "no request id")


async def billing(client):
    balance = await done(client.billing.balance())
    check(balance.total >= 0, f"total {balance.total}")
    over = [lot.id for lot in balance.lots if lot.remaining > lot.amount]
    check(not over, f"lots with more remaining than their amount: {over}")
    await done(client.billing.usage())
    by_day = await done(client.billing.usage(by_day=True))
    check(by_day.by == "day", f"by {by_day.by}")
    await done(client.billing.invoices())
    keys = await done(client.billing.keys())
    check(len(keys) >= 1, "no keys")
    await done(client.billing.agents())


async def invalid_billing_key(client):
    await raises(client.billing.balance, AuthenticationError)


CHECKS = [
    ("fetch example.com", fetch_example, {}),
    ("post to httpbin", post_to_httpbin, {}),
    ("missing page is absent", missing_page_is_absent, {}),
    ("session is kept", session_is_kept, {}),
    ("country is accepted", country_is_accepted, {}),
    # 192.0.2.1 is a documentation address that never answers; 100 s leaves room to move on
    # after its 5 s.
    (
        "connections: an unreachable API server is passed over",
        unreachable_node_is_passed_over,
        {
            "nodes": ["192.0.2.1", *socket.gethostbyname_ex("api.doublecrawl.com")[2]],
            "timeout": 100,
        },
    ),
    ("connections: by hostname", fetch_example, {"nodes": []}),
    ("local validation", local_validation, {}),
    ("invalid api key", invalid_api_key, {"api_key": "ddr_invalid"}),
    ("billing", billing, {}),
    ("invalid billing key", invalid_billing_key, {"billing_key": "dcb_invalid"}),
]


async def run(check_fn, options):
    with DoubleCrawl(**options) as client:
        await on(client, check_fn)
    async with AsyncDoubleCrawl(**options) as client:
        await on(client, check_fn)


async def on(client, check_fn):
    try:
        await check_fn(client)
    except Exception as err:
        raise AssertionError(f"{type(client).__name__}: {err}") from err


def main():
    for n, (name, check_fn, options) in enumerate(CHECKS, 1):
        try:
            asyncio.run(run(check_fn, options))
        except Exception as err:
            print(f"FAIL {n} {name}: {err}", flush=True)
            sys.exit(1)
        print(f"ok {n} {name}", flush=True)


if __name__ == "__main__":
    main()
