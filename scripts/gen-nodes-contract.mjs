#!/usr/bin/env node
// Writes contract/nodes.json: router-node discovery, ordering and health cases every SDK replays.
// Expected values come from the small reference model below; edit the inputs, re-run, commit.
//   node scripts/gen-nodes-contract.mjs
import { writeFileSync } from "node:fs";

const C = {
  steadyRefreshMs: 30000, urgentRefreshMs: 5000, absencesBeforeDrop: 3,
  backoffMs: [5000, 10000, 20000, 60000], blackHoleWindowMs: 10000, queueWaitMs: 10000,
  queueMax: 1000, nodesTimeoutMs: 5000, nodesConnectTimeoutMs: 2000, connectTimeoutMs: 5000,
  maxNodes: 64, floorMarginMs: 50,
};

// IPs compare as strings (code-unit order), everywhere: rendezvous ties, merge results, `usable`.
const byIp = (a, b) => (a < b ? -1 : a > b ? 1 : 0);

// --- rendezvous ---------------------------------------------------------------------------------

function fnv1a64(text) {
  let h = 0xcbf29ce484222325n;
  for (const b of new TextEncoder().encode(text)) h = ((h ^ BigInt(b)) * 0x100000001b3n) & 0xffffffffffffffffn;
  return h;
}
for (const [s, hex] of [["", "cbf29ce484222325"], ["a", "af63dc4c8601ec8c"], ["foobar", "85944171f73967e8"]]) {
  const got = fnv1a64(s).toString(16).padStart(16, "0");
  if (got !== hex) throw new Error(`fnv1a64(${JSON.stringify(s)}) = ${got}, want ${hex}`);
}

function rendezvous(sessionId, ips) {
  return ips
    .map((ip) => ({ ip, w: fnv1a64(`${sessionId}\u0000${ip}`) }))
    .sort((a, b) => (a.w === b.w ? byIp(a.ip, b.ip) : a.w > b.w ? -1 : 1))
    .map((x) => x.ip);
}

const IPS8 = ["10.0.0.1", "10.0.0.2", "10.0.0.10", "10.0.0.20", "192.168.1.5", "172.16.0.9", "8.8.8.8", "100.64.0.1"];
const rendezvousInputs = [
  ["one ip, ascii session", "abc", IPS8.slice(0, 1)],
  ["one ip, empty session", "", IPS8.slice(0, 1)],
  ["two ips, ascii session", "abc", IPS8.slice(0, 2)],
  ["two ips, other ascii session", "session-42", IPS8.slice(0, 2)],
  ["two ips, empty session", "", IPS8.slice(0, 2)],
  ["three ips, ascii session", "abc", IPS8.slice(0, 3)],
  ["three ips, polish session", "sesja-żółć", IPS8.slice(0, 3)],
  ["three ips, cjk session", "会话", IPS8.slice(0, 3)],
  ["three ips, empty session", "", IPS8.slice(0, 3)],
  ["eight ips, ascii session", "abc", IPS8],
  ["eight ips, other ascii session", "session-42", IPS8],
  ["eight ips, uuid session", "3f2b8c1e-9d4a-4e7b-a1c2-5f6e7d8c9b0a", IPS8],
  ["eight ips, empty session", "", IPS8],
  ["eight ips, polish session", "sesja-żółć", IPS8],
  ["eight ips, cjk session", "会话", IPS8],
  ["eight ips, input order reversed", "abc", [...IPS8].reverse()],
];
const rendezvousCases = rendezvousInputs.map(([name, sessionId, ips]) => ({ name, sessionId, ips, order: rendezvous(sessionId, ips) }));

// --- /nodes answers -----------------------------------------------------------------------------

const IPV4 = /^(25[0-5]|2[0-4]\d|1\d\d|[1-9]\d|\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]\d|\d)){3}$/;
const isIpv4 = (s) => typeof s === "string" && IPV4.test(s);

