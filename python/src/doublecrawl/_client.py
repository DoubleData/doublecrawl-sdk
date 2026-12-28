from __future__ import annotations

import asyncio
import ipaddress
import os
import sys
import weakref
from asyncio import sleep as async_sleep
from collections.abc import Awaitable, Sequence
from random import uniform
from time import monotonic, sleep
from types import TracebackType
from typing import Any, Literal, Optional, TypeVar, Union

import httpcore
import httpx
import pydantic

from . import _nodes
from ._billing import AsyncBilling, Billing, parse_billing, retry_wait
from ._errors import APIUnavailableError, ConfigurationError
from ._nodes import NodesAnswer, is_ipv4, read_nodes_answer
from ._page import Page
from ._route import NODES_CONNECT_TIMEOUT, NODES_TIMEOUT, AsyncRoute, Call, Route
from ._wire import (
    CONTROL,
    FETCH_TIMEOUT_FLOOR,
    USER_AGENT,
    Answer,
    HeadersArg,
    Request,
    build_request,
    check_base_url,
    check_client_options,
    pre_read,
    settle,
    transport_error,
)

DEFAULT_BASE_URL = "https://api.doublecrawl.com"
DEFAULT_BILLING_BASE_URL = "https://app.doublecrawl.com/api/v1"

M = TypeVar("M", bound=pydantic.BaseModel)
T = TypeVar("T")

MAX_BILLING_WAIT = 30.0

# A shared httpx client routes for the first base only, so its pool never holds a connection to
# a node checked for another base; other bases go by hostname. Not covered: the caller's own
# requests to a node's IP through that client, or a billing base that is a node's IP.
_routed_base: weakref.WeakKeyDictionary[Any, str] = weakref.WeakKeyDictionary()


