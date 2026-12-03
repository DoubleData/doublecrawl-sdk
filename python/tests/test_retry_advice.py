"""Replays `contract/retry-advice.json` against the SDK's narrower auto-retry rule: a GET is sent
again exactly when the advice is `now` for a reason other than a rotated session; a POST only
after a refused connection or the router's untried-room mark."""

from __future__ import annotations

import json
from time import monotonic
from typing import Any, NoReturn, Optional

import httpx

from doublecrawl._errors import APIUnavailableError
from doublecrawl._route import Call, Route
from doublecrawl._wire import Answer, settle

from .conftest import CONTRACT, needs_contract

needs_contract()
ROWS: list[dict[str, Any]] = json.loads((CONTRACT / "retry-advice.json").read_text())["rows"]
NO_NODE = "no router node usable"
TARGET_PAGE = "differs from client: a target's answer is returned as a page, never retried"
ALLOWLIST = {
    NO_NODE: "differs from contract: nothing was written, retried at once",
    "the caller aborted": "cannot be expressed: the SDK takes no abort signal",
    "a refusal on the pin, session continued": TARGET_PAGE,
    "a relayed 429 on the pin, session continued": TARGET_PAGE,
    "a confined request error, relayed as a refusal on the pin": TARGET_PAGE,
    "a refusal on the pin with a time: now carries none": TARGET_PAGE,
}
TRANSPORT = {
    "connect": httpx.ConnectError("connection refused"),
    "reset": httpx.ReadError("connection reset"),
    "timeout": httpx.ReadTimeout("timed out"),
}


def refuse(ip: Optional[str]) -> NoReturn:
    raise httpx.ConnectError("connection refused")


def unavailable() -> APIUnavailableError:
    """The one node refuses; with only the 90 s floor left the call does not queue."""
    route = Route("api.test", ["192.0.2.1"], lambda ip: None)
    try:
        route.send(Call(None, monotonic() + 90, True), refuse)
    except APIUnavailableError as exc:
        return exc
    raise AssertionError("expected APIUnavailableError")


def attempt(row_input: dict[str, Any]) -> Answer | httpx.TransportError | APIUnavailableError:
    if "transport" in row_input:
        transport = row_input["transport"]
        if transport["kind"] == "not-api":
            return transport["status"], httpx.Headers(), b""
        if transport["kind"] == "unavailable":
            return unavailable()
        return TRANSPORT[transport["kind"]]
    if "service" in row_input:
        service = row_input["service"]
        headers = [("X-DD-Answered-By", "double-router")]
        if "sessionState" in service:
            headers.append(("X-DD-Session-State", service["sessionState"]))
        if "apiOutcome" in service:
            headers.append(("X-DD-Api-Outcome", service["apiOutcome"]))
        headers += [tuple(h) for h in service.get("headers", [])]
        return (
            service["status"],
            httpx.Headers(headers),
            json.dumps({"code": service["code"]}).encode(),
        )
    target = row_input["target"]
    return target["status"], httpx.Headers([tuple(h) for h in target["headers"]]), b""


def test_retry_advice_replay() -> None:
    names = {row["name"] for row in ROWS}
    assert set(ALLOWLIST) <= names, set(ALLOWLIST) - names
    mismatches = []
    for row in ROWS:
        if row["name"] in ALLOWLIST:
            continue
        # null advice: not double-crawl's answer, the caller's own rule applies; never "now".
        advice = row["advice"] or {"when": None, "why": None}
        get_expected = advice["when"] == "now" and advice["why"] != "session_rotated"
        not_reached = row["input"].get("transport", {}).get("kind") in ("connect",)
        get_expected = get_expected or not_reached
        post_expected = not_reached or advice["why"] == "untried_room"
        for method, expected in (("GET", get_expected), ("POST", post_expected)):
            _, again = settle(method, attempt(row["input"]), 300)
            if again != expected:
                mismatches.append(f"{method} {row['name']}: retried={again}, expected {expected}")
    assert not mismatches, "\n".join(mismatches)


def test_no_router_node_row_retried() -> None:
    """The allowlisted row is still advised `later`; the SDK sends it again at once."""
    row = next(row for row in ROWS if row["name"] == NO_NODE)
    assert row["input"] == {"transport": {"kind": "unavailable"}}
    assert row["advice"] == {"when": "later", "why": "unavailable"}
    for method in ("GET", "POST"):
        _, again = settle(method, attempt(row["input"]), 300)
        assert again, method