// Order of work: drop invalid entries, fold duplicates (first kept), then keep the first maxNodes.
function readAnswer(status, headers, body) {
  const answeredBy = headers.find(([k]) => k.toLowerCase() === "x-dd-answered-by")?.[1];
  if (status === 404 && answeredBy === "double-router") return { notServed: true };
  if (status !== 200) return { invalid: true };
  let v;
  try { v = JSON.parse(body); } catch { return { invalid: true }; }
  const list = v !== null && typeof v === "object" && !Array.isArray(v) ? v.nodes : undefined;
  if (!Array.isArray(list)) return { invalid: true };
  const nodes = [];
  for (const e of list) {
    const ip = e !== null && typeof e === "object" && !Array.isArray(e) ? e.ip : undefined;
    if (isIpv4(ip) && !nodes.includes(ip)) nodes.push(ip);
  }
  return { nodes: nodes.slice(0, C.maxNodes) };
}

const json = (ips) => JSON.stringify({ nodes: ips.map((ip) => ({ ip })) });
const CT = [["Content-Type", "application/json"]];
const range = (n, f) => Array.from({ length: n }, (_, i) => f(i));
const answerInputs = [
  ["valid list", 200, CT, json(["10.0.0.1", "10.0.0.2", "10.0.0.3"])],
  ["name present, ignored", 200, CT, JSON.stringify({ nodes: [{ name: "r1", ip: "10.0.0.1" }, { name: "r2", ip: "10.0.0.2" }] })],
  ["unknown fields ignored", 200, CT, JSON.stringify({ nodes: [{ ip: "10.0.0.1", zone: "a", weight: 3 }], extra: true })],
  ["empty list", 200, CT, json([])],
  ["top-level array", 200, CT, "[]"],
  ["top-level null", 200, CT, "null"],
  ["missing nodes", 200, CT, "{}"],
  ["nodes is an object", 200, CT, JSON.stringify({ nodes: { ip: "10.0.0.1" } })],
  ["nodes is null", 200, CT, JSON.stringify({ nodes: null })],
  ["entry without ip dropped", 200, CT, JSON.stringify({ nodes: [{ name: "r1" }, { ip: "10.0.0.2" }] })],
  ["entry not an object dropped", 200, CT, JSON.stringify({ nodes: ["10.0.0.1", null, 7, [], { ip: "10.0.0.2" }] })],
  ["ip not a string dropped", 200, CT, JSON.stringify({ nodes: [{ ip: 167772161 }, { ip: null }, { ip: "10.0.0.2" }] })],
  ["ipv6 dropped", 200, CT, json(["::1", "2001:db8::1", "::ffff:10.0.0.1", "10.0.0.2"])],
  ["octet over 255 dropped", 200, CT, json(["10.0.0.256", "10.0.0.2"])],
  ["leading zero dropped", 200, CT, json(["01.2.3.4", "1.2.3.04", "1.2.3.4"])],
  ["whitespace dropped", 200, CT, json([" 1.2.3.4", "1.2.3.4 ", "1.2.3.4\n", "10.0.0.2"])],
  ["not dotted quad dropped", 200, CT, json(["1.2.3", "1.2.3.4.5", "1.2.3.", "", "localhost", "+1.2.3.4", "1.2.3.4/32", "10.0.0.2"])],
  ["zeros and edges kept", 200, CT, json(["0.0.0.0", "255.255.255.255", "10.0.0.0"])],
  ["only invalid entries", 200, CT, json(["::1", "10.0.0.256"])],
  ["70 entries, first 64 kept", 200, CT, json(range(70, (i) => `10.0.${Math.floor(i / 10)}.${i % 10 + 1}`))],
  ["duplicates folded, first order kept", 200, CT, json(["10.0.0.2", "10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.1"])],
  ["duplicates folded before the 64 cap", 200, CT, json(["10.1.0.1", "10.1.0.1", "10.1.0.1", ...range(64, (i) => `10.2.${Math.floor(i / 10)}.${i % 10 + 1}`)])],
  ["invalid entries do not count toward the 64 cap", 200, CT, json([...range(10, () => "::1"), ...range(64, (i) => `10.3.${Math.floor(i / 10)}.${i % 10 + 1}`)])],
  ["malformed json", 200, CT, '{"nodes":[{"ip":"10.0.0.1"}'],
  ["empty body", 200, CT, ""],
  ["404 from double-router", 404, [["X-DD-Answered-By", "double-router"]], '{"error":"not found"}'],
  ["404 from double-router, header name lowercase", 404, [["x-dd-answered-by", "double-router"]], ""],
  ["404 without the header", 404, [], "not found"],
  ["404 from another service", 404, [["X-DD-Answered-By", "something-else"]], "not found"],
  ["200 with the router header is still a list", 200, [...CT, ["X-DD-Answered-By", "double-router"]], json(["10.0.0.1"])],
  ["500", 500, CT, json(["10.0.0.1"])],
  ["502", 502, [], "bad gateway"],
  ["204", 204, [], ""],
];
const answerCases = answerInputs.map(([name, status, headers, body]) => ({ name, status, headers, body, result: readAnswer(status, headers, body) }));

