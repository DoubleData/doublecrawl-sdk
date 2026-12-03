from __future__ import annotations

import base64
from typing import Any

import httpx
import pytest

from doublecrawl import APIConnectionError, APIError, Page, ServerError

from .conftest import (
    FIXTURES,
    Call,
    Clock,
    Fetch,
    Recorder,
    answer,
    closed_port_url,
    needs_contract,
    router,
    target,
)


def fixture_answer(case: dict[str, Any]) -> httpx.Response:
    res = case["response"]
    return answer(
        res["status"], [tuple(h) for h in res["headers"]], base64.b64decode(res["bodyBase64"])
    )


needs_contract()
LATER = [c for c in FIXTURES["cases"] if c["name"].startswith("later:")]
NOW = next(c for c in FIXTURES["cases"] if c["name"].startswith("now:"))


def test_retry_internal_error_get_once(fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(router(500, "internal_error"), target(b"ok"))
    page = fetch(recorder, request_id="abc")
    assert page.text() == "ok"
    assert [r.headers["X-DD-Request-Id"] for r in recorder.requests] == ["abc", "abc.r1"]
    assert recorder.requests[0].content == recorder.requests[1].content
    assert len(clock.sleeps) == 1
    assert 0.8 <= clock.sleeps[0] <= 1.2


@pytest.mark.parametrize("code", ["unknown", "something_new"])
def test_retry_any_service_500_get(code: str, fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(router(500, code), target(b"ok"))
    assert fetch(recorder).text() == "ok"
    assert len(recorder.requests) == 2


def test_retry_id_cut_to_128(fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(router(500, "internal_error"), target(b"ok"))
    fetch(recorder, request_id="a" * 128)
    second = recorder.requests[1].headers["X-DD-Request-Id"]
    assert second == "a" * 125 + ".r1"


def test_no_retry_internal_error_post(fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(router(500, "internal_error"), target(b"ok"))
    with pytest.raises(ServerError):
        fetch(recorder, method="POST")
    assert len(recorder.requests) == 1


def test_retry_target_unreached_now(fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(fixture_answer(NOW), target(b"ok"))
    page = fetch(recorder, method="POST", body="x")
    assert page.text() == "ok"
    assert len(recorder.requests) == 2


def test_no_retry_target_unreached_after_zero_retry_after(fetch: Fetch, clock: Clock) -> None:
    response = answer(
        502,
        [("X-DD-Answered-By", "double-router"), ("Retry-After", "0")],
        b'{"code": "target_unreached", "error": "unreached"}',
    )
    recorder = Recorder(response, target(b"ok"))
    with pytest.raises(APIError) as err:
        fetch(recorder)
    assert err.value.retry_after_ms == 0
    assert len(recorder.requests) == 1


@pytest.mark.parametrize("case", LATER, ids=[c["name"] for c in LATER])
def test_no_retry_later_cases(case: dict[str, Any], fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(fixture_answer(case), target(b"ok"))
    try:
        result: Page | APIError = fetch(recorder)
    except APIError as err:
        result = err
    assert len(recorder.requests) == 1
    assert result.retry_after_ms == case["expect"]["retryAfterMs"]


@pytest.mark.parametrize(
    ("method", "attempts"), [("GET", 2), ("HEAD", 2), ("POST", 1), ("DELETE", 1)]
)
@pytest.mark.parametrize(
    "failure",
    [
        answer(502, [], b"bad gateway"),
        httpx.ReadError("connection reset"),
        httpx.RemoteProtocolError("server disconnected without sending a response"),
        httpx.WriteError("broken pipe"),
    ],
    ids=["unanswered 5xx", "reset", "no answer", "write failed"],
)
def test_retry_unanswered_get_and_head_only(
    method: str, attempts: int, failure: Any, fetch: Fetch, clock: Clock
) -> None:
    recorder = Recorder(failure, target(b"ok"))
    if attempts == 2:
        assert fetch(recorder, method=method).text() == "ok"
    else:
        with pytest.raises(APIConnectionError):
            fetch(recorder, method=method)
    assert len(recorder.requests) == attempts


@pytest.mark.parametrize(
    "failure",
    [answer(499, [], b""), httpx.ReadTimeout("slow")],
    ids=["unanswered 4xx", "timeout"],
)
def test_no_retry_unanswered_4xx_or_timeout(failure: Any, fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(failure, target(b"ok"))
    with pytest.raises(APIConnectionError):
        fetch(recorder)
    assert len(recorder.requests) == 1


@pytest.mark.parametrize("max_retries", [0, 1, 2])
def test_retry_connection_refused(max_retries: int, call: Call, clock: Clock) -> None:
    sent: list[httpx.Request] = []
    with pytest.raises(APIConnectionError) as err:
        call(
            None,
            lambda c: c.fetch("https://example.com/", method="POST"),
            {"base_url": closed_port_url(), "max_retries": max_retries},
            sent.append,
        )
    assert type(err.value) is APIConnectionError
    assert len(sent) == max_retries + 1


@pytest.mark.parametrize(("elapsed", "attempts"), [(6, 1), (3, 2)])
def test_no_retry_when_under_floor(
    elapsed: float, attempts: int, fetch: Fetch, clock: Clock
) -> None:
    recorder = Recorder(router(500, "internal_error"))

    def slow(request: httpx.Request) -> httpx.Response:
        clock.now += elapsed
        return recorder(request)

    with pytest.raises(ServerError):
        fetch(slow, timeout=95)
    assert len(recorder.requests) == attempts


def test_deadline_spans_retries(fetch: Fetch, clock: Clock) -> None:
    recorder = Recorder(router(500, "internal_error"), target(b"ok"))

    def slow(request: httpx.Request) -> httpx.Response:
        clock.now += 2
        return recorder(request)

    fetch(slow, timeout=95)
    first, second = (r.extensions["timeout"] for r in recorder.requests)
    # The connect has its own 5 s limit within the call's time.
    assert first == {"connect": 5, **dict.fromkeys(("read", "write", "pool"), 95)}
    assert second["read"] == pytest.approx(95 - 2 - clock.sleeps[0])


@pytest.mark.parametrize(
    ("method", "status", "headers", "code"),
    [
        ("GET", 500, [], "internal_error"),
        ("POST", 502, [("X-DD-Retry-After-Ms", "0")], "target_unreached"),
    ],
    ids=["internal_error", "untried room"],
)
def test_no_retry_under_rotated_session(
    method: str, status: int, headers: list[tuple[str, str]], code: str, fetch: Fetch, clock: Clock
) -> None:
    response = answer(
        status,
        [("X-DD-Answered-By", "double-router"), ("X-DD-Session-State", "rotated"), *headers],
        f'{{"code": "{code}"}}'.encode(),
    )
    recorder = Recorder(response, target(b"ok"))
    with pytest.raises(APIError):
        fetch(recorder, method=method, session_id="s1")
    assert len(recorder.requests) == 1
