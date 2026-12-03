"""Router-node routing: the scenarios S1-S18 of `contract/nodes.json` against fake sends, for the
sync and the async route, then the client over real sockets (plain, TLS, timeouts)."""

from __future__ import annotations

import asyncio
import json
import random
import socket
import ssl
import subprocess
import threading
import time
from collections.abc import Awaitable, Iterator, Sequence
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Optional, Union

import httpx
import pytest

from doublecrawl import (
    APIConnectionError,
    APITimeoutError,
    APIUnavailableError,
    AsyncDoubleCrawl,
    ConfigurationError,
    DoubleCrawl,
    _client,
    _nodes,
    _route,
)
from doublecrawl._nodes import NodesAnswer
from doublecrawl._route import AsyncRoute, Call, Route
from doublecrawl._wire import FETCH_TIMEOUT_FLOOR, settle

from .conftest import KEY

A, B, C = "10.0.0.1", "10.0.0.2", "10.0.0.3"
FAR = 1000.0
Outcome = Union[str, Exception]


def refused() -> httpx.ConnectError:
    return httpx.ConnectError("[Errno 61] Connection refused")


class Fake:
    """Sends that fail as scripted per node (each failure used once), else answer `ok <ip>`."""

    def __init__(self, script: Optional[dict[Optional[str], list[Outcome]]] = None) -> None:
        self.script = script or {}
        self.sent: list[Optional[str]] = []
        self.before: Callable[[Optional[str]], None] = lambda ip: None

    def __call__(self, ip: Optional[str]) -> str:
        self.sent.append(ip)
        self.before(ip)
        queue = self.script.get(ip) or []
        outcome = queue.pop(0) if queue else f"ok {ip}"
        if isinstance(outcome, Exception):
            raise outcome
        return outcome


class Clock:
    def __init__(self) -> None:
        self.now = 0.0

    def __call__(self) -> float:
        return self.now


class Runner:
    """Builds a sync or async route and runs sends on it, so one test covers both."""

    def __init__(self, mode: str) -> None:
        self.mode = mode
        self.loop = asyncio.new_event_loop() if mode == "async" else None

    def route(
        self,
        fixed: Optional[list[str]] = None,
        fetch_nodes: Callable[[str], NodesAnswer] = lambda ip: None,
        **kwargs: Any,
    ) -> Union[Route, AsyncRoute]:
        if self.mode == "sync":
            return Route("api.test", fixed, fetch_nodes, **kwargs)

        async def fetch(ip: str) -> NodesAnswer:
            return fetch_nodes(ip)

        return AsyncRoute("api.test", fixed, fetch, **kwargs)

    def run(self, coro: Awaitable[Any]) -> Any:
        assert self.loop is not None
        return self.loop.run_until_complete(coro)

    def send(
        self,
        route: Union[Route, AsyncRoute],
        fake: Fake,
        session_id: Optional[str] = None,
        deadline: Optional[float] = None,
        first_send: bool = True,
        previous: Optional[BaseException] = None,
    ) -> str:
        now = route.now()
        call = Call(session_id, now + FAR if deadline is None else deadline, first_send, previous)
        if isinstance(route, Route):
            return route.send(call, fake)

        async def attempt(ip: Optional[str]) -> str:
            return fake(ip)

        out: str = self.run(route.send(call, attempt))
        return out

    def settle(self, route: Union[Route, AsyncRoute]) -> None:
        """Waits for a running refresh to end."""
        if isinstance(route, Route):
            if route._thread is not None:
                route._thread.join()
        elif route._task is not None:
            self.run(asyncio.wait([route._task]))

    def close(self) -> None:
        if self.loop is not None:
            self.loop.close()


@pytest.fixture(params=["sync", "async"])
def runner(request: pytest.FixtureRequest) -> Iterator[Runner]:
    r = Runner(request.param)
    yield r
    r.close()


def test_s1_session_pins_a_node(runner: Runner) -> None:
    route = runner.route([A, B, C])
    fake = Fake()
    first = _nodes.Selector(lambda: [A, B, C]).order("abc")[0]
    for _ in range(5):
        assert runner.send(route, fake, "abc") == f"ok {first}"
    assert fake.sent == [first] * 5