// --- merge --------------------------------------------------------------------------------------

// `answers` are already-read lists (see answers). Result sets are listed in IP order.
function merge(start, answers) {
  let set = [...start];
  const absences = new Map();
  return answers.map((answer) => {
    if (answer.length > 0) {
      const next = [...answer];
      for (const ip of answer) absences.delete(ip);
      for (const ip of set) {
        if (answer.includes(ip)) continue;
        const missed = (absences.get(ip) ?? 0) + 1;
        if (missed >= C.absencesBeforeDrop) absences.delete(ip);
        else { absences.set(ip, missed); next.push(ip); }
      }
      set = next;
    }
    return [...set].sort(byIp);
  });
}

const A = "10.0.0.1", B = "10.0.0.2", D = "10.0.0.10", E = "10.0.0.3";
const mergeInputs = [
  ["new ips join at once", [A], [[A, B, D]]],
  ["leaves only after 3 consecutive absences", [A, B], [[A], [A], [A], [A]]],
  ["reappearance resets the count", [A, B], [[A], [A], [A, B], [A], [A], [A]]],
  ["empty answer changes nothing and is not an absence", [A, B], [[A], [], [A], [], [], [A], [A]]],
  ["set never empties", [A], [[], [], [], []]],
  ["whole set replaced: old ips stay until their 3rd absence", [A, B], [[D, E], [D, E], [D, E]]],
  ["result in ip string order", [E], [[D, B, A], [B]]],
  ["dropped ip that comes back joins at once", [A, B], [[A], [A], [A], [A, B]]],
];
const mergeCases = mergeInputs.map(([name, start, answers]) => ({ name, start, answers, sets: merge(start, answers) }));

// --- health -------------------------------------------------------------------------------------

function runHealth(ips, events) {
  let set = [...ips];
  const health = new Map(); // ip -> { streak, until, reason?, lastSuccess? }
  const usable = (ip, now) => (health.get(ip)?.until ?? 0) <= now;
  const eject = (ip, reason, now) => {
    const h = health.get(ip);
    if (h && h.until > now) return false;
    const streak = (h?.streak ?? 0) + 1;
    health.set(ip, { ...h, streak, until: now + C.backoffMs[Math.min(streak, C.backoffMs.length) - 1], reason });
    return true;
  };
  let last = 0;
  return events.map((e) => {
    const { at: now } = e;
    if (now < last) throw new Error(`events go back in time at ${now}`);
    last = now;
    switch (e.op) {
      case "eject": return { ...e, returns: eject(e.ip, e.reason, now) };
      case "success": health.set(e.ip, { streak: 0, until: 0, lastSuccess: now }); return e;
      case "timeout": {
        const last = health.get(e.ip)?.lastSuccess;
        if (last !== undefined && now - last <= C.blackHoleWindowMs) return { ...e, returns: false };
        return { ...e, returns: eject(e.ip, "black-hole", now) };
      }
      case "reachable": {
        const h = health.get(e.ip);
        if (h?.reason !== "connect") return { ...e, returns: false };
        health.set(e.ip, { ...h, streak: 0, until: 0, reason: undefined });
        return { ...e, returns: h.until > now };
      }
      case "prune":
        set = [...e.ips];
        for (const ip of health.keys()) if (!set.includes(ip)) health.delete(ip);
        return e;
      case "check": {
        const untils = set.map((ip) => health.get(ip)?.until ?? 0).filter((u) => u > now);
        return { ...e, usable: set.filter((ip) => usable(ip, now)).sort(byIp), nextExpiry: untils.length ? Math.min(...untils) : null };
      }
      default: throw new Error(`unknown op ${e.op}`);
    }
  });
}

