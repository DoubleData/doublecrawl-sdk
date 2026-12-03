"""Sends a fetch over the API servers: picks a node per send, fails over when a node was never
reached, queues calls while none is usable, and refreshes the node set in the background. `Route`
serves the sync client (one lock, a daemon thread per refresh), `AsyncRoute` the async one (an
asyncio task per refresh); the decisions are shared."""

from __future__ import annotations

import asyncio
import socket
import threading
from collections.abc import Awaitable, Sequence
from dataclasses import dataclass
from time import monotonic
from typing import Callable, Literal, Optional, TypeVar

import httpx

from . import _nodes
from ._errors import APIUnavailableError
from ._nodes import NodesAnswer, NodeSet, Selector
from ._wire import FETCH_TIMEOUT_FLOOR

QUEUE_WAIT = 10.0
"""The longest a call waits in the queue for a usable node."""
QUEUE_MAX = 1000
"""Most calls of one client waiting in the queue; past it a call fails at once."""
FLOOR_MARGIN = 0.05
"""Keeps what follows a wait clear of the attempt floor by more than timer jitter."""
NODES_TIMEOUT = 5.0
NODES_CONNECT_TIMEOUT = 2.0
"""Limits of a `/nodes` request: a hung node must not stall the refresh every call shares."""

T = TypeVar("T")
Kind = Literal["connect", "reset", "timeout"]
_BELOW_FLOOR = f"less than {FETCH_TIMEOUT_FLOOR:g} s of the call's timeout left"


def failure_kind(exc: BaseException) -> Optional[Kind]:
    """How a send failed: never connected (refused, not connected in time, TLS handshake),
    dropped after the request may have been written, or out of time."""
    if isinstance(exc, (httpx.ConnectError, httpx.ConnectTimeout)):
        return "connect"
    if isinstance(exc, (httpx.ReadTimeout, httpx.WriteTimeout)):
        return "timeout"
    if isinstance(exc, (httpx.ReadError, httpx.WriteError, httpx.RemoteProtocolError)):
        return "reset"
    return None


def unavailable(host: str, why: str, last: Optional[BaseException]) -> APIUnavailableError:
    """`APIUnavailableError` whose cause is the last node's error, if any."""
    error = APIUnavailableError(f"could not connect to {host}: {why}; retry later")
    error.__cause__ = last
    return error


def lookup(host: str) -> list[str]:
    """The host's IPv4 addresses (A records)."""
    infos = socket.getaddrinfo(host, None, socket.AF_INET, socket.SOCK_STREAM)
    return list(dict.fromkeys(str(info[4][0]) for info in infos))


@dataclass
class Call:
    session_id: Optional[str]
    deadline: float
    """In `monotonic` seconds; the whole call ends by then."""
    first_send: bool
    """The call's first send is exempt from the attempt floor."""
    previous: Optional[BaseException] = None
    """The node error the retry policy re-sends after: the cause of an `unavailable` before any
    node was tried."""


