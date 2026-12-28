from __future__ import annotations

import base64
import json
import re
from typing import Any

import pytest

import doublecrawl
from doublecrawl import APIError, Page

from .conftest import FIXTURES, KEY, Fetch, Recorder, answer, needs_contract

needs_contract()
ID = re.compile(FIXTURES["requestIdPattern"])
CASES = [
    c
    for c in FIXTURES["cases"]
    if c["request"]["path"] == "/request" and c["request"]["method"] == "POST"
]

ERRORS = {
    (400, None): doublecrawl.BadRequestError,
    (401, None): doublecrawl.AuthenticationError,
    (402, "credits_exhausted"): doublecrawl.InsufficientCreditsError,
    (402, None): doublecrawl.LimitReachedError,
    (403, "target_blocked"): doublecrawl.TargetBlockedError,
    (403, None): doublecrawl.PermissionDeniedError,
    (404, None): doublecrawl.BadRequestError,
    (413, None): doublecrawl.BadRequestError,
    (422, None): doublecrawl.BadRequestError,
    (429, None): doublecrawl.RateLimitError,
    (500, None): doublecrawl.ServerError,
    (502, "target_unreached"): doublecrawl.TargetUnreachedError,
    (502, None): doublecrawl.ServerError,
}


def target_of(case: dict[str, Any]) -> dict[str, Any] | None:
    try:
        body = json.loads(case["request"].get("body") or "")
    except ValueError:
        return None
    return None if "expect" in body else body


@pytest.mark.parametrize("case", CASES, ids=[c["name"] for c in CASES])
def test_contract_replay(case: dict[str, Any], fetch: Fetch) -> None:
    res = case["response"]
    sent = case["request"]["headers"]
    expect = case["expect"]
    recorder = Recorder(
        answer(
            res["status"], [tuple(h) for h in res["headers"]], base64.b64decode(res["bodyBase64"])
        )
    )
    body = target_of(case)
    request_id = sent["X-DD-Request-Id"] if ID.match(sent["X-DD-Request-Id"]) else None
    session_id = sent.get("X-DD-Session-Id")
    valid_session = session_id is None or ID.match(session_id) is not None
    kwargs: dict[str, Any] = {
        "request_id": request_id,
        "session_id": session_id if valid_session else "replacement-session",
    }
    # A format or content the SDK would refuse is left out, so the service's answer is replayed.
    fmt, content = (body or {}).get("format"), (body or {}).get("content")
    format_valid = fmt in (None, "raw", "markdown") and (
        content in (None, "full") or (content == "main" and fmt == "markdown")
    )
    if body:
        kwargs.update(url=body["url"], method=body["method"], headers=body["headers"])
        if format_valid:
            kwargs.update(format=fmt, content=content)

    try:
        result: Page | APIError = fetch(recorder, options={"max_retries": 0}, **kwargs)
    except APIError as err:
        result = err

    if body and format_valid and request_id and valid_session and case["request"]["token"]:
        got = recorder.requests[0]
        # The fixtures predate headerOrder: the SDK adds it in the order the headers were given.
        order = {"headerOrder": list(body["headers"])} if body["headers"] else {}
        assert json.loads(got.content) == {**body, **order}
        assert got.headers["X-DD-Request-Id"] == request_id
        assert got.headers.get("X-DD-Session-Id") == session_id
        assert got.headers["Authorization"] == f"Bearer {KEY}"

    answered_id = next(v for k, v in res["headers"] if k.lower() == "x-dd-request-id")
    assert result.request_id == (expect["requestId"] or answered_id)
    if "retryAfterMs" in expect:
        assert result.retry_after_ms == expect["retryAfterMs"]

    if expect["answeredBy"] == "target":
        assert isinstance(result, Page)
        assert result.outcome == expect["targetOutcome"]
        encoding = result.headers.get("Content-Encoding")
        if encoding in ("br", "zstd"):
            assert result.body == base64.b64decode(res["bodyBase64"])
        elif "bodyText" in expect:
            assert result.text() == expect["bodyText"]
        for field, attr in [
            ("sessionId", "session_id"),
            ("sessionState", "session_state"),
            ("finalUrl", "final_url"),
            ("redirects", "redirects"),
        ]:
            if field in expect:
                assert getattr(result, attr) == expect[field]
        assert result.format == expect.get("format")
        assert result.format_reason == expect.get("formatReason")
    else:
        status, code = res["status"], expect["code"]
        cls = ERRORS.get((status, code)) or ERRORS[(status, None)]
        assert type(result) is cls
        assert result.code == code
        assert result.status == status
