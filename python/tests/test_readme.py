"""Runs every Python sample in README.md against a fake service, checking the printed values the
sample's comments show."""

from __future__ import annotations

import base64
import json
import re
from functools import partial
from pathlib import Path

import httpx
import pytest

from .conftest import BILLING_KEY, KEY, Handler, needs_contract, recorded, target

needs_contract()

README = (Path(__file__).resolve().parents[1] / "README.md").read_text()
SAMPLES = re.findall(r"```python\n(.*?)```", README, re.DOTALL)
# `print(...)  # value`: the line the sample prints. A value with "…" is only a sketch.
SHOWN = re.compile(r"^\s*print\(.*\)  # ([^…\n]+)$", re.MULTILINE)


def fake_service() -> Handler:
    """The service: target pages, an httpbin-style echo, a missing page, sessions that are new the
    first time their id is seen, and the recorded Billing answers."""
    sessions: set[str] = set()

    def answer(request: httpx.Request) -> httpx.Response:
        if request.url.host == "app.doublecrawl.com":
            name = request.url.path.rsplit("/", 1)[-1]
            if name == "usage" and request.url.params.get("by") == "day":
                name = "usage-by-day"
            if name == "invoices" and "cursor" in request.url.params:
                name = "invoices-page2"
            return recorded(name)
        sent = json.loads(request.content)
        url = sent["url"]
        if url.endswith("/doublecrawl-sdk-missing"):
            return target(b"Not found", status=404, outcome="absent")
        if url.startswith("https://httpbin.org/"):
            data = base64.b64decode(sent.get("body", "")).decode()
            headers = {name: ", ".join(values) for name, values in sent["headers"].items()}
            echo = {"method": sent["method"], "data": data, "headers": headers}
            echo["json"] = json.loads(data) if data else None
            return target(json.dumps(echo).encode(), [("Content-Type", "application/json")])
        if sent.get("format") == "markdown":
            return target(b"# Example Domain\n", [("X-DD-Format", "markdown")])
        extra = []
        session = request.headers.get("X-DD-Session-Id")
        if session is not None:
            state = "continued" if session in sessions else "new"
            sessions.add(session)
            extra = [("X-DD-Session-Id", session), ("X-DD-Session-State", state)]
        return target(b"<title>Example Domain</title>", extra)

    return answer


def test_readme_has_samples() -> None:
    assert len(SAMPLES) == 14
    assert sum(len(SHOWN.findall(sample)) for sample in SAMPLES) == 4


@pytest.mark.parametrize("sample", SAMPLES, ids=[f"sample {i + 1}" for i in range(len(SAMPLES))])
def test_readme_sample_runs(
    sample: str, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setenv("DOUBLECRAWL_API_KEY", KEY)
    monkeypatch.setenv("DOUBLECRAWL_BILLING_KEY", BILLING_KEY)
    transport = httpx.MockTransport(fake_service())
    monkeypatch.setattr(httpx, "Client", partial(httpx.Client, transport=transport))
    monkeypatch.setattr(httpx, "AsyncClient", partial(httpx.AsyncClient, transport=transport))
    exec(compile(sample, "README.md", "exec"), {"__name__": "__readme__"})
    printed = capsys.readouterr().out.splitlines()
    for shown in SHOWN.findall(sample):
        assert shown in printed
