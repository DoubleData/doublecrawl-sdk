<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiException;
use DoubleCrawl\Exception\ApiTimeoutException;
use DoubleCrawl\Exception\ServerException;
use DoubleCrawl\Exception\TargetUnreachedException;
use GuzzleHttp\Client;
use GuzzleHttp\Exception\ConnectException;
use GuzzleHttp\Exception\RequestException;
use GuzzleHttp\Utils;
use GuzzleHttp\Psr7\Request;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\Attributes\RequiresPhpExtension;
use PHPUnit\Framework\TestCase;

/** @phpstan-import-type ContractCase from ContractTest */
final class RetryTest extends TestCase
{
    use MocksHttp;

    public function testRetryInternalErrorGetOnce(): void
    {
        $client = $this->client([self::routerError(500, 'internal_error'), self::target()], maxRetries: 1);

        $page = $client->fetch('https://example.com/', requestId: 'req-7');

        self::assertSame('delivered', $page->outcome);
        self::assertSame(['req-7', 'req-7.r1'], $this->sentIds());
        $first = $this->history[0]['options']['timeout'];
        $second = $this->history[1]['options']['timeout'];
        self::assertIsFloat($first);
        self::assertIsFloat($second);
        self::assertLessThan($first - 0.8, $second, 'each attempt gets only the time left');
    }

    public function testNoRetryInternalErrorPost(): void
    {
        $client = $this->client([self::routerError(500, 'internal_error'), self::target()], maxRetries: 1);

        $this->expectException(ServerException::class);
        try {
            $client->fetch('https://example.com/', method: 'POST');
        } finally {
            self::assertCount(1, $this->history);
        }
    }

    public function testRetryTargetUnreachedNow(): void
    {
        $client = $this->client([ContractTest::response(self::contractCase('46 ')), self::target()], maxRetries: 1);

        $page = $client->fetch('https://example.com/', method: 'POST', body: 'order');

        self::assertSame('delivered', $page->outcome);
        self::assertCount(2, $this->history);
    }

    /** @return iterable<string, array{Response, string}> */
    public static function rotated(): iterable
    {
        yield '500 internal_error' => [self::routerError(500, 'internal_error'), 'GET'];
        yield '502 target_unreached now' => [self::routerError(502, 'target_unreached')->withHeader('X-DD-Retry-After-Ms', '0'), 'POST'];
    }

    #[DataProvider('rotated')]
    public function testNoRetryUnderRotatedSession(Response $answer, string $method): void
    {
        $client = $this->client([$answer->withHeader('X-DD-Session-State', 'rotated'), self::target()], maxRetries: 1);

        $this->expectException(ApiException::class);
        try {
            $client->fetch('https://example.com/', method: $method, sessionId: 's-1');
        } finally {
            self::assertCount(1, $this->history);
        }
    }

    public function testRetryAnyServiceInternalError(): void
    {
        $client = $this->client([self::routerError(500, 'unknown'), self::target()], maxRetries: 1);

        $client->fetch('https://example.com/');

        self::assertCount(2, $this->history);
    }

    public function testNoRetryBareRetryAfterZero(): void
    {
        $answer = self::routerError(502, 'target_unreached')->withHeader('Retry-After', '0');
        $client = $this->client([$answer, self::target()], maxRetries: 1);

        try {
            $client->fetch('https://example.com/', method: 'POST');
            self::fail('expected TargetUnreachedException');
        } catch (TargetUnreachedException $e) {
            self::assertSame(0, $e->retryAfterMs);
        }
        self::assertCount(1, $this->history);
    }

    /** @return iterable<string, array{string}> */
    public static function laterCases(): iterable
    {
        foreach (ContractTest::cases() as $name => $args) {
            if (str_contains($name, ' later: ') || $name === ContractTest::ABSENT) {
                yield $name => $args;
            }
        }
    }

    #[DataProvider('laterCases')]
    public function testNoRetryLaterCases(string $name): void
    {
        $case = ContractTest::replayCases()[$name];
        $client = $this->client([ContractTest::response($case), self::target()], maxRetries: 1);

        try {
            $retryAfterMs = $client->fetch('https://example.com/')->retryAfterMs;
        } catch (ApiException $e) {
            $retryAfterMs = $e->retryAfterMs;
        }

        self::assertCount(1, $this->history);
        self::assertSame($case['expect']['retryAfterMs'] ?? null, $retryAfterMs);
    }

    #[RequiresPhpExtension('curl')]
    public function testRetryConnectionRefused(): void
    {
        $server = stream_socket_server('tcp://127.0.0.1:0');
        self::assertIsResource($server);
        $address = (string) stream_socket_get_name($server, false);
        fclose($server);
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: 'http://' . $address, httpClient: $this->recording(Utils::chooseHandler()));

