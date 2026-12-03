<?php

declare(strict_types=1);

namespace DoubleCrawl\Nodes;

use DoubleCrawl\Transport;

/**
 * Orders router nodes for a call (rendezvous hashing per session, else random) and tracks their health. Times
 * are seconds of the clock it is given.
 *
 * @internal
 */
final class Selector
{
    /** Backoff of an ejection by consecutive-ejection streak; the last one repeats. */
    public const BACKOFF = [5, 10, 20, 60];
    /** A timeout on a node that succeeded this recently is not a black hole. */
    public const BLACK_HOLE_WINDOW = 10;

    /** @var \Closure(): list<string> */
    private readonly \Closure $current;
    /** @var \Closure(): float */
    private readonly \Closure $now;
    /** @var array<string, array{streak: int, until: float, reason: ?string, lastSuccess: ?float}> */
    private array $health = [];

    /**
     * @param callable(): list<string> $current the current node IPs
     * @param ?callable(): float $now the clock, monotonic seconds
     */
    public function __construct(callable $current, ?callable $now = null)
    {
        $this->current = $current(...);
        $this->now = ($now ?? Transport::now(...))(...);
    }

    /**
     * The usable nodes, in the order a call tries them.
     *
     * @return list<string>
     */
    public function order(?string $sessionId): array
    {
        return self::sorted(array_values(array_filter(($this->current)(), $this->usable(...))), $sessionId);
    }

    /**
     * Every node, ejected ones too.
     *
     * @return list<string>
     */
    public function all(?string $sessionId): array
    {
        return self::sorted(($this->current)(), $sessionId);
    }

    /**
     * Usable nodes and those ejected only for never being reached: none of them can have acted on a call.
     *
     * @return list<string>
     */
    public function probeable(?string $sessionId): array
    {
        $probeable = array_filter(($this->current)(), fn(string $ip): bool => $this->usable($ip) || $this->health($ip)['reason'] === 'connect');

        return self::sorted(array_values($probeable), $sessionId);
    }

    /**
     * Starts a backoff.
     *
     * @param string $reason `connect`, `reset` or `black-hole`
     *
     * @return bool false, changing nothing, inside a backoff already running
     */
    public function eject(string $ip, string $reason): bool
    {
        $now = ($this->now)();
        $h = $this->health($ip);
        if ($h['until'] > $now) {
            return false;
        }
        $h['streak']++;
        $h['until'] = $now + self::BACKOFF[min($h['streak'], count(self::BACKOFF)) - 1];
        $h['reason'] = $reason;
        $this->health[$ip] = $h;

        return true;
    }

    /** Ends any backoff and resets the streak, also inside a running backoff. */
    public function succeeded(string $ip): void
    {
        $this->health[$ip] = ['streak' => 0, 'until' => 0.0, 'reason' => null, 'lastSuccess' => ($this->now)()];
    }

    /**
     * The node answered /nodes: ends a `connect` ejection and resets its streak; other ejections stand. Not a
     * success for timedOut().
     *
     * @return bool whether it ended a running backoff
     */
    public function reachable(string $ip): bool
    {
        $h = $this->health($ip);
        if ($h['reason'] !== 'connect') {
            return false;
        }
        $running = $h['until'] > ($this->now)();
        $this->health[$ip] = ['streak' => 0, 'until' => 0.0, 'reason' => null, 'lastSuccess' => $h['lastSuccess']];

        return $running;
    }

    /**
     * A call to the node timed out: ejects it as a black hole unless it succeeded in the last 10 s.
     *
     * @return bool whether it was ejected
     */
    public function timedOut(string $ip): bool
    {
        $last = $this->health($ip)['lastSuccess'];
        if ($last !== null && ($this->now)() - $last <= self::BLACK_HOLE_WINDOW) {
            return false;
        }

        return $this->eject($ip, 'black-hole');
    }

    /** When the earliest running backoff ends, null when none runs. */
    public function nextExpiry(): ?float
    {
        $now = ($this->now)();
        $ends = array_filter(array_map(fn(string $ip): float => $this->health($ip)['until'], ($this->current)()), fn(float $until): bool => $until > $now);

        return $ends === [] ? null : min($ends);
    }

    /** Drops the state of nodes no longer in the set. */
    public function prune(): void
    {
        $this->health = array_intersect_key($this->health, array_flip(($this->current)()));
    }

    private function usable(string $ip): bool
    {
        return $this->health($ip)['until'] <= ($this->now)();
    }

    /** @return array{streak: int, until: float, reason: ?string, lastSuccess: ?float} */
    private function health(string $ip): array
    {
        return $this->health[$ip] ?? ['streak' => 0, 'until' => 0.0, 'reason' => null, 'lastSuccess' => null];
    }

    /**
     * By rendezvous weight for a session (weight descending, ties by IP ascending), else in random order.
     *
     * @param list<string> $ips
     *
     * @return list<string>
     */
    private static function sorted(array $ips, ?string $sessionId): array
    {
        if ($sessionId === null) {
            shuffle($ips);

            return $ips;
        }
        $weights = [];
        foreach ($ips as $ip) {
            $weights[$ip] = self::fnv1a64($sessionId . "\0" . $ip);
        }
        usort($ips, fn(string $a, string $b): int => strcmp($weights[$b], $weights[$a]) ?: strcmp($a, $b));

        return $ips;
    }

    /**
     * FNV-1a 64-bit as 16 hex digits, so that comparing two as strings compares them as unsigned numbers. PHP's
     * integers are signed and overflow to float, so the hash is kept in two 32-bit halves: the prime is
     * 2^40 + 0x1b3, and of the 2^40 part only the low 24 bits of the low half reach the high half.
     */
    private static function fnv1a64(string $bytes): string
    {
        [$hi, $lo] = [0xcbf29ce4, 0x84222325];
        for ($i = 0, $n = strlen($bytes); $i < $n; $i++) {
            $lo ^= ord($bytes[$i]);
            $product = $lo * 0x1b3;
            $hi = ($hi * 0x1b3 + ($product >> 32) + ($lo << 8)) & 0xffffffff;
            $lo = $product & 0xffffffff;
        }

        return sprintf('%08x%08x', $hi, $lo);
    }
}
