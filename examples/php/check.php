<?php

declare(strict_types=1);

/*
 * Live checks of the PHP SDK against the production API. Reads DOUBLECRAWL_API_KEY and DOUBLECRAWL_BILLING_KEY.
 * Prints "ok <n> <name>" per check; on the first failure prints "FAIL <n> <name>: <why>" and exits 1.
 */

require __DIR__ . '/vendor/autoload.php';

use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\AbsentException;
use DoubleCrawl\Exception\AuthenticationException;
use DoubleCrawl\Exception\ValidationException;

/** A failed check; anything else that is thrown is reported with its class. */
final class CheckFailed extends Exception {}

/** @phpstan-assert true $condition */
function check(bool $condition, string $why): void
{
    if (!$condition) {
        throw new CheckFailed($why);
    }
}

/**
 * Runs $call and returns the exception it throws, which must be exactly $class.
 *
 * @template T of Throwable
 *
 * @param class-string<T> $class
 *
 * @return T
 */
function throwsExactly(string $class, Closure $call): Throwable
{
    try {
        $call();
    } catch (Throwable $e) {
        check($e::class === $class, sprintf('expected %s, got %s: %s', $class, $e::class, $e->getMessage()));

        /** @var T $e */
        return $e;
    }
    throw new CheckFailed(sprintf('expected %s, got no exception', $class));
}

$client = new DoubleCrawl();
$sid = 'sdk-verify-php-' . bin2hex(random_bytes(4));

/** @var list<array{string, Closure(): void}> $checks */
$checks = [
    ['fetch example.com', function () use ($client): void {
        $page = $client->fetch('https://example.com/');
        check($page->outcome === 'delivered', 'outcome ' . $page->outcome);
        check($page->status === 200, 'status ' . $page->status);
        check(str_contains($page->text(), 'Example Domain'), 'body has no "Example Domain"');
        check($page->requestId !== '', 'no request id');
    }],
    ['post to httpbin', function () use ($client): void {
        $page = $client->fetch(
            'https://httpbin.org/anything',
            method: 'POST',
            headers: ['X-Sdk-Check' => 'yes', 'Content-Type' => 'text/plain'],
            body: 'hello sdk',
        );
        check($page->outcome === 'delivered', 'outcome ' . $page->outcome);
        $echo = $page->json();
        check(is_array($echo) && is_array($echo['headers'] ?? null), 'not an echo: ' . substr($page->text(), 0, 200));
        check(($echo['method'] ?? null) === 'POST', 'method ' . json_encode($echo['method'] ?? null));
        check(($echo['data'] ?? null) === 'hello sdk', 'data ' . json_encode($echo['data'] ?? null));
        check(($echo['headers']['X-Sdk-Check'] ?? null) === 'yes', 'X-Sdk-Check ' . json_encode($echo['headers']['X-Sdk-Check'] ?? null));
    }],
    ['missing page is absent', function () use ($client): void {
        $page = $client->fetch('https://example.com/doublecrawl-sdk-missing');
        check($page->status === 404, 'status ' . $page->status);
        check($page->outcome === 'absent', 'outcome ' . $page->outcome);
        throwsExactly(AbsentException::class, fn() => $page->raiseForOutcome());
    }],
    ['session is kept', function () use ($client, $sid): void {
        $first = $client->fetch('https://example.com/', sessionId: $sid);
        $second = $client->fetch('https://example.com/', sessionId: $sid);
        check($first->sessionId === $sid && $second->sessionId === $sid, sprintf('session ids %s, %s', $first->sessionId, $second->sessionId));
        check($first->sessionState === 'new', 'first session state ' . $first->sessionState);
        check($second->sessionState === 'continued', 'second session state ' . $second->sessionState);
    }],
    ['country is accepted', function () use ($client): void {
        $page = $client->fetch('https://example.com/', country: 'DE');
        check($page->outcome === 'delivered', 'outcome ' . $page->outcome);
    }],
    ['connections: an unreachable API server is passed over', function () use ($sid): void {
        // 192.0.2.1 is a documentation address that never answers; 100 s leaves room to move on after its 5 s.
        $nodes = ['192.0.2.1', ...array_column(dns_get_record('api.doublecrawl.com', DNS_A) ?: [], 'ip')];
        check(count($nodes) > 1, 'api.doublecrawl.com has no A record');
        foreach ([null, $sid . '-nodes'] as $session) {
            $page = (new DoubleCrawl(nodes: $nodes, timeout: 100.0))->fetch('https://example.com/', sessionId: $session);
            check($page->outcome === 'delivered', 'outcome ' . $page->outcome);
        }
    }],
    ['connections: by hostname', function (): void {
        $page = (new DoubleCrawl(nodes: []))->fetch('https://example.com/');
        check($page->outcome === 'delivered', 'outcome ' . $page->outcome);
    }],
    ['local validation', function () use ($client): void {
        throwsExactly(ValidationException::class, fn() => $client->fetch('ftp://example.com/'));
        throwsExactly(ValidationException::class, fn() => $client->fetch('https://example.com/', timeout: 10.0));
    }],
    ['invalid api key', function (): void {
        $client = new DoubleCrawl(apiKey: 'ddr_invalid');
        $e = throwsExactly(AuthenticationException::class, fn() => $client->fetch('https://example.com/'));
        check(($e->requestId ?? '') !== '', 'no request id');
    }],
    ['billing', function () use ($client): void {
        $balance = $client->billing->balance();
        check($balance->total >= 0, 'total ' . $balance->total);
        foreach ($balance->lots as $lot) {
            check($lot->remaining <= $lot->amount, sprintf('lot %s has %d remaining of %d', $lot->id, $lot->remaining, $lot->amount));
        }
        $client->billing->usage();
        $byDay = $client->billing->usage(byDay: true);
        check($byDay->by === 'day', 'by ' . $byDay->by);
        $client->billing->invoices();
        check(count($client->billing->keys()) >= 1, 'no keys');
        $client->billing->agents();
    }],
    ['invalid billing key', function (): void {
        $client = new DoubleCrawl(billingKey: 'dcb_invalid');
        throwsExactly(AuthenticationException::class, fn() => $client->billing->balance());
    }],
];

foreach ($checks as $i => [$name, $run]) {
    $n = $i + 1;
    try {
        $run();
    } catch (Throwable $e) {
        printf("FAIL %d %s: %s\n", $n, $name, $e instanceof CheckFailed ? $e->getMessage() : $e::class . ': ' . $e->getMessage());
        exit(1);
    }
    printf("ok %d %s\n", $n, $name);
}
