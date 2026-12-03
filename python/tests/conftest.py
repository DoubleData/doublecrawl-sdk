from __future__ import annotations

import asyncio
import json
import socket
from collections.abc import AsyncIterator, Iterator
from pathlib import Path
from typing import Any, Callable

import httpx
import pytest

from doublecrawl import AsyncDoubleCrawl, DoubleCrawl, Page

KEY = "ddr_test_0123456789abcdef"
BILLING_KEY = "dcb_test_0123456789abcdef"
CONTRACT = Path(__file__).resolve().parents[2] / "contract"
FIXTURES = json.loads((CONTRACT / "fixtures.json").read_text()) if CONTRACT.is_dir() else {}


def needs_contract() -> None:
    """Skips the calling test module when the repository's shared contract is not there."""
    if not CONTRACT.is_dir():
        pytest.skip(
            f"{CONTRACT} not found: these tests need the repository", allow_module_level=True
        )


Handler = Callable[[httpx.Request], httpx.Response]


class RawStream(httpx.SyncByteStream, httpx.AsyncByteStream):
    """A body httpx does not read eagerly, so it reaches the SDK exactly as sent."""

    def __init__(self, data: bytes) -> None:
        self._data = data

    def __iter__(self) -> Iterator[bytes]:
        yield self._data

    async def __aiter__(self) -> AsyncIterator[bytes]:
        yield self._data


def answer(status: int, headers: list[tuple[str, str]], body: bytes = b"") -> httpx.Response:
    return httpx.Response(status, headers=headers, stream=RawStream(body))


def target(
    body: bytes = b"",
    headers: list[tuple[str, str]] | None = None,
    status: int = 200,
    outcome: str = "delivered",
) -> httpx.Response:
    return answer(
        status,
        [
            *(headers or []),
            ("X-DD-Answered-By", "target"),
            ("X-DD-Request-Id", "rid"),
            ("X-DD-Target-Outcome", outcome),
        ],
        body,
    )


def router(status: int, code: str, error: str = "failed") -> httpx.Response:
    body = json.dumps({"code": code, "error": error, "requestId": "rid"}).encode()
    return answer(
        status,
        [
            ("Content-Type", "application/json"),
            ("X-DD-Answered-By", "double-router"),
            ("X-DD-Request-Id", "rid"),
        ],
        body,
    )


class Recorder:
    """A fake service that gives `answers` in turn, repeating the last, and keeps every request.

    An exception among the answers is raised instead, as a transport failure would be.
    """

    def __init__(self, *answers: httpx.Response | Exception) -> None:
        self.answers = answers or (target(b"ok"),)
        self.requests: list[httpx.Request] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        r = self.answers[min(len(self.requests), len(self.answers)) - 1]
        if isinstance(r, Exception):
            raise r
        return httpx.Response(r.status_code, headers=r.headers.raw, stream=r.stream)

    @property
    def body(self) -> Any:
        return json.loads(self.requests[-1].content)


def recorded(name: str) -> httpx.Response:
    """A Billing answer from `contract/billing/<name>.json`."""
    data = json.loads((CONTRACT / "billing" / f"{name}.json").read_text())
    return answer(
        data["status"], [tuple(h) for h in data["headers"]], json.dumps(data["body"]).encode()
    )


class Clock:
    """Stands in for the client's clock: time moves only when a test or a retry wait moves it."""

    def __init__(self) -> None:
        self.now = 1000.0
        self.sleeps: list[float] = []

    def monotonic(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)
        self.now += seconds

    async def async_sleep(self, seconds: float) -> None:
        self.sleep(seconds)


@pytest.fixture
def clock(monkeypatch: pytest.MonkeyPatch) -> Clock:
    fake = Clock()
    monkeypatch.setattr("doublecrawl._client.monotonic", fake.monotonic)
    monkeypatch.setattr("doublecrawl._client.sleep", fake.sleep)
    monkeypatch.setattr("doublecrawl._client.async_sleep", fake.async_sleep)
    return fake


def closed_port_url() -> str:
    """A localhost URL nothing listens on."""
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    return f"http://127.0.0.1:{port}"


Call = Callable[..., Any]
Fetch = Callable[..., Page]


@pytest.fixture(params=["sync", "async"])
def call(request: pytest.FixtureRequest) -> Call:
    """Runs `op(client)` on a sync or async client and returns its result.

    The client sends through `handler`, or through real sockets when `handler` is None;
    `on_request` sees every request sent.
    """

    def run(
        handler: Handler | None,
        op: Callable[[Any], Any],
        options: dict[str, Any] | None = None,
        on_request: Callable[[httpx.Request], None] = lambda _: None,
    ) -> Any:
        opts = {"api_key": KEY, "billing_key": BILLING_KEY, **(options or {})}
        if request.param == "sync":
            sync_transport = None if handler is None else httpx.MockTransport(handler)
            with (
                httpx.Client(
                    transport=sync_transport, event_hooks={"request": [on_request]}
                ) as http,
                DoubleCrawl(**opts, http_client=http) as client,
            ):
                return op(client)

        async def hook(req: httpx.Request) -> None:
            on_request(req)

        async def go() -> Any:
            async_transport = None if handler is None else httpx.MockTransport(handler)
            async with (
                httpx.AsyncClient(
                    transport=async_transport, event_hooks={"request": [hook]}
                ) as http,
                AsyncDoubleCrawl(**opts, http_client=http) as client,
            ):
                return await op(client)

        return asyncio.run(go())

    return run


@pytest.fixture
def fetch(call: Call) -> Fetch:
    """Calls `fetch` on a sync or async client whose transport is `handler`."""

    def run(
        handler: Handler,
        url: str = "https://example.com/",
        *,
        options: dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> Page:
        page: Page = call(handler, lambda client: client.fetch(url, **kwargs), options)
        return page

    return run
