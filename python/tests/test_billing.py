from __future__ import annotations

import gzip
import json
import socket
import threading
import time
from collections.abc import Iterator
from contextlib import contextmanager
from datetime import date, datetime, timedelta, timezone
from typing import Callable

import pytest

import doublecrawl
from doublecrawl import APIConnectionError, APITimeoutError, ConfigurationError

from .conftest import BILLING_KEY, Call, Clock, Recorder, answer, needs_contract, recorded

needs_contract()

UTC = timezone.utc


def test_billing_balance(call: Call) -> None:
    recorder = Recorder(recorded("balance"))
    balance = call(recorder, lambda c: c.billing.balance())
    got = recorder.requests[0]
    assert (got.method, str(got.url)) == ("GET", "https://app.doublecrawl.com/api/v1/balance")
    assert got.headers["Authorization"] == f"Bearer {BILLING_KEY}"
    assert got.headers["User-Agent"] == f"doublecrawl-sdk-python/{doublecrawl.__version__}"
    assert isinstance(balance, doublecrawl.Balance)
    assert balance.total == 600
    first, second = balance.lots
    assert (first.id, first.source, first.amount, first.remaining) == (
        "139672ad-e90f-4a9c-8db4-af3a4fbc4287",
        "bonus_2fa",
        100,
        100,
    )
    assert first.expires_at == datetime(2027, 2, 8, 15, 47, 44, 669000, tzinfo=UTC)
    assert first.created_at == datetime(2026, 11, 10, 15, 47, 44, 669000, tzinfo=UTC)
    assert second.expires_at is None


def test_billing_usage(call: Call) -> None:
    usage = call(Recorder(recorded("usage")), lambda c: c.billing.usage())
    assert isinstance(usage, doublecrawl.Usage)
    assert (usage.from_date, usage.to_date, usage.by) == (
        date(2026, 11, 3),
        date(2026, 12, 3),
        "key",
    )
    key, agent = usage.items
    assert (key.key_id, key.agent_id, key.name, key.day) == ("261b9833168d2c13", None, "test", None)
    assert (key.requests, key.credits) == (42, 42)
    assert (agent.key_id, agent.agent_id, agent.credits) == (None, "a7c41e0b92d35f68", 9)
    assert (usage.totals.requests, usage.totals.credits) == (49, 51)


def test_billing_usage_by_day(call: Call) -> None:
    usage = call(Recorder(recorded("usage-by-day")), lambda c: c.billing.usage(by_day=True))
    assert usage.by == "day"
    assert [item.day for item in usage.items] == [date(2026, 11, 30), date(2026, 12, 1)]
    assert usage.totals.credits == 9007199254740993


def test_billing_invoices_pagination(call: Call) -> None:
    recorder = Recorder(recorded("invoices"), recorded("invoices-page2"))
    first = call(recorder, lambda c: c.billing.invoices())
    assert isinstance(first, doublecrawl.InvoicePage)
    assert first.next_cursor == "in_2NfQxL8"
    paid, void = first.items
    assert (paid.id, paid.number, paid.amount_cents, paid.status) == (
        "in_1QaB2cD3eF4gH5iJ",
        "DC-0002",
        4900,
        "paid",
    )
    assert paid.date == datetime(2026, 11, 15, 10, 2, 11, tzinfo=UTC)
    assert paid.pdf_url == "https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ.pdf"
    assert (void.number, void.description, void.pdf_url, void.hosted_url) == (None,) * 4

    second = call(recorder, lambda c: c.billing.invoices(cursor=first.next_cursor))
    assert [i.id for i in second.items] == ["in_1OkL5mN6oP7qR8sT"]
    assert second.next_cursor is None
    assert "cursor" not in recorder.requests[0].url.params
    assert recorder.requests[1].url.params["cursor"] == "in_2NfQxL8"


def test_billing_keys(call: Call) -> None:
    recorder = Recorder(recorded("keys"))
    keys = call(recorder, lambda c: c.billing.keys())
    assert str(recorder.requests[0].url) == "https://app.doublecrawl.com/api/v1/keys"
    assert all(isinstance(k, doublecrawl.Key) for k in keys)
    active, revoked = keys
    assert (active.id, active.name, active.owner, active.status) == (
        "261b9833168d2c13",
        "test",
        "dev@example.com",
        "active",
    )
    assert active.created_at == datetime(2026, 11, 10, 16, 2, 31, 118000, tzinfo=UTC)
    assert active.last_used_at == datetime(2026, 12, 1, 9, 14, 5, 402000, tzinfo=UTC)
    assert (revoked.status, revoked.last_used_at) == ("revoked", None)


def test_billing_agents(call: Call) -> None:
    recorder = Recorder(recorded("agents"))
    agents = call(recorder, lambda c: c.billing.agents())
    assert str(recorder.requests[0].url) == "https://app.doublecrawl.com/api/v1/agents"
    assert all(isinstance(a, doublecrawl.Agent) for a in agents)
    claude, codex = agents
    assert (claude.name, claude.client, claude.owner, claude.status) == (
        "Claude Code",
        "claude-code",
        "dev@example.com",
        "active",
    )
    assert claude.created_at == datetime(2026, 11, 12, 11, 20, tzinfo=UTC)
    assert (codex.owner, codex.status, codex.last_used_at) == (None, "revoked", None)