class _Core:
    """The node set, health and queue of one client; every method runs under the owner's lock."""

    def __init__(
        self,
        host: str,
        fixed: Optional[Sequence[str]],
        now: Callable[[], float],
        shuffle: Optional[Callable[[list[str]], None]],
    ) -> None:
        self.host = host
        self.fixed = fixed is not None
        self.nodes = NodeSet(fixed or ())
        self.now = now
        self.selector = (
            Selector(lambda: self.nodes.ips, now)
            if shuffle is None
            else Selector(lambda: self.nodes.ips, now, shuffle)
        )
        self.waiting = 0
        self.refreshing = False

    def first_lookup(self) -> bool:
        """Whether no refresh ever ran and no node is known: the call waits for the lookup."""
        return self.nodes.last_refresh is None and not self.nodes.ips

    def refresh_due(self) -> bool:
        """Whether to start a refresh now; marks it running."""
        urgent = self.selector.next_expiry() is not None or self.waiting > 0
        if self.fixed or self.refreshing or not self.nodes.due(urgent, self.now()):
            return False
        self.refreshing = True
        return True

    def ask_order(self) -> list[str]:
        """The nodes to ask for `/nodes`, usable first."""
        usable = set(self.selector.order(None))
        ips = self.nodes.ips
        return [ip for ip in ips if ip in usable] + [ip for ip in ips if ip not in usable]

    def reached(self, ip: str) -> bool:
        """A node answered `/nodes`; returns whether queued calls may go."""
        return self.selector.reachable(ip)

    def apply(self, ips: Sequence[str]) -> bool:
        """Merges a list; returns whether the set changed (queued calls may go)."""
        if not self.nodes.merge(ips):
            return False
        self.selector.prune()
        return True

    def refreshed(self, not_served: Optional[bool]) -> None:
        if not_served is not None:
            self.nodes.not_served = not_served
        self.nodes.last_refresh = self.now()
        self.refreshing = False

    def failed(self, ip: str, exc: BaseException) -> tuple[bool, bool]:
        """Health after a failed send to `ip`: (fail over to the next node, refresh now)."""
        kind = failure_kind(exc)
        if kind == "connect":
            return True, self.selector.eject(ip, "connect")
        if kind == "reset":
            return False, self.selector.eject(ip, "reset")
        return False, kind == "timeout" and self.selector.timed_out(ip)

    def enter_queue(self, call: Call, last: Optional[BaseException]) -> float:
        """Joins the queue; returns when the wait ends. Raises `unavailable` when it cannot
        start."""
        now = self.now()
        until = min(now + QUEUE_WAIT, call.deadline - FETCH_TIMEOUT_FLOOR - FLOOR_MARGIN)
        if until <= now:
            raise unavailable(self.host, _BELOW_FLOOR, last)
        if self.waiting >= QUEUE_MAX:
            raise unavailable(self.host, f"{QUEUE_MAX} calls already wait for one", last)
        self.waiting += 1
        return until

    def usable(self, tried: list[str], waited: bool) -> bool:
        """Whether a node is usable; before any wait, only one that the call's last pass (`tried`)
        did not try: a node it tried waits for a release even when another call's success made it
        usable again, or the call would go round the nodes, opening connects, until its floor."""
        usable = self.selector.order(None)
        return bool(usable) if waited else any(ip not in tried for ip in usable)

    def wake_at(self, until: float) -> float:
        """When a waiter looks again: its end, or the earliest backoff end before it."""
        expiry = self.selector.next_expiry()
        return until if expiry is None else min(until, expiry)

    def after_wait(self, call: Call, last: Optional[BaseException]) -> list[str]:
        """A wait ran out: the nodes that never acted on a call, with the floor left; else
        `unavailable`."""
        if call.deadline - self.now() >= FETCH_TIMEOUT_FLOOR:
            probe = self.selector.probeable(call.session_id)
            if probe:
                return probe
        raise unavailable(self.host, "none came back while the call waited", last)

    def below_floor(self, call: Call) -> bool:
        return call.deadline - self.now() < FETCH_TIMEOUT_FLOOR


class Route(_Core):
    """Routing over the API servers of a sync client. Safe to share between threads."""

    def __init__(
        self,
        host: str,
        fixed: Optional[Sequence[str]],
        fetch_nodes: Callable[[str], NodesAnswer],
        *,
        lookup: Callable[[str], list[str]] = lookup,
        now: Callable[[], float] = monotonic,
        shuffle: Optional[Callable[[list[str]], None]] = None,
    ) -> None:
        super().__init__(host, fixed, now, shuffle)
        self._fetch_nodes = fetch_nodes
        self._lookup = lookup
        self._cond = threading.Condition()
        self._generation = 0
        self._thread: Optional[threading.Thread] = None

    def send(self, call: Call, attempt: Callable[[Optional[str]], T]) -> T:
        """Sends through the nodes in order; by hostname while the set is empty."""
        with self._cond:
            first = self.first_lookup()
            self._refresh()
            thread = self._thread
        # Only the first calls wait, for the first lookup, at most the connect timeout.
        if first and thread is not None:
            thread.join(_nodes.CONNECT_TIMEOUT)
        with self._cond:
            self._refresh()
            order = self.selector.order(call.session_id) if self.nodes.ips else None
        # Discovery never fails a call: with no node known, by hostname.
        if order is None:
            return attempt(None)
        exempt = call.first_send
        last = call.previous
        while True:
            with self._cond:
                generation = self._generation
            tried: list[str] = []
            for ip in order:
                with self._cond:
                    if not exempt and self.below_floor(call):
                        raise unavailable(self.host, _BELOW_FLOOR, last)
                exempt = False
                tried.append(ip)
                try:
                    out = attempt(ip)
                except httpx.TransportError as exc:
                    with self._cond:
                        failover, refresh = self.failed(ip, exc)
                        if refresh:
                            self._refresh()
                    if not failover:
                        raise
                    # Never reached: the next node gets the same request, nothing of it was seen.
                    last = exc
                    continue
                with self._cond:
                    self.selector.succeeded(ip)
                return out
            # A send after a wait is never the call's first: the floor applies.
            exempt = False
            order = self._wait(call, last, tried, generation)

    def _wait(
        self, call: Call, last: Optional[BaseException], tried: list[str], generation: int
    ) -> list[str]:
        """Waits for a backoff to end, the set to change or a node to answer `/nodes` since
        `generation` (taken before the pass), then returns every node."""
        with self._cond:
            until = self.enter_queue(call, last)
            waited = False
            try:
                while True:
                    self._refresh()
                    if self._generation != generation or self.usable(tried, waited):
                        return self.selector.all(call.session_id)
                    now = self.now()
                    if now >= until:
                        return self.after_wait(call, last)
                    self._cond.wait(self.wake_at(until) - now)
                    waited = True
            finally:
                self.waiting -= 1

    def _release(self) -> None:
        self._generation += 1
        self._cond.notify_all()

    def _refresh(self) -> None:
        """Starts a refresh when one is due; never waited on by a call but the first."""
        if self.refresh_due():
            self._thread = threading.Thread(target=self._run, name="doublecrawl-nodes", daemon=True)
            self._thread.start()

    def _run(self) -> None:
        not_served: Optional[bool] = None
        try:
            with self._cond:
                ask = self.ask_order()
            for ip in ask:
                try:
                    answer = self._fetch_nodes(ip)
                except Exception:
                    continue
                if answer is None:
                    continue
                with self._cond:
                    if self.reached(ip):
                        self._release()
                if answer == "not-served":
                    not_served = True
                    break
                if answer:
                    not_served = False
                    with self._cond:
                        if self.apply(answer):
                            self._release()
                    return
            ips = self._lookup(self.host)
            with self._cond:
                if self.apply(ips):
                    self._release()
        except Exception:
            pass  # discovery never fails a call; the next refresh tries again
        finally:
            with self._cond:
                self.refreshed(not_served)