class _BaseClient:
    def __init__(
        self,
        *,
        api_key: Optional[str],
        billing_key: Optional[str],
        base_url: str,
        billing_base_url: str,
        timeout: float,
        billing_timeout: float,
        max_retries: int,
        nodes: Optional[Sequence[str]],
    ) -> None:
        check_base_url("base_url", base_url)
        check_base_url("billing_base_url", billing_base_url)
        check_client_options(timeout, billing_timeout, max_retries)
        self._nodes = _check_nodes(nodes)
        self._api_key = _key(api_key, "DOUBLECRAWL_API_KEY")
        self._billing_key = _key(billing_key, "DOUBLECRAWL_BILLING_KEY")
        self._base_url = base_url
        self._billing_base_url = billing_base_url
        self._timeout = timeout
        self._billing_timeout = billing_timeout
        self._max_retries = max_retries
        self._base = httpx.URL(base_url)

    def _route_host(self, http: httpx.Client | httpx.AsyncClient, owned: bool) -> Optional[str]:
        """The host to route over its API servers, or None to send by hostname: routing needs
        an https base with a DNS name, or a non-empty `nodes`, and no proxy, mount or other
        transport in `http`."""
        nodes, base = self._nodes, self._base
        host = base.raw_host.decode("ascii")
        if nodes is not None and not nodes:
            return None
        if nodes is None and (base.scheme != "https" or host == "localhost" or _is_ip(host)):
            return None
        if not _direct(http):
            return None
        identity = f"{base.scheme}://{base.netloc.decode('ascii')}"
        if not owned and _routed_base.setdefault(http, identity) != identity:
            return None
        return host

    def _node_request(
        self,
        http: httpx.Client | httpx.AsyncClient,
        method: str,
        url: str,
        headers: dict[str, str],
        content: bytes,
        ip: Optional[str],
    ) -> httpx.Request:
        """A request to `url`, sent to the API server `ip` when given: the URL holds the IP,
        while `Host` and the TLS name and check stay the base's (for an IP base, its IP)."""
        if ip is None:
            return http.build_request(method, url, headers=headers, content=content)
        target = httpx.URL(url).copy_with(host=ip)
        extensions = {}
        if target.scheme == "https":
            extensions["sni_hostname"] = self._base.raw_host.decode("ascii")
        headers = {**headers, "Host": self._base.netloc.decode("ascii")}
        return http.build_request(
            method, target, headers=headers, content=content, extensions=extensions
        )

    def _nodes_request(
        self, http: httpx.Client | httpx.AsyncClient, ip: str
    ) -> Optional[httpx.Request]:
        """`GET /nodes` for the node `ip`; None without a usable API key."""
        key = self._api_key
        if key is None or CONTROL.search(key):
            return None
        url = f"{str(self._base).rstrip('/')}/nodes"
        headers = {"Authorization": f"Bearer {key}", "User-Agent": USER_AGENT}
        return self._node_request(http, "GET", url, headers, b"", ip)

    def _prepare(
        self,
        url: str,
        method: str,
        headers: Optional[HeadersArg],
        body: Union[bytes, str, None],
        country: Optional[str],
        session_id: Optional[str],
        redirect: Optional[str],
        format: Optional[str],
        content: Optional[str],
        request_id: Optional[str],
        timeout: Optional[float],
    ) -> Request:
        return build_request(
            self._base_url,
            _usable(self._api_key, "API key", "api_key", "DOUBLECRAWL_API_KEY"),
            url,
            method=method,
            headers=headers,
            body=body,
            country=country,
            session_id=session_id,
            redirect=redirect,
            format=format,
            content=content,
            request_id=request_id,
            timeout=self._timeout if timeout is None else timeout,
        )

    def _billing_request(
        self, http: httpx.Client | httpx.AsyncClient, path: str, params: dict[str, str]
    ) -> httpx.Request:
        key = _usable(self._billing_key, "billing key", "billing_key", "DOUBLECRAWL_BILLING_KEY")
        return http.build_request(
            "GET",
            f"{self._billing_base_url.rstrip('/')}/{path}",
            params=params,
            headers={
                "Accept": "application/json",
                "Authorization": f"Bearer {key}",
                "User-Agent": USER_AGENT,
            },
        )

    def _retry_delay(self, attempt: int, again: bool, deadline: float) -> Optional[float]:
        """Seconds to wait before retrying a fetch, or None when it is not retried: a retry
        needs the service's full time per request to remain after the wait."""
        if not again or attempt >= self._max_retries:
            return None
        delay = uniform(0.8, 1.2)
        return delay if deadline - monotonic() - delay >= FETCH_TIMEOUT_FLOOR else None

    def _billing_delay(
        self, status: int, headers: httpx.Headers, attempt: int, deadline: float
    ) -> Optional[float]:
        """Seconds to wait before retrying a Billing call, or None when it is not retried: a
        retry needs a second left after the wait, so the error is raised rather than a timeout."""
        wait = retry_wait(status, headers, attempt)
        if wait is None or attempt >= self._max_retries:
            return None
        wait = min(wait, MAX_BILLING_WAIT)
        return None if monotonic() + wait + 1 >= deadline else wait


def _key(given: Optional[str], env: str) -> Optional[str]:
    """The key given, else the one in `env`; blank counts as not given."""
    for value in (given, os.environ.get(env)):
        value = (value or "").strip()
        if value:
            return value
    return None


def _usable(key: Optional[str], name: str, option: str, env: str) -> str:
    """`key`, or `ConfigurationError` when it is missing or could not be sent in a header."""
    if key is None:
        raise ConfigurationError(
            f"no {name}: pass {option}= or set {env}"
            " (create one at https://app.doublecrawl.com/keys)"
        )
    if CONTROL.search(key):
        raise ConfigurationError(
            f"the {name} contains a control character; check {option}= or {env}"
        )
    return key


def _check_nodes(nodes: object) -> Optional[list[str]]:
    """The `nodes` option: None, or a list of IPv4 dotted quads, duplicates folded."""
    if nodes is None:
        return None
    if (
        isinstance(nodes, (str, bytes))
        or not isinstance(nodes, Sequence)
        or not all(is_ipv4(ip) for ip in nodes)
    ):
        raise ConfigurationError("nodes must be a list of IPv4 addresses such as '192.0.2.1'")
    return list(dict.fromkeys(nodes))


def _is_ip(host: str) -> bool:
    try:
        ipaddress.ip_address(host)
    except ValueError:
        return False
    return True


