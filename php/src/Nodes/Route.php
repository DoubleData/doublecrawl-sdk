<?php

declare(strict_types=1);

namespace DoubleCrawl\Nodes;

use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiUnavailableException;
use DoubleCrawl\Transport;

/**
 * Sends a fetch over the API servers: picks a node per send, fails over when a node was never reached, and
 * queues the call while none is usable. PHP runs one call at a time, so the node set is refreshed inline before
 * a send, asking one node with a short limit, and only when the call can spare that time.
 *
 * @internal
 */
final class Route
{
    /** The attempt floor: a send after the call's first needs this many seconds of its timeout left. */
    public const FLOOR = 90.0;
    /** Seconds that bound every fetch connect, the TLS handshake included. */
    public const CONNECT_TIMEOUT = 5;
    /** Seconds a refresh may spend asking a node for /nodes, connect included. */
    public const NODES_TIMEOUT = 2;
    /** The longest a call waits in the queue for a usable node. */
    public const QUEUE_WAIT = 10;
    /** Most calls of one client waiting in the queue; past it a call fails at once. */
    public const QUEUE_MAX = 1000;
    /** Keeps what follows a wait clear of the attempt floor by more than timer jitter. */
    public const FLOOR_MARGIN = 0.05;

    private const BELOW_FLOOR = 'less than 90 s of the call\'s timeout left';

    private readonly bool $fixed;
    private readonly NodeSet $nodes;
    private readonly Selector $selector;
    /** @var \Closure(string): (list<string>|string|null) */
    private readonly \Closure $askNodes;
    /** @var \Closure(string): list<string> */
    private readonly \Closure $lookup;
    /** @var \Closure(): float */
    private readonly \Closure $now;
    /** @var \Closure(float): void */
    private readonly \Closure $sleep;
    /** Counts set changes and ended backoffs: either releases the queue. */
    private int $generation = 0;
    private int $waiting = 0;

    /**
     * @param string $host the base URL's host, resolved for its A records
     * @param ?list<string> $fixed a fixed set (the `nodes` option): no discovery
     * @param callable(string): (list<string>|string|null) $askNodes asks one node for /nodes; returns what
     *     NodeSet::readAnswer() returns, or throws ApiConnectionException
     * @param ?callable(string): list<string> $lookup the host's A records
     * @param ?callable(): float $now monotonic seconds
     * @param ?callable(float): void $sleep
     */
    public function __construct(
        private readonly string $host,
        ?array $fixed,
        callable $askNodes,
        ?callable $lookup = null,
        ?callable $now = null,
        ?callable $sleep = null,
    ) {
        $this->fixed = $fixed !== null;
        $this->nodes = new NodeSet($fixed ?? []);
        $this->askNodes = $askNodes(...);
        $this->lookup = ($lookup ?? self::lookup(...))(...);
        $this->now = ($now ?? Transport::now(...))(...);
        $this->sleep = ($sleep ?? Transport::sleep(...))(...);
        $this->selector = new Selector($this->nodes->ips(...), $this->now);
    }

    /**
     * Sends through the nodes in order, passing each node's IP to $attempt; by hostname (null) while no node is known.
     *
     * @template T
     *
     * @param float $deadline when the whole call ends, in seconds of the route's clock
     * @param bool $firstSend whether this is the call's first send, which is exempt from the attempt floor
     * @param ?\Throwable $previous the error the retry policy sends again after: the cause of an unavailable
     *     before any node was tried
     * @param callable(?string): T $attempt sends once; throws ApiConnectionException
     *
     * @return T
     *
     * @throws ApiUnavailableException when no node was usable
     */
    public function send(?string $sessionId, float $deadline, bool $firstSend, ?\Throwable $previous, callable $attempt): mixed
    {
        $this->refresh($deadline);
        // Discovery never fails a call: with no node known, by hostname.
        if ($this->nodes->ips() === []) {
            return $attempt(null);
        }
        $order = $this->selector->order($sessionId);
        $exempt = $firstSend;
        $last = $previous;
        while (true) {
            foreach ($order as $ip) {
                if (!$exempt && $deadline - ($this->now)() < self::FLOOR) {
                    throw $this->unavailable(self::BELOW_FLOOR, $last);
                }
                $exempt = false;
                try {
                    $out = $attempt($ip);
                } catch (ApiConnectionException $e) {
                    $failure = Transport::failure($e);
                    if ($failure !== 'connect') {
                        if ($failure === 'reset') {
                            $this->selector->eject($ip, 'reset');
                        } elseif ($failure === 'timeout') {
                            $this->selector->timedOut($ip);
                        }
                        throw $e;
                    }
                    $this->selector->eject($ip, 'connect');
                    // Never reached: the next node gets the same request, nothing of it was seen.
                    $last = $e;
                    continue;
                }
                $this->selector->succeeded($ip);

                return $out;
            }
            // A send after a wait is never the call's first: the floor applies.
            $exempt = false;
            $order = $this->wait($sessionId, $deadline, $last);
        }
    }

