"""The router nodes behind the base host and their health: pure state, no I/O and no locking
(the route that owns them does both)."""

from __future__ import annotations

import json
import random
import re
from collections.abc import Sequence
from time import monotonic
from typing import Callable, Literal, Optional, Union

import httpx

STEADY_REFRESH = 30.0
URGENT_REFRESH = 5.0
ABSENCES_BEFORE_DROP = 3
BACKOFF = (5.0, 10.0, 20.0, 60.0)
"""Backoff of an ejection by consecutive-ejection streak; the last one repeats."""
BLACK_HOLE_WINDOW = 10.0
"""A timeout on a node that succeeded this recently is not a black hole."""
MAX_NODES = 64
"""Most entries of a `/nodes` answer that are kept."""
CONNECT_TIMEOUT = 5.0
"""Bounds every connect and, separately, every TLS handshake, and the DNS lookup of the router
nodes."""

_OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])"
_IPV4 = re.compile(rf"{_OCTET}(\.{_OCTET}){{3}}")

EjectReason = Literal["connect", "reset", "black-hole"]
NodesAnswer = Union[list[str], Literal["not-served"], None]
"""What a `/nodes` answer says: a list of nodes, that `/nodes` is not served, or nothing usable."""


def is_ipv4(value: object) -> bool:
    """Whether `value` is an IPv4 address in dotted-quad form, without leading zeros or
    whitespace."""
    return isinstance(value, str) and _IPV4.fullmatch(value) is not None


def _no_constant(name: str) -> None:
    raise ValueError(f"{name} is not JSON")


def read_nodes_answer(status: int, headers: httpx.Headers, body: bytes) -> NodesAnswer:
    """Reads a `/nodes` answer, untrusted input: `{"nodes":[{"ip":"…"}, …]}` with IPv4 entries
    only, duplicates folded, at most 64; the router's own `404` is `not-served`; anything else
    None."""
    if status == 404 and headers.get("X-DD-Answered-By") == "double-router":
        return "not-served"
    if status != 200:
        return None
    try:
        parsed = json.loads(body.decode("utf-8"), parse_constant=_no_constant)
    except ValueError:
        return None
    entries = parsed.get("nodes") if isinstance(parsed, dict) else None
    if not isinstance(entries, list):
        return None
    ips = [e.get("ip") for e in entries if isinstance(e, dict)]
    return list(dict.fromkeys(ip for ip in ips if isinstance(ip, str) and is_ipv4(ip)))[:MAX_NODES]


class NodeSet:
    """The current nodes: new IPs join at once, a known IP leaves after 3 answers without it,
    and the set is never emptied by an answer."""

    def __init__(self, ips: Sequence[str] = ()) -> None:
        self.ips: list[str] = list(dict.fromkeys(ips))
        self._absences: dict[str, int] = {}
        self.last_refresh: Optional[float] = None
        self.not_served = False

    def merge(self, answer: Sequence[str]) -> bool:
        """Merges a non-empty answer; an empty one changes nothing. Returns whether the set
        changed."""
        if not answer:
            return False
        nxt = list(dict.fromkeys(answer))
        for ip in nxt:
            self._absences.pop(ip, None)
        for ip in self.ips:
            if ip in nxt:
                continue
            missed = self._absences.get(ip, 0) + 1
            if missed >= ABSENCES_BEFORE_DROP:
                self._absences.pop(ip, None)
            else:
                self._absences[ip] = missed
                nxt.append(ip)
        changed = set(nxt) != set(self.ips)
        self.ips = nxt
        return changed

    def due(self, urgent: bool, now: float) -> bool:
        """Whether a refresh is due: every 30 s, every 5 s when `urgent` (unless `/nodes` is not
        served) or while the set is empty."""
        if self.last_refresh is None:
            return True
        # A router without /nodes gains nothing from being asked faster.
        fast = (urgent and not self.not_served) or not self.ips
        return now - self.last_refresh >= (URGENT_REFRESH if fast else STEADY_REFRESH)


