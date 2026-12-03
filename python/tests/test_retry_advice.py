"""Replays `contract/retry-advice.json` against the SDK's narrower auto-retry rule: a GET is sent
again exactly when the advice is `now` for a reason other than a rotated session; a POST only
after a refused connection or the router's untried-room mark."""

from __future__ import annotations

import json
from typing import Any

import httpx

from doublecrawl._wire import Answer, settle

from .conftest import CONTRACT, needs_contract

needs_contract()
ROWS: list[dict[str, Any]] = json.loads((CONTRACT / "retry-advice.json").read_text())["rows"]
TARGET_PAGE = "differs from client: a target's answer is returned as a page, never retried"
ALLOWLIST = {
    "the caller aborted": "cannot be expressed: the SDK takes no abort signal",
    "no router node usable": "cannot be expressed: the SDK sends to one base URL, no node pool",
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


def attempt(row_input: dict[str, Any]) -> Answer | httpx.TransportError:
    if "transport" in row_input:
        transport = row_input["transport"]
        if transport["kind"] == "not-api":
            return transport["status"], httpx.Headers(), b""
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
        post_expected = (
            row["input"].get("transport", {}).get("kind") == "connect"
            or advice["why"] == "untried_room"
        )
        for method, expected in (("GET", get_expected), ("POST", post_expected)):
            _, again = settle(method, attempt(row["input"]), 300)
            if again != expected:
                mismatches.append(f"{method} {row['name']}: retried={again}, expected {expected}")
    assert not mismatches, "\n".join(mismatches)
