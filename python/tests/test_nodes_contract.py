"""Replays every case of `contract/nodes.json`: rendezvous order, `/nodes` answers, merge and
health, with the clock injected."""

from __future__ import annotations

import json
from typing import Any

import httpx
import pytest

from doublecrawl import _nodes, _route
from doublecrawl._nodes import NodeSet, Selector, read_nodes_answer

from .conftest import CONTRACT, needs_contract

needs_contract()
C: dict[str, Any] = json.loads((CONTRACT / "nodes.json").read_text())


def named(cases: list[dict[str, Any]]) -> pytest.MarkDecorator:
    return pytest.mark.parametrize("case", cases, ids=[c["name"] for c in cases])


def test_constants() -> None:
    k = C["constants"]
    assert k["steadyRefreshMs"] == _nodes.STEADY_REFRESH * 1000
    assert k["urgentRefreshMs"] == _nodes.URGENT_REFRESH * 1000
    assert k["absencesBeforeDrop"] == _nodes.ABSENCES_BEFORE_DROP
    assert k["backoffMs"] == [b * 1000 for b in _nodes.BACKOFF]
    assert k["blackHoleWindowMs"] == _nodes.BLACK_HOLE_WINDOW * 1000
    assert k["queueWaitMs"] == _route.QUEUE_WAIT * 1000
    assert k["queueMax"] == _route.QUEUE_MAX
    assert k["nodesTimeoutMs"] == _route.NODES_TIMEOUT * 1000
    assert k["nodesConnectTimeoutMs"] == _route.NODES_CONNECT_TIMEOUT * 1000
    assert k["connectTimeoutMs"] == _nodes.CONNECT_TIMEOUT * 1000
    assert k["maxNodes"] == _nodes.MAX_NODES
    assert k["floorMarginMs"] == round(_route.FLOOR_MARGIN * 1000)


@named(C["rendezvous"])
def test_rendezvous(case: dict[str, Any]) -> None:
    assert Selector(lambda: case["ips"]).order(case["sessionId"]) == case["order"]


@named(C["answers"])
def test_answer(case: dict[str, Any]) -> None:
    got = read_nodes_answer(case["status"], httpx.Headers(case["headers"]), case["body"].encode())
    result = case["result"]
    want = result["nodes"] if "nodes" in result else "not-served" if "notServed" in result else None
    assert got == want


@named(C["merge"])
def test_merge(case: dict[str, Any]) -> None:
    nodes = NodeSet(case["start"])
    sets = []
    for answer in case["answers"]:
        nodes.merge(answer)
        sets.append(sorted(nodes.ips))
    assert sets == case["sets"]


@named(C["health"])
def test_health(case: dict[str, Any]) -> None:
    ips = case["ips"]
    now = 0.0
    selector = Selector(lambda: ips, now=lambda: now)
    for e in case["events"]:
        now = e["at"] / 1000
        where = f"at {e['at']} {e['op']}"
        op = e["op"]
        if op == "eject":
            assert selector.eject(e["ip"], e["reason"]) == e["returns"], where
        elif op == "success":
            selector.succeeded(e["ip"])
        elif op == "timeout":
            assert selector.timed_out(e["ip"]) == e["returns"], where
        elif op == "reachable":
            assert selector.reachable(e["ip"]) == e["returns"], where
        elif op == "prune":
            ips = e["ips"]
            selector.prune()
        else:
            assert sorted(selector.order(None)) == e["usable"], where
            expiry = selector.next_expiry()
            assert (None if expiry is None else round(expiry * 1000)) == e["nextExpiry"], where