        $this->expectException(ApiConnectionException::class);
        try {
            $client->fetch('https://example.com/', method: 'POST');
        } finally {
            self::assertCount(2, $this->history);
        }
    }

    /** @return iterable<string, array{string, int}> */
    public static function methods(): iterable
    {
        yield 'GET' => ['GET', 2];
        yield 'HEAD' => ['head', 2];
        yield 'POST' => ['POST', 1];
    }

    #[DataProvider('methods')]
    public function testResetRetriedForGetAndHeadOnly(string $method, int $requests): void
    {
        $reset = new RequestException('Connection reset by peer', new Request('POST', 'https://api.doublecrawl.com/request'), null, null, ['errno' => 56]);
        $client = $this->client([$reset, self::target()], maxRetries: 1);

        try {
            $client->fetch('https://example.com/', method: $method);
        } catch (ApiConnectionException) {
        }

        self::assertCount($requests, $this->history);
    }

    #[DataProvider('methods')]
    public function testUnansweredServerErrorRetriedForGetAndHeadOnly(string $method, int $requests): void
    {
        $client = $this->client([new Response(502, [], 'Bad Gateway'), self::target()], maxRetries: 1);

        try {
            $client->fetch('https://example.com/', method: $method);
        } catch (ApiConnectionException $e) {
            self::assertSame(502, $e->status);
        }

        self::assertCount($requests, $this->history);
    }

    public function testUnansweredClientErrorNotRetried(): void
    {
        $client = $this->client([new Response(499), self::target()], maxRetries: 1);

        $this->expectException(ApiConnectionException::class);
        try {
            $client->fetch('https://example.com/');
        } finally {
            self::assertCount(1, $this->history);
        }
    }

    public function testRefusedRetriedForPost(): void
    {
        $refused = new ConnectException('Connection refused', new Request('POST', 'https://api.doublecrawl.com/request'), null, ['errno' => 7]);
        $client = $this->client([$refused, self::target()], maxRetries: 1);

        $client->fetch('https://example.com/', method: 'POST');

        self::assertCount(2, $this->history);
    }

    public function testNoRetryWhenUnderFloor(): void
    {
        $slow = function (): Response {
            sleep(6);

            return self::routerError(500, 'internal_error');
        };
        $client = $this->client([$slow, self::target()], maxRetries: 1);

        $this->expectException(ServerException::class);
        try {
            $client->fetch('https://example.com/', timeout: 95.0);
        } finally {
            self::assertCount(1, $this->history);
        }
    }

    public function testRetriesUpToMaxRetries(): void
    {
        $client = $this->client(array_fill(0, 4, self::routerError(500, 'internal_error')), maxRetries: 2);

        $this->expectException(ServerException::class);
        try {
            $client->fetch('https://example.com/', requestId: 'req-8');
        } finally {
            self::assertSame(['req-8', 'req-8.r1', 'req-8.r2'], $this->sentIds());
        }
    }

    public function testRetryIdCutToFit(): void
    {
        $id = str_repeat('a', 128);
        $client = $this->client([self::routerError(500, 'internal_error'), self::target()], maxRetries: 1);

        $client->fetch('https://example.com/', requestId: $id);

        self::assertSame([$id, str_repeat('a', 125) . '.r1'], $this->sentIds());
    }

    #[RequiresPhpExtension('curl')]
    public function testCurlNeverResendsOnItsOwn(): void
    {
        // Answers the first request on a connection; closes the connection after reading the second.
        $process = proc_open([PHP_BINARY, __DIR__ . '/node-server.php', 'once'], [1 => ['pipe', 'w']], $pipes);
        self::assertIsResource($process);
        try {
            $address = 'http://127.0.0.1:' . trim((string) fgets($pipes[1]));
            $http = new Client();
            $http->request('GET', $address . '/warm-up', ['timeout' => 5]);
            $client = new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: $address, maxRetries: 3, httpClient: $http);

            if (defined('CURLOPT_PREREQFUNCTION')) {
                // The fetch reuses the caller's connection, which takes the request and closes: curl must not send it again.
                try {
                    $client->fetch('https://example.com/', method: 'POST', timeout: 90.0);
                    self::fail('expected ApiConnectionException');
                } catch (ApiConnectionException $e) {
                    self::assertNotInstanceOf(ApiTimeoutException::class, $e);
                }
            } else {
                // Without the callback that stops a second send, every fetch has a fresh connection.
                self::assertSame('2', $client->fetch('https://example.com/', method: 'POST', timeout: 90.0)->header('X-Connection'));
            }
            self::assertSame('3', $client->fetch('https://example.com/', method: 'POST', timeout: 90.0)->header('X-Requests'));
        } finally {
            proc_terminate($process);
            proc_close($process);
        }
    }

    /** @return list<string> */
    private function sentIds(): array
    {
        return array_map(fn(array $sent): string => $sent['request']->getHeaderLine('X-DD-Request-Id'), $this->history);
    }

    private static function routerError(int $status, string $code): Response
    {
        return new Response($status, ['X-DD-Answered-By' => 'double-router', 'X-DD-Request-Id' => 'req-1'], json_encode([
            'code' => $code,
            'error' => $code,
            'requestId' => 'req-1',
        ], JSON_THROW_ON_ERROR));
    }

    /** @return ContractCase */
    private static function contractCase(string $prefix): array
    {
        foreach (ContractTest::replayCases() as $name => $case) {
            if (str_starts_with($name, $prefix)) {
                return $case;
            }
        }
        self::fail('no contract case ' . $prefix);
    }
}