const ej = (at, ip, reason) => ({ at, op: "eject", ip, reason });
const ok = (at, ip) => ({ at, op: "success", ip });
const to = (at, ip) => ({ at, op: "timeout", ip });
const re = (at, ip) => ({ at, op: "reachable", ip });
const ck = (at) => ({ at, op: "check" });
const healthInputs = [
  ["fresh set: all usable, nothing ejected", [A, B, D], [ck(0)]],
  ["backoff 5, 10, 20, 60, 60 s by streak", [A, B], [
    ej(0, A, "connect"), ck(0), ck(4999), ck(5000),
    ej(5000, A, "connect"), ck(14999), ck(15000),
    ej(15000, A, "connect"), ck(34999), ck(35000),
    ej(35000, A, "connect"), ck(94999), ck(95000),
    ej(95000, A, "connect"), ck(154999), ck(155000)]],
  ["ejection inside a running backoff returns false and does not escalate", [A], [
    ej(0, A, "connect"), ej(1000, A, "reset"), ej(4999, A, "black-hole"), ck(4999), ck(5000),
    ej(5000, A, "connect"), ck(5000)]],
  ["success resets the streak", [A], [
    ej(0, A, "connect"), ej(5000, A, "connect"), ok(15000, A), ej(16000, A, "reset"), ck(16000), ck(21000)]],
  ["late success inside a backoff ends it and resets the streak", [A, B], [
    ej(0, A, "reset"), ej(5000, A, "reset"), ok(6000, A), ck(6000), ej(7000, A, "reset"), ck(7000)]],
  ["reachable ends a running connect ejection", [A, B], [
    ej(0, A, "connect"), ej(0, B, "connect"), re(1000, A), ck(1000), ej(2000, A, "connect"), ck(2000), ck(5000)]],
  ["reachable never ends reset or black-hole", [A, B], [
    ej(0, A, "reset"), to(0, B), re(1000, A), re(1000, B), ck(1000)]],
  ["reachable after a connect backoff ran out returns false but resets the streak", [A], [
    ej(0, A, "connect"), ej(5000, A, "connect"), re(20000, A), ej(21000, A, "connect"), ck(21000)]],
  ["reachable on a node never ejected returns false", [A], [re(0, A), ck(0)]],
  ["reachable does not count as a success for timeout", [A], [
    ej(0, A, "connect"), re(1000, A), to(2000, A), ck(2000)]],
  ["timeout without any success ejects as black-hole", [A, B], [to(0, A), ck(0), re(1000, A), ck(1000)]],
  ["timeout 9 999 ms after a success: not ejected", [A], [ok(0, A), to(9999, A), ck(9999)]],
  ["timeout exactly 10 000 ms after a success: not ejected", [A], [ok(0, A), to(10000, A), ck(10000)]],
  ["timeout 10 001 ms after a success: ejected", [A], [ok(0, A), to(10001, A), ck(10001)]],
  ["timeout inside a running backoff returns false", [A], [ej(0, A, "connect"), to(1000, A), ck(1000), ck(5000)]],
  ["nextExpiry is the earliest running backoff end", [A, B, D], [
    ej(0, A, "connect"), ej(0, A, "connect"), ej(1000, B, "reset"), ck(2000), ej(5000, A, "connect"), ck(5000), ck(6000), ck(15000)]],
  ["ip leaving the set drops its state; the others keep theirs", [A, B], [
    ej(0, A, "connect"), ej(0, B, "reset"), ej(5000, A, "connect"), ej(5000, B, "reset"),
    { at: 6000, op: "prune", ips: [B] }, ck(6000),
    { at: 7000, op: "prune", ips: [A, B] }, ck(7000), ej(7000, A, "connect"), ck(7000)]],
  ["usable listed in ip string order", ["10.0.0.9", D, B, A], [ej(0, B, "connect"), ck(0)]],
];
const healthCases = healthInputs.map(([name, ips, events]) => ({ name, ips, events: runHealth(ips, events) }));