@pytest.mark.parametrize(
    ("name", "cls", "code", "message", "attempts"),
    [
        (
            "problem-401",
            doublecrawl.AuthenticationError,
            "invalid_billing_key",
            "Invalid Billing API key: Send Authorization: Bearer dcb_… with an active Billing"
            " API key.",
            1,
        ),
        (
            "problem-403",
            doublecrawl.PermissionDeniedError,
            "insufficient_scope",
            "Missing scope: The Billing API key lacks the billing:read scope.",
            1,
        ),
        (
            "problem-429",
            doublecrawl.RateLimitError,
            "rate_limited",
            "Too many requests: At most 60 requests a minute per key.",
            2,
        ),
    ],
)
def test_billing_problem_maps_to_errors(
    name: str,
    cls: type[doublecrawl.APIError],
    code: str,
    message: str,
    attempts: int,
    call: Call,
    clock: Clock,
) -> None:
    recorder = Recorder(recorded(name))
    with pytest.raises(cls) as err:
        call(recorder, lambda c: c.billing.balance())
    assert type(err.value) is cls
    assert (err.value.code, err.value.message, err.value.request_id) == (code, message, None)
    assert len(recorder.requests) == attempts
    assert err.value.retry_after_ms == (1000 if name == "problem-429" else None)
    assert BILLING_KEY not in str(err.value)


def test_billing_problem_without_detail(call: Call) -> None:
    body = b'{"type": "about:blank", "status": 404, "code": "not_found", "title": "Not found"}'
    with pytest.raises(doublecrawl.BadRequestError) as err:
        call(Recorder(answer(404, [], body)), lambda c: c.billing.keys())
    assert err.value.message == "Not found"


def test_billing_unexpected_answer(call: Call) -> None:
    with pytest.raises(APIConnectionError) as err:
        call(Recorder(answer(200, [], b"<html>")), lambda c: c.billing.balance())
    assert err.value.status == 200
    assert "cannot read" in str(err.value)


def test_billing_problem_without_json_names_status(call: Call) -> None:
    with pytest.raises(doublecrawl.ServerError) as err:
        call(Recorder(answer(502, [], b"<html>")), lambda c: c.billing.keys())
    assert str(err.value) == "Bad Gateway (status 502, code unknown)"


def test_billing_gzip_answer_decoded(call: Call) -> None:
    body = gzip.compress(json.dumps({"items": []}).encode())
    recorder = Recorder(answer(200, [("Content-Encoding", "gzip")], body))
    assert call(recorder, lambda c: c.billing.keys()) == []
    assert recorder.requests[0].headers["Accept-Encoding"] == "identity"


def test_usage_arguments_keyword_only() -> None:
    with pytest.raises(TypeError):
        doublecrawl.DoubleCrawl().billing.usage(None, None, True)  # type: ignore[call-arg]


def test_billing_retry_after_honoured(call: Call, clock: Clock) -> None:
    recorder = Recorder(recorded("problem-429"), recorded("balance"))
    balance = call(recorder, lambda c: c.billing.balance())
    assert balance.total == 600
    assert len(recorder.requests) == 2
    assert clock.sleeps == [1.0]


def test_billing_retry_after_seconds_used(call: Call, clock: Clock) -> None:
    recorder = Recorder(answer(429, [("Retry-After", "3")], b"{}"), recorded("balance"))
    call(recorder, lambda c: c.billing.balance())
    assert len(recorder.requests) == 2
    assert clock.sleeps == [3.0]


def test_billing_retry_wait_capped(call: Call, clock: Clock) -> None:
    recorder = Recorder(answer(429, [("Retry-After", "120")], b"{}"), recorded("balance"))
    call(recorder, lambda c: c.billing.balance(), {"billing_timeout": 300})
    assert clock.sleeps == [30.0]


def test_billing_no_retry_past_deadline(call: Call, clock: Clock) -> None:
    recorder = Recorder(recorded("problem-429"), recorded("balance"))
    with pytest.raises(doublecrawl.RateLimitError) as err:
        call(recorder, lambda c: c.billing.balance(), {"billing_timeout": 1.5})
    assert err.value.retry_after_ms == 1000
    assert len(recorder.requests) == 1
    assert clock.sleeps == []


def test_billing_retry_backs_off_without_retry_after(call: Call, clock: Clock) -> None:
    recorder = Recorder(answer(503, [], b"{}"))
    with pytest.raises(doublecrawl.ServerError):
        call(recorder, lambda c: c.billing.agents(), {"max_retries": 2})
    assert len(recorder.requests) == 3
    assert clock.sleeps == [1.0, 2.0]