def _direct(http: httpx.Client | httpx.AsyncClient) -> bool:
    """Whether `http` connects by itself through httpx's own transport: no proxy (given or from
    the environment), no mount and no other transport, any of which would not honour the
    node's IP or the TLS name. Judged by type, not by trying."""
    mounts = getattr(http, "_mounts", None)
    if not isinstance(mounts, dict) or any(t is not None for t in mounts.values()):
        return False
    transport = getattr(http, "_transport", None)
    pool = getattr(transport, "_pool", None)
    return (type(transport), type(pool)) in (
        (httpx.HTTPTransport, httpcore.ConnectionPool),
        (httpx.AsyncHTTPTransport, httpcore.AsyncConnectionPool),
    )


def _http_request(
    client: _BaseClient,
    http: httpx.Client | httpx.AsyncClient,
    req: Request,
    attempt: int,
    ip: Optional[str],
) -> httpx.Request:
    headers = dict(req.headers)
    if attempt:
        suffix = f".r{attempt}"
        headers["X-DD-Request-Id"] = headers["X-DD-Request-Id"][: 128 - len(suffix)] + suffix
    return client._node_request(http, "POST", req.url, headers, req.content, ip)


def _previous(error: Union[httpx.TransportError, APIUnavailableError]) -> Optional[BaseException]:
    """The node error a retry is sent after."""
    return error if isinstance(error, httpx.TransportError) else error.__cause__


def _start(request: httpx.Request, deadline: float, connect: Optional[float]) -> float:
    """Bounds every step of an attempt by the time left of the call, and the connect and the
    TLS handshake each by `connect` seconds as well; returns the time left.

    httpcore gives the connect timeout to the socket (sync) or cancels the step (async), so a
    connect or handshake that runs out stops; transports other than httpx's own ignore it."""
    remaining = deadline - monotonic()
    limit = remaining if connect is None else min(connect, remaining)
    request.extensions["timeout"] = httpx.Timeout(remaining, connect=limit).as_dict()
    # The service relays the target's Content-Encoding; letting it compress as well would make
    # the two indistinguishable.
    request.headers["Accept-Encoding"] = "identity"
    return remaining


def _refresh_timeouts(request: httpx.Request, deadline: float) -> None:
    """Gives each sync step after the connect the time left as it starts, not as the attempt
    started.

    This relies on httpcore reading `extensions["timeout"]` afresh at each step; other
    transports ignore it, leaving the per-chunk check in `_exchange` as the only bound. The
    "stalled body" case of `test_timeout_is_whole_call_deadline` fails if httpcore stops."""
    timeouts = request.extensions["timeout"]

    def trace(event: str, info: dict[str, Any]) -> None:
        # httpcore reads the timeouts afresh as each step (send, receive headers, receive body)
        # starts. At least 1 ms: 0 would make the socket non-blocking, so a passed deadline
        # would surface as a connection error rather than a timeout.
        if event.endswith(".started"):
            left = max(deadline - monotonic(), 0.001)
            timeouts.update({k: left for k in timeouts if k != "connect"})

    request.extensions["trace"] = trace


async def _within(seconds: float, step: Awaitable[T]) -> T:
    """Awaits `step`, raising `asyncio.TimeoutError` after `seconds`."""
    if sys.version_info >= (3, 11):
        async with asyncio.timeout(seconds):
            return await step
    return await asyncio.wait_for(step, seconds)


