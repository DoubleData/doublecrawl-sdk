from __future__ import annotations

import asyncio
import os
import sys
from asyncio import sleep as async_sleep
from collections.abc import Awaitable
from random import uniform
from time import monotonic, sleep
from types import TracebackType
from typing import Any, Literal, Optional, TypeVar, Union

import httpx
import pydantic

from ._billing import AsyncBilling, Billing, parse_billing, retry_wait
from ._errors import ConfigurationError
from ._page import Page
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
    ) -> None:
        check_base_url("base_url", base_url)
        check_base_url("billing_base_url", billing_base_url)
        check_client_options(timeout, billing_timeout, max_retries)
        self._api_key = _key(api_key, "DOUBLECRAWL_API_KEY")
        self._billing_key = _key(billing_key, "DOUBLECRAWL_BILLING_KEY")
        self._base_url = base_url
        self._billing_base_url = billing_base_url
        self._timeout = timeout
        self._billing_timeout = billing_timeout
        self._max_retries = max_retries

    def _prepare(
        self,
        url: str,
        method: str,
        headers: Optional[HeadersArg],
        body: Union[bytes, str, None],
        country: Optional[str],
        session_id: Optional[str],
        redirect: Optional[str],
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
        raise ConfigurationError(f"no {name}: pass {option}= or set {env}")
    if CONTROL.search(key):
        raise ConfigurationError(
            f"the {name} contains a control character; check {option}= or {env}"
        )
    return key


def _http_request(
    http: httpx.Client | httpx.AsyncClient, req: Request, attempt: int
) -> httpx.Request:
    headers = dict(req.headers)
    if attempt:
        suffix = f".r{attempt}"
        headers["X-DD-Request-Id"] = headers["X-DD-Request-Id"][: 128 - len(suffix)] + suffix
    return http.build_request("POST", req.url, headers=headers, content=req.content)


def _start(request: httpx.Request, deadline: float) -> float:
    """Bounds every step of an attempt by the time left of the call; returns that time."""
    remaining = deadline - monotonic()
    request.extensions["timeout"] = httpx.Timeout(remaining).as_dict()
    # The service relays the target's Content-Encoding; letting it compress as well would make
    # the two indistinguishable.
    request.headers["Accept-Encoding"] = "identity"
    return remaining


def _refresh_timeouts(request: httpx.Request, deadline: float) -> None:
    """Gives each sync step the time left as it starts, not as the attempt started.

    This relies on httpcore reading `extensions["timeout"]` afresh at each step; other
    transports ignore it, leaving the per-chunk check in `_exchange` as the only bound. The
    "stalled body" case of `test_timeout_is_whole_call_deadline` fails if httpcore stops."""
    timeouts = request.extensions["timeout"]

    def trace(event: str, info: dict[str, Any]) -> None:
        # httpcore reads the timeouts afresh as each step (connect, send, receive headers,
        # receive body) starts. At least 1 ms: 0 would make the socket non-blocking, so a
        # passed deadline would surface as a connection error rather than a timeout.
        if event.endswith(".started"):
            timeouts.update(dict.fromkeys(timeouts, max(deadline - monotonic(), 0.001)))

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

    An empty key counts as not given.

    Raises:
        ConfigurationError: An option is invalid: a base URL that is not an absolute http(s)
            URL, a `timeout` below 90, a `billing_timeout` of 0 or less, a negative
            `max_retries`, or a value that is not a number.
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
    ) -> None:
        super().__init__(
            api_key=api_key,
            billing_key=billing_key,
            base_url=base_url,
            billing_base_url=billing_base_url,
            timeout=timeout,
            billing_timeout=billing_timeout,
            max_retries=max_retries,
        )
        self._owns_http = http_client is None
        self._http = http_client or httpx.Client()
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
            request_id: Id to file the request under; random when omitted.
            timeout: Seconds the call may take; defaults to the client's, at least 90.

        Raises:
            ValidationError: An argument is invalid; nothing was sent.
            ConfigurationError: No API key is set.
            APIError: The service answered with an error.
            APIConnectionError: The service could not be reached.
        """
        req = self._prepare(
            url, method, headers, body, country, session_id, redirect, request_id, timeout
        )
        deadline = monotonic() + req.timeout
        attempt = 0
        while True:
            answer: Answer | httpx.TransportError
            try:
                answer = self._exchange(_http_request(self._http, req, attempt), deadline, True)
            except httpx.TransportError as exc:
                answer = exc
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
                status, headers, body = self._exchange(request, deadline, False)
            except httpx.TransportError as exc:
                raise transport_error(exc, self._billing_timeout) from exc
            wait = self._billing_delay(status, headers, attempt, deadline)
            if wait is None:
                return parse_billing(model, status, headers, body)
            sleep(wait)
            attempt += 1

    def _exchange(self, request: httpx.Request, deadline: float, raw: bool) -> Answer:
        # Each step gets the time left as it starts, but httpcore keeps one read
        # timeout for the whole body, so the deadline is also rechecked per chunk: a body that
        # stalls after some chunks can overrun by up to the time those chunks took.
        _start(request, deadline)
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
    ) -> None:
        super().__init__(
            api_key=api_key,
            billing_key=billing_key,
            base_url=base_url,
            billing_base_url=billing_base_url,
            timeout=timeout,
            billing_timeout=billing_timeout,
            max_retries=max_retries,
        )
        self._owns_http = http_client is None
        self._http = http_client or httpx.AsyncClient()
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
            request_id: Id to file the request under; random when omitted.
            timeout: Seconds the call may take; defaults to the client's, at least 90.

        Raises:
            ValidationError: An argument is invalid; nothing was sent.
            ConfigurationError: No API key is set.
            APIError: The service answered with an error.
            APIConnectionError: The service could not be reached.
        """
        req = self._prepare(
            url, method, headers, body, country, session_id, redirect, request_id, timeout
        )
        deadline = monotonic() + req.timeout
        attempt = 0
        while True:
            answer: Answer | httpx.TransportError
            try:
                request = _http_request(self._http, req, attempt)
                answer = await self._exchange(request, deadline, True)
            except httpx.TransportError as exc:
                answer = exc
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
                status, headers, body = await self._exchange(request, deadline, False)
            except httpx.TransportError as exc:
                raise transport_error(exc, self._billing_timeout) from exc
            wait = self._billing_delay(status, headers, attempt, deadline)
            if wait is None:
                return parse_billing(model, status, headers, body)
            await async_sleep(wait)
            attempt += 1

    async def _exchange(self, request: httpx.Request, deadline: float, raw: bool) -> Answer:
        remaining = _start(request, deadline)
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
        """Closes the HTTP client, unless the caller passed it in."""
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
