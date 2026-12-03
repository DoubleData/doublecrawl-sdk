<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\Nodes\NodeSet;
use DoubleCrawl\Nodes\Route;
use DoubleCrawl\Nodes\Selector;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\TestCase;

/**
 * Replays every case of contract/nodes.json: rendezvous order, /nodes answers, merge and health, with the clock
 * injected.
 *
 * @phpstan-type Event array{at: int, op: string, ip?: string, ips?: list<string>, reason?: string, returns?: bool, usable?: list<string>, nextExpiry?: ?int}
 */
final class NodesContractTest extends TestCase
{
    use MocksHttp;

    public function testConstants(): void
    {
        /** @var array<string, int|list<int>> $k */
        $k = self::data()['constants'];
        self::assertSame($k['steadyRefreshMs'], self::ms(NodeSet::STEADY_REFRESH));
        self::assertSame($k['urgentRefreshMs'], self::ms(NodeSet::URGENT_REFRESH));
        self::assertSame($k['absencesBeforeDrop'], NodeSet::ABSENCES_BEFORE_DROP);
        self::assertSame($k['backoffMs'], array_map(self::ms(...), Selector::BACKOFF));
        self::assertSame($k['blackHoleWindowMs'], self::ms(Selector::BLACK_HOLE_WINDOW));
        self::assertSame($k['queueWaitMs'], self::ms(Route::QUEUE_WAIT));
        self::assertSame($k['queueMax'], Route::QUEUE_MAX);
        // PHP asks one node within 2 s in all, connect included, in place of 5 s with a 2 s connect.
        self::assertSame(5000, $k['nodesTimeoutMs']);
        self::assertSame($k['nodesConnectTimeoutMs'], self::ms(Route::NODES_TIMEOUT));
        self::assertSame($k['connectTimeoutMs'], self::ms(Route::CONNECT_TIMEOUT));
        self::assertSame($k['maxNodes'], NodeSet::MAX_NODES);
        self::assertSame($k['floorMarginMs'], self::ms(Route::FLOOR_MARGIN));
    }

    public function testRendezvous(): void
    {
        /** @var list<array{name: string, sessionId: string, ips: list<string>, order: list<string>}> $cases */
        $cases = self::data()['rendezvous'];
        self::assertNotEmpty($cases);
        foreach ($cases as $c) {
            $selector = new Selector(fn(): array => $c['ips']);
            self::assertSame($c['order'], $selector->order($c['sessionId']), $c['name']);
        }
    }

    public function testAnswers(): void
    {
        /** @var list<array{name: string, status: int, headers: list<array{string, string}>, body: string, result: array{nodes?: list<string>, notServed?: bool}}> $cases */
        $cases = self::data()['answers'];
        self::assertNotEmpty($cases);
        foreach ($cases as $c) {
            $headers = [];
            foreach ($c['headers'] as [$name, $value]) {
                $headers[$name][] = $value;
            }
            $want = $c['result']['nodes'] ?? (isset($c['result']['notServed']) ? NodeSet::NOT_SERVED : null);
            self::assertSame($want, NodeSet::readAnswer(new Response($c['status'], $headers, $c['body'])), $c['name']);
        }
    }

    public function testMerge(): void
    {
        /** @var list<array{name: string, start: list<string>, answers: list<list<string>>, sets: list<list<string>>}> $cases */
        $cases = self::data()['merge'];
        self::assertNotEmpty($cases);
        foreach ($cases as $c) {
            $nodes = new NodeSet($c['start']);
            $sets = [];
            foreach ($c['answers'] as $answer) {
                $nodes->merge($answer);
                $ips = $nodes->ips();
                sort($ips, SORT_STRING);
                $sets[] = $ips;
            }
            self::assertSame($c['sets'], $sets, $c['name']);
        }
    }

    public function testHealth(): void
    {
        /** @var list<array{name: string, ips: list<string>, events: list<Event>}> $cases */
        $cases = self::data()['health'];
        self::assertNotEmpty($cases);
        foreach ($cases as $c) {
            $ips = $c['ips'];
            $now = 0.0;
            $selector = new Selector(function () use (&$ips): array {
                return $ips;
            }, function () use (&$now): float {
                return $now;
            });
            foreach ($c['events'] as $e) {
                $now = $e['at'] / 1000;
                $where = sprintf('%s: at %d %s', $c['name'], $e['at'], $e['op']);
                $ip = $e['ip'] ?? '';
                switch ($e['op']) {
                    case 'eject':
                        self::assertSame($e['returns'] ?? null, $selector->eject($ip, $e['reason'] ?? ''), $where);
                        break;
                    case 'success':
                        $selector->succeeded($ip);
                        break;
                    case 'timeout':
                        self::assertSame($e['returns'] ?? null, $selector->timedOut($ip), $where);
                        break;
                    case 'reachable':
                        self::assertSame($e['returns'] ?? null, $selector->reachable($ip), $where);
                        break;
                    case 'prune':
                        $ips = $e['ips'] ?? [];
                        $selector->prune();
                        break;
                    default:
                        $usable = $selector->order(null);
                        sort($usable, SORT_STRING);
                        self::assertSame($e['usable'] ?? null, $usable, $where);
                        $expiry = $selector->nextExpiry();
                        self::assertSame($e['nextExpiry'] ?? null, $expiry === null ? null : (int) round($expiry * 1000), $where);
                }
            }
        }
    }

    private static function ms(float|int $seconds): int
    {
        return (int) round($seconds * 1000);
    }

    /** @return array<string, mixed> */
    private static function data(): array
    {
        /** @var array<string, mixed> */
        return self::contract('nodes.json');
    }
}