class AsyncRoute(_Core):
    """Routing over the API servers of an async client, for one event loop at a time."""

    def __init__(
        self,
        host: str,
        fixed: Optional[Sequence[str]],
        fetch_nodes: Callable[[str], Awaitable[NodesAnswer]],
        *,
        lookup: Callable[[str], list[str]] = lookup,
        now: Callable[[], float] = monotonic,
        shuffle: Optional[Callable[[list[str]], None]] = None,
    ) -> None:
        super().__init__(host, fixed, now, shuffle)
        self._fetch_nodes = fetch_nodes
        self._lookup = lookup
        self._waiters: set[asyncio.Future[None]] = set()
        self._task: Optional[asyncio.Task[None]] = None

    async def send(self, call: Call, attempt: Callable[[Optional[str]], Awaitable[T]]) -> T:
        """Sends through the nodes in order; by hostname while the set is empty."""
        first = self.first_lookup()
        self._refresh()
        task = self._task
        if first and task is not None:
            # Only the first calls wait, for the first lookup, at most the connect timeout.
            await asyncio.wait([task], timeout=_nodes.CONNECT_TIMEOUT)
        self._refresh()
        if not self.nodes.ips:
            return await attempt(None)
        order = self.selector.order(call.session_id)
        exempt = call.first_send
        last = call.previous
        while True:
            tried: list[str] = []
            for ip in order:
                if not exempt and self.below_floor(call):
                    raise unavailable(self.host, _BELOW_FLOOR, last)
                exempt = False
                tried.append(ip)
                try:
                    out = await attempt(ip)
                except httpx.TransportError as exc:
                    failover, refresh = self.failed(ip, exc)
                    if refresh:
                        self._refresh()
                    if not failover:
                        raise
                    last = exc
                    continue
                self.selector.succeeded(ip)
                return out
            # A send after a wait is never the call's first: the floor applies.
            exempt = False
            order = await self._wait(call, last, tried)

    async def _wait(self, call: Call, last: Optional[BaseException], tried: list[str]) -> list[str]:
        until = self.enter_queue(call, last)
        loop = asyncio.get_running_loop()
        waited = False
        try:
            while True:
                self._refresh()
                if self.usable(tried, waited):
                    return self.selector.all(call.session_id)
                now = self.now()
                if now >= until:
                    return self.after_wait(call, last)
                waiter: asyncio.Future[None] = loop.create_future()
                self._waiters.add(waiter)
                try:
                    await asyncio.wait_for(waiter, self.wake_at(until) - now)
                    return self.selector.all(call.session_id)
                except asyncio.TimeoutError:
                    waited = True
                finally:
                    self._waiters.discard(waiter)
        finally:
            self.waiting -= 1

    def _release(self) -> None:
        for waiter in self._waiters:
            if not waiter.done():
                waiter.set_result(None)

    def _refresh(self) -> None:
        if self.refresh_due():
            self._task = asyncio.ensure_future(self._run())

    async def aclose(self) -> None:
        """Cancels a running refresh and waits for it to end."""
        task, self._task = self._task, None
        if task is not None and not task.done():
            task.cancel()
            await asyncio.wait([task])

    async def _run(self) -> None:
        not_served: Optional[bool] = None
        try:
            for ip in self.ask_order():
                try:
                    answer = await self._fetch_nodes(ip)
                except Exception:
                    continue
                if answer is None:
                    continue
                if self.reached(ip):
                    self._release()
                if answer == "not-served":
                    not_served = True
                    break
                if answer:
                    not_served = False
                    if self.apply(answer):
                        self._release()
                    return
            loop = asyncio.get_running_loop()
            lookup = loop.run_in_executor(None, self._lookup, self.host)
            ips = await asyncio.wait_for(lookup, _nodes.CONNECT_TIMEOUT)
            if self.apply(ips):
                self._release()
        except Exception:
            pass  # discovery never fails a call; the next refresh tries again
        finally:
            self.refreshed(not_served)