class DoubleCrawl(_BaseClient):
    """Client for the DoubleCrawl API.

    Args:
        api_key: Fetch key; defaults to the `DOUBLECRAWL_API_KEY` environment variable.
        billing_key: Billing key; defaults to `DOUBLECRAWL_BILLING_KEY`.
        base_url: Fetch service URL.
        billing_base_url: Billing API URL.
        timeout: Seconds a whole `fetch` may take, retries included; at least 90.
        billing_timeout: Seconds a whole Billing call may take, retries included; above 0.
        max_retries: How many times a failed `fetch`, or a rate-limited or unavailable
            Billing call, may be retried; 0 or more.
        http_client: An `httpx.Client` to send through; the caller keeps ownership of it.
        nodes: IPv4 addresses of the API servers `fetch` uses instead of finding them, also
            over http; an empty list sends by hostname. See "Connections" in the README.

    An empty key counts as not given.

    Raises:
        ConfigurationError: An option is invalid: a base URL that is not an absolute http(s)
            URL, a `timeout` below 90, a `billing_timeout` of 0 or less, a negative
            `max_retries`, a value that is not a number, or `nodes` that is not a list of
            IPv4 addresses.
    """

    def __init__(
        self,
        *,
        api_key: Optional[str] = None,
        billing_key: Optional[str] = None,
        base_url: str = DEFAULT_BASE_URL,
        billing_base_url: str = DEFAULT_BILLING_BASE_URL,
        timeout: float = 95.0,
        billing_timeout: float = 30.0,
        max_retries: int = 1,
        http_client: Optional[httpx.Client] = None,
        nodes: Optional[Sequence[str]] = None,
    ) -> None:
        super().__init__(
            api_key=api_key,
            billing_key=billing_key,
            base_url=base_url,
            billing_base_url=billing_base_url,
            timeout=timeout,
            billing_timeout=billing_timeout,
            max_retries=max_retries,
            nodes=nodes,
        )
        self._owns_http = http_client is None
        self._http = http_client or httpx.Client()
        host = self._route_host(self._http, self._owns_http)
        self._route = None if host is None else Route(host, self._nodes, self._ask_nodes)
        self.billing = Billing(self)
        """The Billing API: balance, usage, invoices, keys and agents."""

    def fetch(
        self,
        url: str,
        *,
        method: str = "GET",
        headers: Optional[HeadersArg] = None,
        body: Union[bytes, str, None] = None,
        country: Optional[str] = None,
        session_id: Optional[str] = None,
        redirect: Optional[Literal["follow", "manual"]] = None,
        format: Optional[Literal["raw", "markdown"]] = None,
        content: Optional[Literal["full", "main"]] = None,
        request_id: Optional[str] = None,
        timeout: Optional[float] = None,
    ) -> Page:
        """Fetches `url` through the service and returns the target's answer.

        Args:
            url: Absolute http(s) URL of the target.
            method: HTTP method for the target.
            headers: Headers for the target: a mapping of name to value or list of values
                (`httpx.Headers` included), or a sequence of `(name, value)` pairs. Repeated
                values are sent in order, and so is the order of the names.
            body: Request body for the target; a string is sent as UTF-8.
            country: Two-letter country the target should be reached from.
            session_id: Sends requests with the same id from one exit address.
            redirect: `follow` (default) or `manual`.
            format: `raw` (default) or `markdown` to turn an HTML page into Markdown; check
                `Page.format`, as what is not HTML comes back as sent.
            content: `full` (default) or `main` to leave out menus, headers, footers and
                asides; needs `format="markdown"`.
            request_id: Id to file the request under; random when omitted.
            timeout: Seconds the call may take; defaults to the client's, at least 90.

        Raises:
            ValidationError: An argument is invalid; nothing was sent.
            ConfigurationError: No API key is set.
            APIError: The service answered with an error.
            APIConnectionError: The service could not be reached; `APIUnavailableError` when
                no API server was usable.
        """
        req = self._prepare(
            url,
            method,
            headers,
            body,
            country,
            session_id,
            redirect,
            format,
            content,
            request_id,
            timeout,
        )
        deadline = monotonic() + req.timeout
        attempt = 0
        previous: Optional[BaseException] = None
        while True:
            answer: Answer | httpx.TransportError | APIUnavailableError
            try:
                answer = self._send(req, attempt, deadline, previous)
            except (httpx.TransportError, APIUnavailableError) as exc:
                answer = exc
                previous = _previous(exc)
            result, again = settle(req.method, answer, req.timeout)
            delay = self._retry_delay(attempt, again, deadline)
            if delay is None:
                if isinstance(result, Page):
                    return result
                raise result
            sleep(delay)
            attempt += 1

    def _billing_get(self, model: type[M], path: str, params: dict[str, str]) -> M:
        request = self._billing_request(self._http, path, params)
        deadline = monotonic() + self._billing_timeout
        attempt = 0
        while True:
            try:
                status, headers, body = self._exchange(request, deadline, False, None)
            except httpx.TransportError as exc:
                raise transport_error(exc, self._billing_timeout) from exc
            wait = self._billing_delay(status, headers, attempt, deadline)
            if wait is None:
                return parse_billing(model, status, headers, body)
            sleep(wait)
            attempt += 1

    def _send(
        self, req: Request, attempt: int, deadline: float, previous: Optional[BaseException]
    ) -> Answer:
        """One send: over the API servers when routing applies, else by hostname."""

        def via(ip: Optional[str]) -> Answer:
            request = _http_request(self, self._http, req, attempt, ip)
            return self._exchange(request, deadline, True, _nodes.CONNECT_TIMEOUT)

        if self._route is None:
            return via(None)
        session = req.headers.get("X-DD-Session-Id")
        return self._route.send(Call(session, deadline, attempt == 0, previous), via)

    def _ask_nodes(self, ip: str) -> NodesAnswer:
        """Asks the node `ip` for `/nodes`, within 5 s, connected within 2 s."""
        request = self._nodes_request(self._http, ip)
        if request is None:
            return None
        deadline = monotonic() + NODES_TIMEOUT
        status, headers, body = self._exchange(request, deadline, False, NODES_CONNECT_TIMEOUT)
        return read_nodes_answer(status, headers, body)

    def _exchange(
        self, request: httpx.Request, deadline: float, raw: bool, connect: Optional[float]
    ) -> Answer:
        # Each step gets the time left as it starts, but httpcore keeps one read
        # timeout for the whole body, so the deadline is also rechecked per chunk: a body that
        # stalls after some chunks can overrun by up to the time those chunks took.
        _start(request, deadline, connect)
        _refresh_timeouts(request, deadline)
        response = self._http.send(request, stream=True)
        try:
            if response.is_stream_consumed:
                return pre_read(response)
            body = bytearray()
            for chunk in response.iter_raw() if raw else response.iter_bytes():
                body += chunk
                if monotonic() > deadline:
                    raise httpx.ReadTimeout("the call's timeout passed", request=request)
        finally:
            response.close()
        return response.status_code, response.headers, bytes(body)

    def close(self) -> None:
        """Closes the HTTP client, unless the caller passed it in."""
        if self._owns_http:
            self._http.close()

    def __enter__(self) -> DoubleCrawl:
        return self

    def __exit__(
        self,
        exc_type: Optional[type[BaseException]],
        exc: Optional[BaseException],
        tb: Optional[TracebackType],
    ) -> None:
        self.close()


