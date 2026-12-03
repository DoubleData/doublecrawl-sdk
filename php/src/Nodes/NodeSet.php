<?php

declare(strict_types=1);

namespace DoubleCrawl\Nodes;

use Psr\Http\Message\ResponseInterface;

/**
 * The current API servers: new IPs join at once, a known IP leaves after 3 answers without it, and an answer
 * never empties the set.
 *
 * @internal
 */
final class NodeSet
{
    public const STEADY_REFRESH = 30;
    public const URGENT_REFRESH = 5;
    public const ABSENCES_BEFORE_DROP = 3;
    /** Most entries of a /nodes answer that are kept. */
    public const MAX_NODES = 64;
    /** What readAnswer() gives for the service's own 404: it does not serve /nodes. */
    public const NOT_SERVED = 'not served';

    private const OCTET = '(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])';

    /** @var list<string> */
    private array $ips;
    public ?float $lastRefresh = null;
    public bool $notServed = false;
    /** @var array<string, int> answers in a row without the IP */
    private array $absences = [];

    /** @param list<string> $ips */
    public function __construct(array $ips)
    {
        $this->ips = array_values(array_unique($ips));
    }

    /** @return list<string> */
    public function ips(): array
    {
        return $this->ips;
    }

    /**
     * Whether $value is an IPv4 address in dotted-quad form, without leading zeros or whitespace.
     *
     * @phpstan-assert-if-true string $value
     */
    public static function isIpv4(mixed $value): bool
    {
        return is_string($value) && preg_match('/^' . self::OCTET . '(?:\.' . self::OCTET . '){3}$/D', $value) === 1;
    }

    /**
     * Reads a /nodes answer, untrusted input: `{"nodes":[{"ip":"…"}, …]}` with IPv4 entries only, duplicates
     * folded, at most 64.
     *
     * @return list<string>|self::NOT_SERVED|null the nodes; NOT_SERVED for the service's own 404; null for anything else
     */
    public static function readAnswer(ResponseInterface $response): array|string|null
    {
        $status = $response->getStatusCode();
        if ($status === 404 && $response->getHeaderLine('X-DD-Answered-By') === 'double-router') {
            return self::NOT_SERVED;
        }
        if ($status !== 200) {
            return null;
        }
        $parsed = json_decode((string) $response->getBody());
        if (!$parsed instanceof \stdClass || !isset($parsed->nodes) || !is_array($parsed->nodes)) {
            return null;
        }
        $ips = [];
        foreach ($parsed->nodes as $entry) {
            $ip = $entry instanceof \stdClass ? $entry->ip ?? null : null;
            if (self::isIpv4($ip)) {
                $ips[$ip] = $ip;
            }
        }

        return array_slice(array_values($ips), 0, self::MAX_NODES);
    }

    /**
     * Merges a non-empty answer; an empty one changes nothing.
     *
     * @param list<string> $answer
     *
     * @return bool whether the set changed
     */
    public function merge(array $answer): bool
    {
        if ($answer === []) {
            return false;
        }
        $merged = array_values(array_unique($answer));
        foreach ($merged as $ip) {
            unset($this->absences[$ip]);
        }
        foreach ($this->ips as $ip) {
            if (in_array($ip, $merged, true)) {
                continue;
            }
            $missed = ($this->absences[$ip] ?? 0) + 1;
            if ($missed >= self::ABSENCES_BEFORE_DROP) {
                unset($this->absences[$ip]);
            } else {
                $this->absences[$ip] = $missed;
                $merged[] = $ip;
            }
        }
        $before = $this->ips;
        sort($before, SORT_STRING);
        $after = $merged;
        sort($after, SORT_STRING);
        $this->ips = $merged;

        return $before !== $after;
    }

    /** When the next refresh is due: 30 s after the last, 5 s when $urgent (unless /nodes is not served) or while the set is empty. */
    public function dueAt(bool $urgent): float
    {
        if ($this->lastRefresh === null) {
            return -INF;
        }
        // A service without /nodes gains nothing from being asked faster.
        $fast = ($urgent && !$this->notServed) || $this->ips === [];

        return $this->lastRefresh + ($fast ? self::URGENT_REFRESH : self::STEADY_REFRESH);
    }
}
