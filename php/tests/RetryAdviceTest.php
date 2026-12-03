<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiUnavailableException;
use DoubleCrawl\Exception\DoubleCrawlException;
use DoubleCrawl\Nodes\Route;
use DoubleCrawl\Transport;
use GuzzleHttp\Exception\ConnectException;
use GuzzleHttp\Exception\RequestException;
use GuzzleHttp\Psr7\Request;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\TestCase;

/**
 * Replays contract/retry-advice.json. The SDK retries on its own only a narrow part of "now": for GET, every
 * "now" but a rotated session; for POST, only a refused connection and the untried-room 502.
 *
 * @phpstan-type Input array{
 *     transport?: array{kind: string, status: int},
 *     service?: array{status: int, code: string, apiOutcome?: string, sessionState?: string, headers?: list<array{string, string}>},
 *     target: array{status: int, headers: list<array{string, string}>},
 * }
 * @phpstan-type Row array{name: string, input: Input, advice: ?array{when: string, why: string}}
 */
final class RetryAdviceTest extends TestCase
{
    use MocksHttp;

    private const NO_NODE = 'no router node usable';

    /** Rows not replayed, by name, with why. */
    private const NOT_REPLAYED = [
        self::NO_NODE => 'differs from contract: nothing was written, retried at once',
        'the caller aborted' => 'cannot be expressed: fetch is synchronous and has no abort',
        'a refusal on the pin, session continued' => "differs from client: a target's answer is returned as a page, never retried",
        'a relayed 429 on the pin, session continued' => "differs from client: a target's answer is returned as a page, never retried",
        'a confined request error, relayed as a refusal on the pin' => "differs from client: a target's answer is returned as a page, never retried",
        'a refusal on the pin with a time: now carries none' => "differs from client: a target's answer is returned as a page, never retried",
    ];

    public function testSdkRetriesFollowTheAdvice(): void
    {
        $advice = self::contract('retry-advice.json');
        self::assertIsArray($advice);
        /** @var list<Row> $rows */
        $rows = $advice['rows'];
        $names = array_column($rows, 'name');
        self::assertSame([], array_values(array_diff(array_keys(self::NOT_REPLAYED), $names)), 'allowlisted rows missing from the file');

        $mismatches = [];
        foreach ($rows as $row) {
            if (isset(self::NOT_REPLAYED[$row['name']])) {
                continue;
            }
            $now = ($row['advice']['when'] ?? null) === 'now';
            $why = $row['advice']['why'] ?? null;
            $notReached = ($row['input']['transport']['kind'] ?? null) === 'connect';
            $expected = [
                'GET' => ($now && $why !== 'session_rotated') || $notReached,
                'POST' => $notReached || $why === 'untried_room',
            ];
            foreach ($expected as $method => $retry) {
                if ($this->retried($row['input'], $method) !== $retry) {
                    $mismatches[] = sprintf('%s %s: expected %s', $method, $row['name'], $retry ? 'a retry' : 'no retry');
                }
            }
        }
        self::assertSame([], $mismatches);
    }

    /** The allowlisted row is still advised "later"; the SDK sends it again at once. */
    public function testNoRouterNodeRowRetried(): void
    {
        $advice = self::contract('retry-advice.json');
        self::assertIsArray($advice);
        /** @var list<Row> $rows */
        $rows = $advice['rows'];
        $found = array_values(array_filter($rows, fn(array $row): bool => $row['name'] === self::NO_NODE));
        self::assertCount(1, $found);
        $row = $found[0];
        // Compared as JSON: an array assertion would narrow the row past retried()'s type.
        self::assertSame('{"transport":{"kind":"unavailable"}}', json_encode($row['input'], JSON_THROW_ON_ERROR));
        self::assertSame(['when' => 'later', 'why' => 'unavailable'], $row['advice']);
        foreach (['GET', 'POST'] as $method) {
            self::assertTrue($this->retried($row['input'], $method), $method);
        }
    }

    /** @param Input $input */
    private function retried(array $input, string $method): bool
    {
        if (($input['transport']['kind'] ?? null) === 'unavailable') {
            // The client's queue waits seconds before it ends unavailable; the rule it then applies is asked directly.
            $retryable = new \ReflectionMethod(DoubleCrawl::class, 'retryable');

            return $retryable->invoke(null, self::unavailable(), in_array($method, ['GET', 'HEAD'], true)) === true;
        }
        $sent = count($this->history);
        $client = $this->client([self::answer($input), self::target()], maxRetries: 1);
        try {
            $client->fetch('https://example.com/', method: $method);
        } catch (DoubleCrawlException) {
        }

        return count($this->history) - $sent === 2;
    }

    /** The one node refuses; with only the 90 s floor left the call does not queue. */
    private static function unavailable(): ApiUnavailableException
    {
        $refused = new ConnectException('cURL error 7', new Request('POST', 'https://api.test/request'), null, ['errno' => 7, 'connect_time' => 0.0, 'appconnect_time' => 0.0]);
        try {
            (new Route('api.test', ['10.0.0.1'], fn(): ?array => null))->send(null, Transport::now() + 90, true, null, function () use ($refused): never {
                throw new ApiConnectionException('Could not reach DoubleCrawl', null, $refused);
            });
        } catch (ApiUnavailableException $e) {
            return $e;
        }
    }

    /**
     * What the transport hands back for a row's input.
     *
     * @param Input $input
     */
    private static function answer(array $input): Response|\Throwable
    {
        $request = new Request('POST', 'https://api.doublecrawl.com/request');
        if (isset($input['transport'])) {
            $transport = $input['transport'];

            return match ($transport['kind']) {
                'connect' => new ConnectException('Connection refused', $request, null, ['errno' => 7]),
                'reset' => new RequestException('Connection reset by peer', $request, null, null, ['errno' => 56]),
                // After connecting: a connect that timed out is a connection error, retried for GET.
                'timeout' => new ConnectException('Operation timed out', $request, null, ['errno' => 28, 'connect_time' => 0.001, 'appconnect_time' => 0.002]),
                'not-api' => new Response($transport['status']),
                default => throw new \UnexpectedValueException('transport kind ' . $transport['kind']),
            };
        }
        if (isset($input['service'])) {
            $service = $input['service'];
            $headers = ['X-DD-Answered-By' => ['double-router']];
            if (isset($service['sessionState'])) {
                $headers['X-DD-Session-State'] = [$service['sessionState']];
            }
            if (isset($service['apiOutcome'])) {
                $headers['X-DD-Api-Outcome'] = [$service['apiOutcome']];
            }

            return new Response($service['status'], self::headers($service['headers'] ?? [], $headers), json_encode(['code' => $service['code']], JSON_THROW_ON_ERROR));
        }

        return new Response($input['target']['status'], self::headers($input['target']['headers']));
    }

    /**
     * @param list<array{string, string}> $pairs
     * @param array<string, list<string>> $headers
     * @return array<string, list<string>>
     */
    private static function headers(array $pairs, array $headers = []): array
    {
        foreach ($pairs as [$name, $value]) {
            $headers[$name][] = $value;
        }

        return $headers;
    }
}