class AsyncDoubleCrawl(_BaseClient):
    """Async client for the DoubleCrawl API, for asyncio (trio is not supported).

    The same options and constructor errors as `DoubleCrawl`, with `http_client` an
    `httpx.AsyncClient`.
    """

    def __init__(
        self,
        *,
        api_key: Optional[str] = None,
        billing_key: Optional[str] = None,
        base_url: str = DEFAULT_BASE_URL,
        billing_base_url: str = DEFAULT_BILLING_BASE_URL,
        timeout: float = 95.0,
        billing_timeout: float = 30.0,
        max_retries: int = 1,
        http_client: Optional[httpx.AsyncClient] = None,
        nodes: Optional[Sequence[str]] = None,
    ) -> None:
        super().__init__(
            api_key=api_key,
            billing_key=billing_key,
            base_url=base_url,
            billing_base_url=billing_base_url,
            timeout=timeout,
            billing_timeout=billing_timeout,
            max_retries=max_retries,
            nodes=nodes,
        )
        self._owns_http = http_client is None
        self._http = http_client or httpx.AsyncClient()
        host = self._route_host(self._http, self._owns_http)
        self._route = None if host is None else AsyncRoute(host, self._nodes, self._ask_nodes)
        self.billing = AsyncBilling(self)
        """The Billing API: balance, usage, invoices, keys and agents."""

    async def fetch(
        self,
        url: str,
        *,
        method: str = "GET",
        headers: Optional[HeadersArg] = None,
        body: Union[bytes, str, None] = None,
        country: Optional[str] = None,
        session_id: Optional[str] = None,
        redirect: Optional[Literal["follow", "manual"]] = None,
        format: Optional[Literal["raw", "markdown"]] = None,
        content: Optional[Literal["full", "main"]] = None,
        request_id: Optional[str] = None,
        timeout: Optional[float] = None,
    ) -> Page:
        """Fetches `url` through the service and returns the target's answer.

        Args:
            url: Absolute http(s) URL of the target.
            method: HTTP method for the target.
            headers: Headers for the target: a mapping of name to value or list of values
                (`httpx.Headers` included), or a sequence of `(name, value)` pairs. Repeated
                values are sent in order, and so is the order of the names.
            body: Request body for the target; a string is sent as UTF-8.
            country: Two-letter country the target should be reached from.
            session_id: Sends requests with the same id from one exit address.
            redirect: `follow` (default) or `manual`.
            format: `raw` (default) or `markdown` to turn an HTML page into Markdown; check
                `Page.format`, as what is not HTML comes back as sent.
            content: `full` (default) or `main` to leave out menus, headers, footers and
                asides; needs `format="markdown"`.
            request_id: Id to file the request under; random when omitted.
            timeout: Seconds the call may take; defaults to the client's, at least 90.

        Raises:
            ValidationError: An argument is invalid; nothing was sent.
            ConfigurationError: No API key is set.
            APIError: The service answered with an error.
            APIConnectionError: The service could not be reached; `APIUnavailableError` when
                no API server was usable.
        """
        req = self._prepare(
            url,
            method,
            headers,
            body,
            country,
            session_id,
            redirect,
            format,
            content,
            request_id,
            timeout,
        )
        deadline = monotonic() + req.timeout
        attempt = 0
        previous: Optional[BaseException] = None
        while True:
            answer: Answer | httpx.TransportError | APIUnavailableError
            try:
                answer = await self._send(req, attempt, deadline, previous)
            except (httpx.TransportError, APIUnavailableError) as exc:
                answer = exc
                previous = _previous(exc)
            result, again = settle(req.method, answer, req.timeout)
            delay = self._retry_delay(attempt, again, deadline)
            if delay is None:
                if isinstance(result, Page):
                    return result
                raise result
            await async_sleep(delay)
            attempt += 1

    async def _billing_get(self, model: type[M], path: str, params: dict[str, str]) -> M:
        request = self._billing_request(self._http, path, params)
        deadline = monotonic() + self._billing_timeout
        attempt = 0
        while True:
            try:
                status, headers, body = await self._exchange(request, deadline, False, None)
            except httpx.TransportError as exc:
                raise transport_error(exc, self._billing_timeout) from exc
            wait = self._billing_delay(status, headers, attempt, deadline)
            if wait is None:
                return parse_billing(model, status, headers, body)
            await async_sleep(wait)
            attempt += 1

    async def _send(
        self, req: Request, attempt: int, deadline: float, previous: Optional[BaseException]
    ) -> Answer:
        """One send: over the API servers when routing applies, else by hostname."""

        async def via(ip: Optional[str]) -> Answer:
            request = _http_request(self, self._http, req, attempt, ip)
            return await self._exchange(request, deadline, True, _nodes.CONNECT_TIMEOUT)

        if self._route is None:
            return await via(None)
        session = req.headers.get("X-DD-Session-Id")
        return await self._route.send(Call(session, deadline, attempt == 0, previous), via)

    async def _ask_nodes(self, ip: str) -> NodesAnswer:
        """Asks the node `ip` for `/nodes`, within 5 s, connected within 2 s."""
        request = self._nodes_request(self._http, ip)
        if request is None:
            return None
        deadline = monotonic() + NODES_TIMEOUT
        answer = await self._exchange(request, deadline, False, NODES_CONNECT_TIMEOUT)
        return read_nodes_answer(*answer)

    async def _exchange(
        self, request: httpx.Request, deadline: float, raw: bool, connect: Optional[float]
    ) -> Answer:
        remaining = _start(request, deadline, connect)
        try:
            return await _within(remaining, self._read(request, raw))
        except asyncio.TimeoutError:
            raise httpx.ReadTimeout("the call's timeout passed", request=request) from None

    async def _read(self, request: httpx.Request, raw: bool) -> Answer:
        response = await self._http.send(request, stream=True)
        try:
            if response.is_stream_consumed:
                return pre_read(response)
            chunks = response.aiter_raw() if raw else response.aiter_bytes()
            body = b"".join([chunk async for chunk in chunks])
        finally:
            await response.aclose()
        return response.status_code, response.headers, body

    async def aclose(self) -> None:
        """Stops a running refresh of the API servers, and closes the HTTP client unless the
        caller passed it in."""
        if self._route is not None:
            await self._route.aclose()
        if self._owns_http:
            await self._http.aclose()

    async def __aenter__(self) -> AsyncDoubleCrawl:
        return self

    async def __aexit__(
        self,
        exc_type: Optional[type[BaseException]],
        exc: Optional[BaseException],
        tb: Optional[TracebackType],
    ) -> None:
        await self.aclose()