// --- scenarios ----------------------------------------------------------------------------------

const scenarios = [
  ["S1", "session pins a node", "a session id and three usable nodes", "every call goes to the rendezvous-first usable node"],
  ["S2", "refused connect fails over", "the first node refuses the connection", "the call is sent to the next node with the same request id; the first node is ejected `connect`"],
  ["S3", "connect timeout fails over", "the first node does not complete the connect within 5 s", "the call is sent to the next node; the first node is ejected `connect`"],
  ["S4", "TLS handshake failure fails over", "the first node fails the TLS handshake", "the call is sent to the next node; the first node is ejected `connect`"],
  ["S5", "reset goes to the retry policy", "the connection to the first node is reset after the request was written", "the node is ejected `reset`; no failover; the error goes to the retry policy"],
  ["S6", "read timeout and the black-hole window", "a read timeout on a node with no success in the last 10 s; then a read timeout on a node that succeeded 9 s before", "the first node is ejected `black-hole`; the second is not ejected; both errors go to the retry policy"],
  ["S7", "any HTTP answer is a success for health", "a node answers 200 for the target, another answers 502 from the router", "both answers are returned as today and both nodes count as succeeded"],
  ["S8", "all nodes failed: queue until a backoff ends", "every node refuses the connection", "the call waits in the queue, is released when the first backoff ends, and is sent"],
  ["S9", "queue full", "1 000 calls already wait in the queue", "the next call that needs the queue fails `unavailable` at once"],
  ["S10", "wait runs out, connect-ejected nodes tried again", "every node is ejected `connect`; the 10 s wait runs out with at least the floor left", "the nodes ejected for `connect` are tried once more and the call succeeds"],
  ["S11", "wait cannot start", "every node failed and less than floor + 50 ms of the deadline is left", "the call fails `unavailable` with the last node error as cause"],
  ["S12", "DNS gives nothing", "the base host resolves to no A record", "calls go by hostname; DNS is read again every 5 s while the set is empty"],
  ["S13", "/nodes not served", "`GET /nodes` answers 404 with `X-DD-Answered-By: double-router`", "DNS stays the source; refresh every 30 s"],
  ["S14", "/nodes becomes the source", "`GET /nodes` answers a list", "the list becomes the source; later refreshes merge into the set"],
  ["S15", "/nodes answer ends a connect ejection", "a node ejected `connect` answers `GET /nodes` while calls are queued", "its ejection ends and the queued calls are released"],
  ["S16", "no failover under the floor", "a later send fails `connect` with less than the floor left (the call's first send is exempt)", "no failover starts; the error goes to the retry policy"],
  ["S17", "when routing applies", "a proxy is configured; `nodes: []`; `nodes` set with an `http` base URL", "by hostname; by hostname; routed to the given nodes"],
  ["S18", "a retry is a new send", "`maxRetries` > 0 and the first send ends in `reset`", "the retry is a new send with its own failover"],
].map(([id, name, given, expect]) => ({ id, name, given, expect }));

const out = { version: 1, constants: C, rendezvous: rendezvousCases, answers: answerCases, merge: mergeCases, health: healthCases, scenarios };
writeFileSync(new URL("../contract/nodes.json", import.meta.url), `${JSON.stringify(out, null, 2)}\n`);