@pytest.mark.parametrize("value", ["-1", "1.5", "+2", "99999999999999999999"])
def test_billing_bad_retry_after_is_absent(value: str, call: Call, clock: Clock) -> None:
    recorder = Recorder(answer(429, [("Retry-After", value)], b"{}"))
    with pytest.raises(doublecrawl.RateLimitError) as err:
        call(recorder, lambda c: c.billing.agents(), {"max_retries": 2})
    assert err.value.retry_after_ms is None
    assert clock.sleeps == [1.0, 2.0]


def test_billing_key_with_control_character(call: Call) -> None:
    key = "dcb_bad\x01key"
    with pytest.raises(ConfigurationError) as err:
        call(Recorder(), lambda c: c.billing.keys(), {"billing_key": key})
    assert "control character" in str(err.value)
    assert key not in str(err.value) and "dcb_bad" not in str(err.value)


def test_billing_missing_key_configuration_error(
    call: Call, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv("DOUBLECRAWL_BILLING_KEY", raising=False)
    recorder = Recorder()
    with pytest.raises(ConfigurationError) as err:
        call(recorder, lambda c: c.billing.balance(), {"billing_key": None})
    assert "DOUBLECRAWL_BILLING_KEY" in str(err.value)
    assert recorder.requests == []


def test_billing_env_key_used(call: Call, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("DOUBLECRAWL_BILLING_KEY", "dcb_from_env")
    recorder = Recorder(recorded("keys"))
    call(recorder, lambda c: c.billing.keys(), {"billing_key": None})
    assert recorder.requests[0].headers["Authorization"] == "Bearer dcb_from_env"


def test_usage_query_params(call: Call) -> None:
    recorder = Recorder(recorded("usage"))
    call(
        recorder,
        lambda c: c.billing.usage(from_date=date(2026, 11, 1), to_date=datetime(2026, 12, 1, 8)),
    )
    call(recorder, lambda c: c.billing.usage(by_day=True))
    call(recorder, lambda c: c.billing.usage())
    warsaw = timezone(timedelta(hours=1))
    call(
        recorder,
        lambda c: c.billing.usage(
            from_date=datetime(2026, 11, 1, 0, 30, tzinfo=warsaw),
            to_date=datetime(2026, 12, 1, 23, 30, tzinfo=timezone(timedelta(hours=-1))),
        ),
    )
    params = [dict(r.url.params) for r in recorder.requests]
    assert params == [
        {"from": "2026-11-01", "to": "2026-12-01"},
        {"by": "day"},
        {},
        {"from": "2026-10-31", "to": "2026-12-02"},
    ]


def test_fetch_timeout_leaves_billing_timeout(call: Call, clock: Clock) -> None:
    recorder = Recorder(recorded("keys"))
    call(recorder, lambda c: c.billing.keys(), {"timeout": 180})
    assert recorder.requests[0].extensions["timeout"] == dict.fromkeys(
        ("connect", "read", "write", "pool"), 30
    )


def test_timeout_raises_api_timeout_error(call: Call) -> None:
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen()
        url = f"http://127.0.0.1:{server.getsockname()[1]}"
        start = time.monotonic()
        with pytest.raises(APITimeoutError):
            call(
                None,
                lambda c: c.billing.balance(),
                {"billing_base_url": url, "billing_timeout": 0.5},
            )
    assert time.monotonic() - start < 3


Script = Callable[[socket.socket, threading.Event], None]


def dribble(conn: socket.socket, stop: threading.Event) -> None:
    """Answers 200 but sends the body one byte every 0.1 s for 3 s, so no single read waits
    long."""
    conn.sendall(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
    for _ in range(30):
        if stop.wait(0.1):
            return
        conn.sendall(b"1\r\n \r\n")


def stall_body(conn: socket.socket, stop: threading.Event) -> None:
    """Sends the headers after 0.5 s, then never the body they promise."""
    if not stop.wait(0.5):
        conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n")
        stop.wait(3)


@contextmanager
def serving(script: Script) -> Iterator[str]:
    """Runs `script` on the first connection to a localhost server; yields its URL."""
    stop = threading.Event()
    server = socket.socket()
    server.bind(("127.0.0.1", 0))
    server.listen()
    server.settimeout(5)

    def serve() -> None:
        try:
            conn, _ = server.accept()
            with conn:
                conn.recv(65536)
                script(conn, stop)
        except OSError:
            pass

    thread = threading.Thread(target=serve, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.getsockname()[1]}"
    finally:
        stop.set()
        thread.join()
        server.close()


@pytest.mark.parametrize("script", [dribble, stall_body], ids=["dribbled body", "stalled body"])
def test_timeout_is_whole_call_deadline(script: Script, call: Call) -> None:
    with serving(script) as url:
        start = time.monotonic()
        with pytest.raises(APITimeoutError):
            call(
                None,
                lambda c: c.billing.balance(),
                {"billing_base_url": url, "billing_timeout": 1.0},
            )
        assert time.monotonic() - start < 1.4