    /**
     * The host's A records, asked of DNS (not the hosts file). The system resolver's own time limits apply.
     *
     * @return list<string>
     */
    public static function lookup(string $host): array
    {
        $ips = [];
        foreach (@dns_get_record($host, DNS_A) ?: [] as $record) {
            $ip = $record['ip'] ?? null;
            if (NodeSet::isIpv4($ip)) {
                $ips[$ip] = $ip;
            }
        }

        return array_values($ips);
    }

    /**
     * Waits for a backoff to end, the set to change or a node to answer /nodes, then returns every node. A wait
     * that runs out with the floor left returns the nodes that never acted on a call; otherwise unavailable.
     *
     * @return list<string>
     */
    private function wait(?string $sessionId, float $deadline, ?\Throwable $last): array
    {
        $now = ($this->now)();
        $ends = min($now + self::QUEUE_WAIT, $deadline - self::FLOOR - self::FLOOR_MARGIN);
        if ($ends <= $now) {
            throw $this->unavailable(self::BELOW_FLOOR, $last);
        }
        if ($this->waiting >= self::QUEUE_MAX) {
            throw $this->unavailable(self::QUEUE_MAX . ' calls already wait for one', $last);
        }
        $this->waiting++;
        try {
            $generation = $this->generation;
            while (true) {
                $this->refresh($deadline);
                if ($this->generation !== $generation || $this->selector->order(null) !== []) {
                    return $this->selector->all($sessionId);
                }
                $now = ($this->now)();
                if ($now >= $ends) {
                    break;
                }
                $wake = min($ends, $this->selector->nextExpiry() ?? $ends);
                $due = $this->nodes->dueAt(true);
                ($this->sleep)(($due > $now ? min($wake, $due) : $wake) - $now);
            }
        } finally {
            $this->waiting--;
        }
        if ($deadline - ($this->now)() >= self::FLOOR) {
            $probe = $this->selector->probeable($sessionId);
            if ($probe !== []) {
                return $probe;
            }
        }
        throw $this->unavailable('none came back while the call waited', $last);
    }

    /**
     * Refreshes the node set when due: the first call reads DNS; later ones ask one node for /nodes (a usable one
     * first), falling back to DNS when it gives no list and the floor and 2 s are still left. Skipped while less
     * than the floor and the ask's 2 s are left of the call, until a later call. Discovery never fails a call:
     * errors leave the set as it was.
     */
    private function refresh(float $deadline): void
    {
        if ($this->fixed) {
            return;
        }
        $now = ($this->now)();
        if ($this->nodes->lastRefresh !== null) {
            $urgent = $this->selector->nextExpiry() !== null || $this->waiting > 0;
            if ($now < $this->nodes->dueAt($urgent) || $deadline - $now < self::FLOOR + self::NODES_TIMEOUT) {
                return;
            }
            $usable = $this->selector->order(null);
            $ips = $this->nodes->ips();
            $ip = current(array_intersect($ips, $usable)) ?: ($ips[0] ?? null);
            if ($ip !== null && ($this->ask($ip) || $deadline - ($this->now)() < self::FLOOR + self::NODES_TIMEOUT)) {
                // A list answered; or the ask used the call's spare time, and DNS waits for the next due refresh.
                $this->nodes->lastRefresh = ($this->now)();

                return;
            }
        }
        $this->apply(($this->lookup)($this->host));
        $this->nodes->lastRefresh = ($this->now)();
    }

    /** Asks $ip for /nodes; true when its list became the set's source. */
    private function ask(string $ip): bool
    {
        try {
            $answer = ($this->askNodes)($ip);
        } catch (ApiConnectionException) {
            return false;
        }
        if ($answer === null) {
            return false;
        }
        // A node that answers is reachable: its connect ejection ends, and queued calls may go.
        if ($this->selector->reachable($ip)) {
            $this->generation++;
        }
        $this->nodes->notServed = $answer === NodeSet::NOT_SERVED;
        if (!is_array($answer) || $answer === []) {
            return false;
        }
        $this->apply($answer);

        return true;
    }

    /** @param list<string> $ips */
    private function apply(array $ips): void
    {
        if ($this->nodes->merge($ips)) {
            $this->selector->prune();
            $this->generation++;
        }
    }

    private function unavailable(string $why, ?\Throwable $last): ApiUnavailableException
    {
        return new ApiUnavailableException('could not connect to ' . $this->host . ': ' . $why . '; retry later', null, $last);
    }
}