def test_no_session_spreads_at_random(runner: Runner) -> None:
    route = runner.route([A, B, C])
    fake = Fake()
    for _ in range(60):
        runner.send(route, fake)
    assert set(fake.sent) == {A, B, C}


@pytest.mark.parametrize(
    "failure",
    [
        refused(),
        httpx.ConnectTimeout("timed out"),
        httpx.ConnectError("[SSL: WRONG_VERSION_NUMBER] wrong version number"),
    ],
    ids=["S2 refused", "S3 connect timeout", "S4 TLS handshake"],
)
def test_s2_s4_connect_failure_fails_over(runner: Runner, failure: Exception) -> None:
    route = runner.route([A, B, C])
    order = route.selector.order("s")
    fake = Fake({order[0]: [failure]})
    assert runner.send(route, fake, "s") == f"ok {order[1]}"
    assert fake.sent == order[:2]
    assert order[0] not in route.selector.order(None)


@pytest.mark.parametrize(
    "reset",
    [httpx.RemoteProtocolError("Server disconnected"), httpx.ReadError("reset by peer")],
)
def test_s5_reset_goes_to_the_retry_policy(runner: Runner, reset: Exception) -> None:
    route = runner.route([A, B, C])
    first = route.selector.order("s")[0]
    fake = Fake({first: [reset]})
    with pytest.raises(type(reset)):
        runner.send(route, fake, "s")
    assert fake.sent == [first]
    assert first not in route.selector.order(None)


def test_s6_read_timeout_and_the_black_hole_window(runner: Runner) -> None:
    clock = Clock()
    route = runner.route([A, B], now=clock)
    route.selector.succeeded(B)
    clock.now = 9.0
    for ip in (A, B):
        fake = Fake({ip: [httpx.ReadTimeout("timed out")]})
        session = next(s for s in map(str, range(100)) if route.selector.order(s)[0] == ip)
        with pytest.raises(httpx.ReadTimeout):
            runner.send(route, fake, session)
        assert fake.sent == [ip]
    assert route.selector.order(None) == [B]


def test_s7_any_answer_is_a_success(runner: Runner) -> None:
    clock = Clock()
    route = runner.route([A], now=clock)
    route.selector.eject(A, "reset")
    clock.now = 6.0
    fake = Fake({A: ["502 from the router"]})
    assert runner.send(route, fake) == "502 from the router"
    route.selector.eject(A, "reset")
    assert route.selector.next_expiry() == 6.0 + _nodes.BACKOFF[0]