class _Health:
    __slots__ = ("streak", "until", "reason", "last_success")

    def __init__(self) -> None:
        self.streak = 0
        self.until = 0.0
        self.reason: Optional[EjectReason] = None
        self.last_success: Optional[float] = None


def _fnv1a64(text: str) -> int:
    h = 0xCBF29CE484222325
    for b in text.encode("utf-8"):
        h = ((h ^ b) * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h


class Selector:
    """Orders router nodes for a call (rendezvous hashing per session, else random) and tracks
    their health. Times are seconds of `now`."""

    def __init__(
        self,
        current: Callable[[], Sequence[str]],
        now: Callable[[], float] = monotonic,
        shuffle: Callable[[list[str]], None] = random.shuffle,
    ) -> None:
        self._current = current
        self._now = now
        self._shuffle = shuffle
        self._health: dict[str, _Health] = {}

    def order(self, session_id: Optional[str]) -> list[str]:
        """The usable nodes, in the order a call tries them."""
        return self._sorted([ip for ip in self._current() if self._usable(ip)], session_id)

    def all(self, session_id: Optional[str]) -> list[str]:
        """Every node, ejected ones too."""
        return self._sorted(list(self._current()), session_id)

    def probeable(self, session_id: Optional[str]) -> list[str]:
        """Usable nodes and those ejected only for never being reached: none of them can have
        acted on a call."""
        ips = [
            ip for ip in self._current() if self._usable(ip) or self._get(ip).reason == "connect"
        ]
        return self._sorted(ips, session_id)

    def eject(self, ip: str, reason: EjectReason) -> bool:
        """Starts a backoff; returns False, changing nothing, inside one already running."""
        now = self._now()
        h = self._health.setdefault(ip, _Health())
        if h.until > now:
            return False
        h.streak += 1
        h.until = now + BACKOFF[min(h.streak, len(BACKOFF)) - 1]
        h.reason = reason
        return True

    def succeeded(self, ip: str) -> None:
        """Ends any backoff and resets the streak, also inside a running backoff."""
        h = self._health[ip] = _Health()
        h.last_success = self._now()

    def reachable(self, ip: str) -> bool:
        """The node answered `/nodes`: ends a `connect` ejection and resets its streak; other
        ejections stand. Not a success for `timed_out`. Returns True when it ended a running
        backoff."""
        h = self._health.get(ip)
        if h is None or h.reason != "connect":
            return False
        running = h.until > self._now()
        h.streak, h.until, h.reason = 0, 0.0, None
        return running

    def timed_out(self, ip: str) -> bool:
        """A call to the node timed out: ejects it as a black hole unless it succeeded in the
        last 10 s."""
        last = self._get(ip).last_success
        if last is not None and self._now() - last <= BLACK_HOLE_WINDOW:
            return False
        return self.eject(ip, "black-hole")

    def next_expiry(self) -> Optional[float]:
        """When the earliest running backoff ends, or None when none runs."""
        now = self._now()
        ends = [self._get(ip).until for ip in self._current()]
        return min((u for u in ends if u > now), default=None)

    def prune(self) -> None:
        """Drops the state of nodes no longer in the set."""
        live = set(self._current())
        for ip in [ip for ip in self._health if ip not in live]:
            del self._health[ip]

    def _get(self, ip: str) -> _Health:
        return self._health.get(ip) or _Health()

    def _usable(self, ip: str) -> bool:
        return self._get(ip).until <= self._now()

    def _sorted(self, ips: list[str], session_id: Optional[str]) -> list[str]:
        if session_id is None:
            self._shuffle(ips)
            return ips
        weights = {ip: _fnv1a64(f"{session_id}\0{ip}") for ip in ips}
        # Weight descending, ties by IP ascending: sort by IP, then stably by weight.
        return sorted(sorted(ips), key=lambda ip: weights[ip], reverse=True)