def test_s8_all_failed_waits_until_a_backoff_ends(
    runner: Runner, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(_nodes, "BACKOFF", (0.05, 0.1))
    route = runner.route([A, B])
    fake = Fake({A: [refused()], B: [refused()]})
    started = time.monotonic()
    assert runner.send(route, fake, "s").startswith("ok")
    assert 0.04 <= time.monotonic() - started < 2
    assert len(fake.sent) == 3
    assert route.waiting == 0


def test_queue_does_not_spin_on_nodes_this_pass_tried(
    runner: Runner, monkeypatch: pytest.MonkeyPatch
) -> None:
    """A node this call failed that another call's success makes usable again does not send the
    call round the nodes again at once: each pass waits for a backoff end."""
    monkeypatch.setattr(_nodes, "BACKOFF", (0.05, 0.1))
    route = runner.route([A, B])
    fake = Fake({A: [refused()] * 3, B: [refused()] * 3})

    def before(ip: Optional[str]) -> None:
        # Another call's success on the node this pass tried before this one.
        if len(fake.sent) > 1:
            route.selector.succeeded(A if ip == B else B)

    fake.before = before
    started = time.monotonic()
    assert runner.send(route, fake, "s").startswith("ok")
    assert len(fake.sent) == 7
    assert time.monotonic() - started >= 0.1


def test_s9_queue_full_fails_at_once(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(_route, "QUEUE_MAX", 1)
    monkeypatch.setattr(_route, "QUEUE_WAIT", 0.5)
    route = Route("api.test", [A], lambda ip: None)
    waiting = Fake({A: [refused(), refused()]})
    first = threading.Thread(target=lambda: _send_quietly(route, waiting))
    first.start()
    while route.waiting == 0:
        time.sleep(0.001)
    started = time.monotonic()
    with pytest.raises(
        APIUnavailableError,
        match=r"^could not connect to api\.test: 1 calls already wait for one; retry later$",
    ) as err:
        route.send(Call(None, time.monotonic() + FAR, True), Fake({A: [refused()]}))
    assert time.monotonic() - started < 0.4
    assert err.value.__cause__ is None
    first.join()


def _send_quietly(route: Route, fake: Fake) -> None:
    try:
        route.send(Call(None, time.monotonic() + FAR, True), fake)
    except APIUnavailableError:
        pass


def test_s9_queue_full_async(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(_route, "QUEUE_MAX", 1)
    monkeypatch.setattr(_route, "QUEUE_WAIT", 0.5)

    async def fetch(ip: str) -> NodesAnswer:
        return None

    async def go() -> None:
        route = AsyncRoute("api.test", [A], fetch)

        async def attempt(ip: Optional[str]) -> str:
            raise refused()

        # Refused for good: the first call ends once its floor stops another wait.
        call = Call(None, time.monotonic() + FETCH_TIMEOUT_FLOOR + 0.6, True)
        first = asyncio.ensure_future(route.send(call, attempt))
        while route.waiting == 0:
            await asyncio.sleep(0.001)
        with pytest.raises(APIUnavailableError, match="1 calls already wait"):
            await route.send(Call(None, time.monotonic() + FAR, True), attempt)
        with pytest.raises(APIUnavailableError):
            await first

    asyncio.run(go())


def test_s10_wait_runs_out_connect_ejected_tried_again(
    runner: Runner, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(_route, "QUEUE_WAIT", 0.1)
    route = runner.route([A, B])
    route.selector.eject(B, "reset")
    fake = Fake({A: [refused()]})
    assert runner.send(route, fake) == f"ok {A}"
    assert fake.sent == [A, A]


def test_wait_runs_out_none_probeable(runner: Runner, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(_route, "QUEUE_WAIT", 0.05)
    route = runner.route([A])
    fake = Fake({A: [httpx.ReadTimeout("slow")]})
    with pytest.raises(httpx.ReadTimeout):
        runner.send(route, fake)
    with pytest.raises(APIUnavailableError, match="none came back") as err:
        runner.send(route, Fake())
    assert err.value.__cause__ is None


def test_s11_wait_cannot_start(runner: Runner) -> None:
    route = runner.route([A, B])
    fake = Fake({A: [refused()], B: [refused()]})
    deadline = route.now() + FETCH_TIMEOUT_FLOOR + 0.03
    with pytest.raises(APIUnavailableError, match="less than 90 s") as err:
        runner.send(route, fake, deadline=deadline)
    assert isinstance(err.value.__cause__, httpx.ConnectError)
    assert len(fake.sent) == 2


def test_s12_dns_gives_nothing(runner: Runner) -> None:
    clock = Clock()
    lookups: list[str] = []

    def lookup(host: str) -> list[str]:
        lookups.append(host)
        return []

    route = runner.route(lookup=lookup, now=clock)
    fake = Fake()
    assert runner.send(route, fake) == "ok None"
    clock.now = 4.0
    runner.send(route, fake)
    runner.settle(route)
    assert lookups == ["api.test"]
    clock.now = 5.0
    runner.send(route, fake)
    runner.settle(route)
    assert lookups == ["api.test", "api.test"]
    assert fake.sent == [None, None, None]


def test_first_lookup_feeds_the_first_call(runner: Runner) -> None:
    route = runner.route(lookup=lambda host: [A])
    fake = Fake()
    assert runner.send(route, fake) == f"ok {A}"


def test_s13_nodes_not_served(runner: Runner) -> None:
    clock = Clock()
    asked: list[str] = []

    def fetch(ip: str) -> NodesAnswer:
        asked.append(ip)
        return "not-served"

    route = runner.route(fetch_nodes=fetch, lookup=lambda host: [A, B], now=clock)
    fake = Fake()
    runner.send(route, fake)
    clock.now = 1.0
    route.selector.eject(A, "reset")
    for at in (5.0, 29.0):
        clock.now = at
        runner.send(route, fake)
        runner.settle(route)
    assert asked == [B]
    assert route.nodes.not_served
    clock.now = 60.0
    runner.send(route, fake)
    runner.settle(route)
    assert asked == [B, A]


def test_s14_nodes_becomes_the_source(runner: Runner) -> None:
    clock = Clock()
    answers: list[NodesAnswer] = [None, [B, C], [B, C], [B, C]]

    def fetch(ip: str) -> NodesAnswer:
        return answers.pop(0) if ip == A and answers else None

    route = runner.route(fetch_nodes=fetch, lookup=lambda host: [A], now=clock)
    fake = Fake()
    runner.send(route, fake)
    sets = []
    for i in range(1, 6):
        clock.now = 30.0 * i
        runner.send(route, fake)
        runner.settle(route)
        sets.append(sorted(route.nodes.ips))
    # The first ask fails: DNS again. A leaves at the third answer without it; when no node
    # answers, DNS is read again and A joins at once.
    assert sets == [[A], [A, B, C], [A, B, C], [B, C], [A, B, C]]
    assert not route.nodes.not_served


def test_s15_nodes_answer_ends_a_connect_ejection(
    runner: Runner, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(_nodes, "URGENT_REFRESH", 0.0)
    gate = threading.Event()

    def fetch(ip: str) -> NodesAnswer:
        gate.set()
        return [A]

    route = runner.route(fetch_nodes=fetch, lookup=lambda host: [A])
    fake = Fake({A: [refused()]})
    started = time.monotonic()
    assert runner.send(route, fake) == f"ok {A}"
    assert time.monotonic() - started < 2
    assert gate.is_set()
    assert fake.sent == [A, A]


def test_s16_no_failover_under_the_floor(runner: Runner) -> None:
    clock = Clock()
    route = runner.route([A, B], now=clock)
    fake = Fake({A: [refused()], B: [refused()]})

    def slow(ip: Optional[str]) -> None:
        clock.now += 1.0

    fake.before = slow
    deadline = FETCH_TIMEOUT_FLOOR + 0.5
    with pytest.raises(APIUnavailableError, match="less than 90 s") as err:
        runner.send(route, fake, deadline=deadline, first_send=False)
    assert len(fake.sent) == 1
    assert isinstance(err.value.__cause__, httpx.ConnectError)


def test_s16_first_send_is_exempt(runner: Runner) -> None:
    route = runner.route([A])
    deadline = route.now() + 10
    assert runner.send(route, Fake(), deadline=deadline, first_send=True) == f"ok {A}"
    with pytest.raises(APIUnavailableError) as err:
        runner.send(route, Fake(), deadline=deadline, first_send=False, previous=refused())
    assert isinstance(err.value.__cause__, httpx.ConnectError)


def test_eight_threads_share_one_route(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(_nodes, "BACKOFF", (0.001, 0.002))
    monkeypatch.setattr(_route, "QUEUE_WAIT", 0.05)
    route = Route("api.test", [A, B, C, "10.0.0.4"], lambda ip: None)
    errors: list[BaseException] = []
    outcomes = [refused(), httpx.ReadError("reset"), httpx.ReadTimeout("slow")]

    def worker(n: int) -> None:
        for i in range(300):
            fake = Fake()
            fake.before = lambda ip: _maybe_fail(outcomes)
            deadline = time.monotonic() + FETCH_TIMEOUT_FLOOR + 0.2
            try:
                route.send(Call(None if i % 2 else str(i % 7), deadline, True), fake)
            except (httpx.TransportError, APIUnavailableError):
                pass
            except BaseException as exc:  # noqa: BLE001
                errors.append(exc)

    threads = [threading.Thread(target=worker, args=(n,)) for n in range(8)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    assert errors == []
    assert route.waiting == 0


def _maybe_fail(outcomes: Sequence[Exception]) -> None:
    if random.random() < 0.3:
        raise random.choice(outcomes)


# The client over real sockets.

TARGET_HEADERS = {"X-DD-Answered-By": "target", "X-DD-Target-Outcome": "delivered"}


class Server:
    """A local fake service: records what each request carried; `mode` says how to answer."""

    def __init__(self, tls: Optional[ssl.SSLContext] = None) -> None:
        self.requests: list[dict[str, Any]] = []
        self.sni: list[Optional[str]] = []
        self.mode = "ok"
        self.nodes_answer = b""
        server = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self) -> None:  # noqa: N802
                body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                self.answer(body)

            def do_GET(self) -> None:  # noqa: N802
                self.answer(b"")

            def answer(self, body: bytes) -> None:
                server.requests.append(
                    {
                        "path": self.path,
                        "host": self.headers.get("Host"),
                        "id": self.headers.get("X-DD-Request-Id"),
                        "auth": self.headers.get("Authorization"),
                        "body": body,
                    }
                )
                if self.command == "GET":
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(server.nodes_answer)))
                    self.end_headers()
                    self.wfile.write(server.nodes_answer)
                    return
                if server.mode == "drop":
                    server.mode = "ok"
                    self.close_connection = True
                    self.connection.shutdown(socket.SHUT_RDWR)
                    return
                self.send_response(200)
                for name, value in TARGET_HEADERS.items():
                    self.send_header(name, value)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"ok")

            def log_message(self, *args: Any) -> None:
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.httpd.daemon_threads = True
        if tls is not None:

            def note(sock: Any, name: Optional[str], ctx: Any) -> None:
                self.sni.append(name)

            tls.sni_callback = note
            self.httpd.socket = tls.wrap_socket(self.httpd.socket, server_side=True)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def close(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()


@pytest.fixture
def server() -> Iterator[Server]:
    s = Server()
    yield s
    s.close()


def fetch_with(mode: str, options: dict[str, Any], **kwargs: Any) -> Any:
    """Runs one `fetch` on a sync or async client built with `options`."""
    opts = {"api_key": KEY, "billing_key": "dcb_x", **options}
    if mode == "sync":
        with DoubleCrawl(**opts) as client:
            return client.fetch("https://example.com/", **kwargs)

    async def go() -> Any:
        async with AsyncDoubleCrawl(**opts) as client:
            return await client.fetch("https://example.com/", **kwargs)

    return asyncio.run(go())


@pytest.fixture(params=["sync", "async"])
def mode(request: pytest.FixtureRequest) -> str:
    param: str = request.param
    return param


def test_s17_nodes_over_http_send_to_the_node_with_the_base_host(server: Server, mode: str) -> None:
    base = f"http://api.test:{server.port}/v1"
    page = fetch_with(mode, {"base_url": base, "nodes": ["127.0.0.1"]})
    assert page.body == b"ok"
    assert server.requests[0]["host"] == f"api.test:{server.port}"
    assert server.requests[0]["path"] == "/v1/request"


@pytest.mark.parametrize(
    ("options", "routed"),
    [
        ({}, True),
        ({"nodes": []}, False),
        ({"base_url": "http://api.test"}, False),
        ({"base_url": "https://localhost"}, False),
        ({"base_url": "https://127.0.0.1"}, False),
        ({"base_url": "https://[::1]"}, False),
        ({"base_url": "http://api.test", "nodes": ["192.0.2.1"]}, True),
        ({"base_url": "https://127.0.0.1", "nodes": ["192.0.2.1"]}, True),
    ],
)
def test_s17_when_routing_applies(options: dict[str, Any], routed: bool) -> None:
    with DoubleCrawl(api_key=KEY, **options) as client:
        assert (client._route is not None) is routed
    with httpx.Client() as http, DoubleCrawl(api_key=KEY, http_client=http, **options) as client:
        assert (client._route is not None) is routed


@pytest.mark.parametrize("nodes", [None, ["192.0.2.1"]])
def test_s17_a_proxy_goes_by_hostname(
    monkeypatch: pytest.MonkeyPatch, nodes: Optional[list[str]]
) -> None:
    with httpx.Client(proxy="http://127.0.0.1:9") as http:
        assert DoubleCrawl(api_key=KEY, http_client=http, nodes=nodes)._route is None
    with httpx.Client(mounts={"https://api.doublecrawl.com": httpx.HTTPTransport()}) as http:
        assert DoubleCrawl(api_key=KEY, http_client=http, nodes=nodes)._route is None
    with httpx.Client(transport=httpx.MockTransport(lambda r: httpx.Response(200))) as http:
        assert DoubleCrawl(api_key=KEY, http_client=http, nodes=nodes)._route is None
    monkeypatch.setenv("HTTPS_PROXY", "http://127.0.0.1:9")
    assert DoubleCrawl(api_key=KEY, nodes=nodes)._route is None
    ahttp = httpx.AsyncClient()
    assert AsyncDoubleCrawl(api_key=KEY, http_client=ahttp, nodes=nodes)._route is None
    asyncio.run(ahttp.aclose())
    with httpx.Client(trust_env=False) as http:
        assert DoubleCrawl(api_key=KEY, http_client=http, nodes=nodes)._route is not None


def test_one_http_client_routes_for_one_base_only() -> None:
    with httpx.Client() as http:
        first = DoubleCrawl(api_key=KEY, http_client=http, nodes=["192.0.2.1"])
        same = DoubleCrawl(api_key=KEY, http_client=http, nodes=["192.0.2.2"])
        other = DoubleCrawl(
            api_key=KEY, http_client=http, base_url="https://b.test", nodes=["192.0.2.1"]
        )
        assert first._route is not None and same._route is not None
        assert other._route is None


@pytest.mark.parametrize("nodes", ["192.0.2.1", ["::1"], ["01.2.3.4"], [" 1.2.3.4"], [1]])
def test_nodes_must_be_ipv4(nodes: Any) -> None:
    with pytest.raises(ConfigurationError, match="nodes must be"):
        DoubleCrawl(api_key=KEY, nodes=nodes)
    with pytest.raises(ConfigurationError, match="nodes must be"):
        AsyncDoubleCrawl(api_key=KEY, nodes=nodes)


def test_s18_a_retry_is_a_new_send(
    server: Server, mode: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(_client, "sleep", lambda s: None)

    async def no_sleep(s: float) -> None:
        pass

    monkeypatch.setattr(_client, "async_sleep", no_sleep)
    server.mode = "drop"
    base = f"http://api.test:{server.port}"
    page = fetch_with(mode, {"base_url": base, "nodes": ["127.0.0.1", "0.0.0.0"]})
    assert page.body == b"ok"
    first, retry = server.requests
    assert retry["id"] == f"{first['id']}.r1"


def test_failover_keeps_the_request_id(
    server: Server, mode: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    # 127.0.0.2 refuses (Linux) or never answers (macOS): either is a connect failure.
    monkeypatch.setattr(_nodes, "CONNECT_TIMEOUT", 0.3)
    nodes = ["127.0.0.2", "127.0.0.1"]
    selector = _nodes.Selector(lambda: nodes)
    session = next(s for s in map(str, range(100)) if selector.order(s)[0] == nodes[0])
    base = f"http://api.test:{server.port}"
    page = fetch_with(
        mode, {"base_url": base, "nodes": nodes}, request_id="rid-1", session_id=session
    )
    assert page.body == b"ok"
    assert [r["id"] for r in server.requests] == ["rid-1"]


def test_nodes_request(server: Server, mode: str) -> None:
    server.nodes_answer = json.dumps({"nodes": [{"ip": "10.0.0.1"}, {"ip": "::1"}]}).encode()
    base = f"http://api.test:{server.port}/v1"
    opts: dict[str, Any] = {"api_key": KEY, "base_url": base, "nodes": ["192.0.2.1"]}
    if mode == "sync":
        with DoubleCrawl(**opts) as client:
            assert client._ask_nodes("127.0.0.1") == ["10.0.0.1"]
    else:

        async def go() -> None:
            async with AsyncDoubleCrawl(**opts) as client:
                assert await client._ask_nodes("127.0.0.1") == ["10.0.0.1"]

        asyncio.run(go())
    asked = server.requests[0]
    assert asked["path"] == "/v1/nodes"
    assert asked["host"] == f"api.test:{server.port}"
    assert asked["auth"] == f"Bearer {KEY}"


# Real-socket failures: connect timeouts, TLS identity.


@pytest.fixture
def held() -> Iterator[tuple[int, list[socket.socket]]]:
    """A listener that accepts and never speaks: TLS handshakes to it never finish."""
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    accepted: list[socket.socket] = []

    def accept() -> None:
        while True:
            try:
                accepted.append(listener.accept()[0])
            except OSError:
                return

    threading.Thread(target=accept, daemon=True).start()
    yield listener.getsockname()[1], accepted
    listener.close()
    for s in accepted:
        s.close()


def test_connect_limit_ends_a_hung_handshake_to_a_node(
    held: tuple[int, list[socket.socket]], mode: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(_nodes, "CONNECT_TIMEOUT", 0.3)
    port, accepted = held
    started = time.monotonic()
    with pytest.raises(APIUnavailableError) as err:
        fetch_with(
            mode, {"base_url": f"https://api.test:{port}", "timeout": 90.0, "nodes": ["127.0.0.1"]}
        )
    # The connect and the handshake have the limit each: at most twice it, with slack.
    assert time.monotonic() - started < 2 * 0.3 + 0.4
    assert isinstance(err.value.__cause__, httpx.ConnectTimeout)
    # The handshake itself was stopped: the server sees the connection closed.
    assert _closed(accepted[0])


def _closed(sock: socket.socket) -> bool:
    """Whether the peer closed `sock` within a second (after any bytes it sent)."""
    sock.settimeout(1)
    try:
        while sock.recv(4096):
            pass
    except socket.timeout:
        return False
    except OSError:
        pass
    return True


def test_connect_limit_by_hostname_is_a_connection_error(
    held: tuple[int, list[socket.socket]], mode: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(_nodes, "CONNECT_TIMEOUT", 0.3)
    port, _ = held
    started = time.monotonic()
    with pytest.raises(APIConnectionError) as err:
        fetch_with(mode, {"base_url": f"https://127.0.0.1:{port}", "max_retries": 0})
    assert time.monotonic() - started < 2
    assert not isinstance(err.value, APITimeoutError)
    assert not isinstance(err.value, APIUnavailableError)


def test_connect_limit_on_an_unroutable_node(mode: str, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(_nodes, "CONNECT_TIMEOUT", 0.3)
    started = time.monotonic()
    with pytest.raises(APIUnavailableError) as err:
        fetch_with(
            mode, {"base_url": "https://api.test", "timeout": 90.0, "nodes": ["10.255.255.1"]}
        )
    assert time.monotonic() - started < 2
    assert isinstance(err.value.__cause__, (httpx.ConnectTimeout, httpx.ConnectError))


# TLS identity, with certificates made by the openssl command.


def _openssl(*args: str) -> None:
    subprocess.run(["openssl", *args], check=True, capture_output=True)


class Certs:
    def __init__(self, root: Path) -> None:
        self.root = root
        _openssl(
            "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=test ca",
            "-keyout", str(root / "ca.key"), "-out", str(root / "ca.pem"),
            "-addext", "basicConstraints=critical,CA:TRUE",
            "-addext", "keyUsage=critical,keyCertSign,cRLSign",
        )  # fmt: skip

    def leaf(self, san: str) -> ssl.SSLContext:
        """A server context with a certificate for `san` (such as `DNS:api.test`)."""
        name = san.replace(":", "_")
        key, csr, pem, ext = (self.root / f"{name}.{x}" for x in ("key", "csr", "pem", "ext"))
        ext.write_text(
            f"subjectAltName={san}\nbasicConstraints=CA:FALSE\n"
            "keyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n"
            "subjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n"
        )
        _openssl(
            "req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=leaf",
            "-keyout", str(key), "-out", str(csr),
        )  # fmt: skip
        _openssl(
            "x509", "-req", "-in", str(csr), "-CA", str(self.root / "ca.pem"),
            "-CAkey", str(self.root / "ca.key"), "-CAcreateserial", "-days", "2",
            "-extfile", str(ext), "-out", str(pem),
        )  # fmt: skip
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(pem, key)
        return ctx

    def client(self) -> ssl.SSLContext:
        return ssl.create_default_context(cafile=str(self.root / "ca.pem"))


@pytest.fixture(scope="module")
def certs(tmp_path_factory: pytest.TempPathFactory) -> Certs:
    return Certs(tmp_path_factory.mktemp("certs"))


def tls_fetch(mode: str, certs: Certs, base: str, **options: Any) -> Any:
    opts = {"api_key": KEY, "base_url": base, "timeout": 90.0, **options}
    if mode == "sync":
        with (
            httpx.Client(verify=certs.client()) as http,
            DoubleCrawl(**opts, http_client=http) as c,
        ):
            return c.fetch("https://example.com/")

    async def go() -> Any:
        async with (
            httpx.AsyncClient(verify=certs.client()) as http,
            AsyncDoubleCrawl(**opts, http_client=http) as c,
        ):
            return await c.fetch("https://example.com/")

    return asyncio.run(go())


@pytest.mark.parametrize(
    ("san", "ok"), [("DNS:api.test", True), ("DNS:other.test", False), ("IP:127.0.0.1", False)]
)
def test_tls_to_a_node_checks_the_base_host(certs: Certs, mode: str, san: str, ok: bool) -> None:
    server = Server(certs.leaf(san))
    try:
        base = f"https://api.test:{server.port}"
        if ok:
            assert tls_fetch(mode, certs, base, nodes=["127.0.0.1"]).body == b"ok"
            assert server.requests[0]["host"] == f"api.test:{server.port}"
        else:
            with pytest.raises(APIUnavailableError) as err:
                tls_fetch(mode, certs, base, nodes=["127.0.0.1"])
            assert _cert_rejected(err.value)
        assert server.sni[:1] == ["api.test"]
    finally:
        server.close()


@pytest.mark.parametrize(("san", "ok"), [("IP:10.9.9.9", True), ("IP:127.0.0.1", False)])
def test_tls_with_an_ip_base_checks_the_base_ip(
    certs: Certs, mode: str, san: str, ok: bool
) -> None:
    server = Server(certs.leaf(san))
    try:
        base = f"https://10.9.9.9:{server.port}"
        if ok:
            assert tls_fetch(mode, certs, base, nodes=["127.0.0.1"]).body == b"ok"
            assert server.requests[0]["host"] == f"10.9.9.9:{server.port}"
        else:
            with pytest.raises(APIUnavailableError) as err:
                tls_fetch(mode, certs, base, nodes=["127.0.0.1"])
            assert _cert_rejected(err.value)
        assert server.sni[:1] == [None]
    finally:
        server.close()


def _cert_rejected(err: BaseException) -> bool:
    e: Optional[BaseException] = err
    while e is not None:
        if isinstance(e, ssl.SSLCertVerificationError):
            return True
        e = e.__cause__ or e.__context__
    return False


# Retry advice of `unavailable`: as its last node error.


def _unavailable(cause: Optional[BaseException]) -> APIUnavailableError:
    return _route.unavailable("api.doublecrawl.com", "test", cause)


def _cert_error() -> httpx.ConnectError:
    err = httpx.ConnectError("certificate verify failed")
    err.__cause__ = ssl.SSLCertVerificationError("certificate verify failed")
    return err


@pytest.mark.parametrize(
    ("cause", "method", "again"),
    [
        (None, "POST", True),
        (refused(), "POST", True),
        (_cert_error(), "GET", False),
        (_cert_error(), "POST", False),
        (httpx.ConnectTimeout("slow"), "GET", True),
        (httpx.ConnectTimeout("slow"), "POST", False),
    ],
)
def test_unavailable_is_retried_as_its_last_node_error(
    cause: Optional[BaseException], method: str, again: bool
) -> None:
    error, retried = settle(method, _unavailable(cause), 95.0)
    assert isinstance(error, APIUnavailableError)
    assert retried is again


def test_a_rejected_certificate_by_hostname_is_not_retried() -> None:
    error, retried = settle("GET", _cert_error(), 95.0)
    assert isinstance(error, APIConnectionError)
    assert not retried
