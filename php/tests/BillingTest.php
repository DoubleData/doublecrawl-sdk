<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiTimeoutException;
use DoubleCrawl\Exception\AuthenticationException;
use DoubleCrawl\Exception\ConfigurationException;
use DoubleCrawl\Exception\PermissionDeniedException;
use DoubleCrawl\Exception\RateLimitException;
use DoubleCrawl\Exception\ServerException;
use GuzzleHttp\Exception\RequestException;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Psr\Http\Message\RequestInterface;

final class BillingTest extends TestCase
{
    use MocksHttp;

    protected function tearDown(): void
    {
        self::clearKeyEnvironment();
    }

    public function testBillingBalance(): void
    {
        $balance = $this->billing([self::fixture('balance')])->billing->balance();

        self::assertSame(600, $balance->total);
        self::assertCount(2, $balance->lots);
        $lot = $balance->lots[0];
        self::assertSame('139672ad-e90f-4a9c-8db4-af3a4fbc4287', $lot->id);
        self::assertSame('bonus_2fa', $lot->source);
        self::assertSame(100, $lot->amount);
        self::assertSame(100, $lot->remaining);
        self::assertEquals(new \DateTimeImmutable('2027-02-08T15:47:44.669Z'), $lot->expiresAt);
        self::assertEquals(new \DateTimeImmutable('2026-11-10T15:47:44.669Z'), $lot->createdAt);
        self::assertSame('UTC', $lot->createdAt->getTimezone()->getName());
        self::assertSame(500, $balance->lots[1]->amount);
        self::assertNull($balance->lots[1]->expiresAt);

        $request = $this->sentRequest();
        self::assertSame('GET', $request->getMethod());
        self::assertSame('https://app.doublecrawl.com/api/v1/balance', (string) $request->getUri());
        self::assertSame('Bearer dcb_test_key', $request->getHeaderLine('Authorization'));
        self::assertSame('doublecrawl-sdk-php/' . DoubleCrawl::VERSION, $request->getHeaderLine('User-Agent'));
    }

    public function testBillingUsage(): void
    {
        $usage = $this->billing([self::fixture('usage')])->billing->usage();

        self::assertEquals(self::day('2026-11-03'), $usage->from);
        self::assertEquals(self::day('2026-12-03'), $usage->to);
        self::assertSame('key', $usage->by);
        self::assertCount(2, $usage->items);
        $item = $usage->items[0];
        self::assertSame('261b9833168d2c13', $item->keyId);
        self::assertNull($item->agentId);
        self::assertSame('test', $item->name);
        self::assertNull($item->day);
        self::assertSame(42, $item->requests);
        self::assertSame(42, $item->credits);
        self::assertNull($usage->items[1]->keyId);
        self::assertSame('a7c41e0b92d35f68', $usage->items[1]->agentId);
        self::assertSame(49, $usage->totals->requests);
        self::assertSame(51, $usage->totals->credits);
    }

    public function testBillingUsageByDay(): void
    {
        $usage = $this->billing([self::fixture('usage-by-day')])->billing->usage(byDay: true);

        self::assertSame('day', $usage->by);
        self::assertEquals(self::day('2026-11-30'), $usage->items[0]->day);
        self::assertEquals(self::day('2026-12-01'), $usage->items[1]->day);
        self::assertSame(4, $usage->items[1]->credits);
        self::assertSame(5, $usage->totals->requests);
        self::assertSame(9007199254740993, $usage->totals->credits);
    }

    public function testBillingInvoicesPagination(): void
    {
        $billing = $this->billing([self::fixture('invoices'), self::fixture('invoices-page2')])->billing;

        $first = $billing->invoices();
        self::assertSame('in_2NfQxL8', $first->nextCursor);
        self::assertCount(2, $first->items);
        $paid = $first->items[0];
        self::assertSame('in_1QaB2cD3eF4gH5iJ', $paid->id);
        self::assertEquals(new \DateTimeImmutable('2026-11-15T10:02:11Z'), $paid->date);
        self::assertSame('DC-0002', $paid->number);
        self::assertSame('Credits top-up', $paid->description);
        self::assertSame(4900, $paid->amountCents);
        self::assertSame('paid', $paid->status);
        self::assertSame('https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ.pdf', $paid->pdfUrl);
        self::assertSame('https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ', $paid->hostedUrl);
        $void = $first->items[1];
        self::assertNull($void->number);
        self::assertNull($void->description);
        self::assertSame(0, $void->amountCents);
        self::assertNull($void->pdfUrl);
        self::assertNull($void->hostedUrl);

        $second = $billing->invoices($first->nextCursor);
        self::assertNull($second->nextCursor);
        self::assertSame('refunded', $second->items[0]->status);

        self::assertSame('https://app.doublecrawl.com/api/v1/invoices', (string) $this->request(0)->getUri());
        self::assertSame('https://app.doublecrawl.com/api/v1/invoices?cursor=in_2NfQxL8', (string) $this->request(1)->getUri());
    }

    public function testBillingKeys(): void
    {
        $keys = $this->billing([self::fixture('keys')])->billing->keys();

        self::assertCount(2, $keys);
        self::assertSame('261b9833168d2c13', $keys[0]->id);
        self::assertSame('test', $keys[0]->name);
        self::assertSame('dev@example.com', $keys[0]->owner);
        self::assertSame('active', $keys[0]->status);
        self::assertEquals(new \DateTimeImmutable('2026-11-10T16:02:31.118Z'), $keys[0]->createdAt);
        self::assertEquals(new \DateTimeImmutable('2026-12-01T09:14:05.402Z'), $keys[0]->lastUsedAt);
        self::assertSame('revoked', $keys[1]->status);
        self::assertNull($keys[1]->lastUsedAt);
        self::assertSame('https://app.doublecrawl.com/api/v1/keys', (string) $this->sentRequest()->getUri());
    }

    public function testBillingAgents(): void
    {
        $agents = $this->billing([self::fixture('agents')])->billing->agents();

        self::assertCount(2, $agents);
        self::assertSame('a7c41e0b92d35f68', $agents[0]->id);
        self::assertSame('Claude Code', $agents[0]->name);
        self::assertSame('claude-code', $agents[0]->client);
        self::assertSame('dev@example.com', $agents[0]->owner);
        self::assertSame('active', $agents[0]->status);
        self::assertEquals(new \DateTimeImmutable('2026-11-12T11:20:00Z'), $agents[0]->createdAt);
        self::assertEquals(new \DateTimeImmutable('2026-12-01T17:45:09.881Z'), $agents[0]->lastUsedAt);
        self::assertNull($agents[1]->owner);
        self::assertNull($agents[1]->lastUsedAt);
        self::assertSame('https://app.doublecrawl.com/api/v1/agents', (string) $this->sentRequest()->getUri());
    }

    public function testBillingProblemMapsToErrors(): void
    {
        $billing = $this->billing([self::fixture('problem-401'), self::fixture('problem-403')])->billing;

        try {
            $billing->balance();
            self::fail('expected AuthenticationException');
        } catch (AuthenticationException $e) {
            self::assertSame(401, $e->status);
            self::assertSame('invalid_billing_key', $e->errorCode);
            self::assertSame("Invalid Billing API key: Send Authorization: Bearer dcb_\u{2026} with an active Billing API key. (status 401, code invalid_billing_key)", $e->getMessage());
            self::assertNull($e->requestId);
            self::assertStringNotContainsString('dcb_test_key', (string) $e);
        }
        try {
            $billing->keys();
            self::fail('expected PermissionDeniedException');
        } catch (PermissionDeniedException $e) {
            self::assertSame('insufficient_scope', $e->errorCode);
            self::assertSame('Missing scope: The Billing API key lacks the billing:read scope. (status 403, code insufficient_scope)', $e->getMessage());
        }

        $limited = $this->billing([self::fixture('problem-429'), self::fixture('problem-429'), self::fixture('balance')])->billing;
        try {
            $limited->balance();
            self::fail('expected RateLimitException');
        } catch (RateLimitException $e) {
            self::assertSame('rate_limited', $e->errorCode);
            self::assertSame(1000, $e->retryAfterMs);
        }
        self::assertCount(4, $this->history);
    }

    public function testBillingProblemWithoutDetail(): void
    {
        $billing = $this->billing([new Response(500, ['Content-Type' => 'application/problem+json'], '{"type":"about:blank","status":500,"code":"internal","title":"Server error"}')])->billing;

        try {
            $billing->balance();
            self::fail('expected ServerException');
        } catch (ServerException $e) {
            self::assertSame('Server error (status 500, code internal)', $e->getMessage());
            self::assertSame('internal', $e->errorCode);
        }
    }

    public function testBillingRetryAfterHonoured(): void
    {
        $billing = $this->billing([self::fixture('problem-429', ['retry-after' => '0']), self::fixture('balance')])->billing;

        $started = hrtime(true);
        self::assertSame(600, $billing->balance()->total);

        self::assertCount(2, $this->history);
        self::assertLessThan(0.5, (hrtime(true) - $started) / 1e9, 'Retry-After: 0 is honoured instead of the 1 s default');
    }

    public function testBillingDefaultWaitWithoutRetryAfter(): void
    {
        $billing = $this->billing([new Response(503), self::fixture('balance')])->billing;

        $started = hrtime(true);
        self::assertSame(600, $billing->balance()->total);

        self::assertCount(2, $this->history);
        self::assertGreaterThanOrEqual(1.0, (hrtime(true) - $started) / 1e9);
    }

    public function testBillingNoRetryWhenTheWaitPassesTheDeadline(): void
    {
        $client = new DoubleCrawl(
            billingKey: 'dcb_test_key',
            billingTimeout: 3.0,
            httpClient: $this->http([self::fixture('problem-429', ['retry-after' => '5']), self::fixture('balance')]),
        );

        $started = hrtime(true);
        try {
            $client->billing->balance();
            self::fail('expected RateLimitException');
        } catch (RateLimitException $e) {
            self::assertSame(5000, $e->retryAfterMs);
        }
        self::assertCount(1, $this->history);
        self::assertLessThan(0.5, (hrtime(true) - $started) / 1e9);
    }

    public function testBillingOtherErrorsNotRetried(): void
    {
        $billing = $this->billing([new Response(500), self::fixture('balance')])->billing;

        $this->expectException(ServerException::class);
        try {
            $billing->balance();
        } finally {
            self::assertCount(1, $this->history);
        }
    }

    /** @return iterable<string, array{string}> */
    public static function unusableRetryAfter(): iterable
    {
        yield 'negative' => ['-5'];
        yield 'fraction' => ['0.5'];
        yield 'overflow' => ['99999999999999999999'];
        yield 'milliseconds overflow' => [(string) PHP_INT_MAX];
    }

    #[DataProvider('unusableRetryAfter')]
    public function testUnusableRetryAfterIsAbsent(string $retryAfter): void
    {
        $client = new DoubleCrawl(billingKey: 'dcb_test_key', maxRetries: 0, httpClient: $this->http([self::fixture('problem-429', ['Retry-After' => $retryAfter])]));

        try {
            $client->billing->balance();
            self::fail('expected RateLimitException');
        } catch (RateLimitException $e) {
            self::assertNull($e->retryAfterMs);
        }
    }

    public function testEmptyBillingKeyFallsBackToEnv(): void
    {
        putenv('DOUBLECRAWL_BILLING_KEY=dcb_from_env');

        $this->billing([self::fixture('keys')], '')->billing->keys();

        self::assertSame('Bearer dcb_from_env', $this->sentRequest()->getHeaderLine('Authorization'));
    }

    public function testBillingMissingKeyConfigurationError(): void
    {
        putenv('DOUBLECRAWL_BILLING_KEY');
        foreach ([null, ''] as $key) {
            try {
                $this->billing([], $key)->billing->balance();
                self::fail('expected ConfigurationException');
            } catch (ConfigurationException $e) {
                self::assertStringContainsString('DOUBLECRAWL_BILLING_KEY', $e->getMessage());
            }
        }
        self::assertSame([], $this->history);
    }

    public function testBillingEnvKeyUsed(): void
    {
        putenv('DOUBLECRAWL_BILLING_KEY=dcb_from_env');

        $this->billing([self::fixture('keys')], null)->billing->keys();

        self::assertSame('Bearer dcb_from_env', $this->sentRequest()->getHeaderLine('Authorization'));
    }

    public function testBillingBaseUrlOption(): void
    {
        $client = new DoubleCrawl(billingKey: 'dcb_test_key', billingBaseUrl: 'http://localhost:3000/api/v1/', httpClient: $this->http([self::fixture('keys')]));

        $client->billing->keys();

        self::assertSame('http://localhost:3000/api/v1/keys', (string) $this->sentRequest()->getUri());
    }

    public function testUsageQueryParams(): void
    {
        $billing = $this->billing(array_fill(0, 4, self::fixture('usage')))->billing;

        $billing->usage();
        $billing->usage(from: new \DateTimeImmutable('2026-11-01'), to: new \DateTime('2026-12-01 23:59:59'));
        $billing->usage(byDay: true);
        $billing->usage(to: self::day('2026-12-02'), byDay: true);

        self::assertSame(
            ['', 'from=2026-11-01&to=2026-12-01', 'by=day', 'to=2026-12-02&by=day'],
            array_map(fn(array $sent): string => $sent['request']->getUri()->getQuery(), $this->history),
        );
    }

    public function testBillingMalformedAnswer(): void
    {
        $billing = $this->billing([
            new Response(200, [], '{"total":"12.5","lots":[]}'),
            new Response(200, [], '{"total":"99999999999999999999","lots":[]}'),
            new Response(200, [], 'not json'),
            new Response(200, [], '{"total":" 12","lots":[]}'),
            new Response(200, [], '{"total":"+12","lots":[]}'),
            self::balanceWithCreatedAt('yesterday'),
            self::balanceWithCreatedAt('2026-11-10'),
            self::balanceWithCreatedAt('2026-13-10T15:47:44Z'),
        ])->billing;

        for ($i = 0; $i < 8; $i++) {
            try {
                $billing->balance();
                self::fail('expected ApiConnectionException');
            } catch (ApiConnectionException $e) {
                self::assertSame(ApiConnectionException::class, $e::class);
            }
        }
    }

    public function testTimestampsReadInUtc(): void
    {
        $balance = $this->billing([self::balanceWithCreatedAt('2026-11-10T17:47:44+02:00')])->billing->balance();

        $createdAt = $balance->lots[0]->createdAt;
        self::assertSame('UTC', $createdAt->getTimezone()->getName());
        self::assertSame('2026-11-10T15:47:44+00:00', $createdAt->format(DATE_ATOM));
    }

    public function testFetchTimeoutDoesNotChangeBilling(): void
    {
        $client = new DoubleCrawl(billingKey: 'dcb_test_key', timeout: 180.0, httpClient: $this->http([self::fixture('keys')]));

        $client->billing->keys();

        $timeout = $this->history[0]['options']['timeout'];
        self::assertIsFloat($timeout);
        self::assertLessThanOrEqual(30.0, $timeout);
    }

    public function testTimeoutRaisesApiTimeoutError(): void
    {
        $server = stream_socket_server('tcp://127.0.0.1:0');
        self::assertIsResource($server);
        $client = new DoubleCrawl(
            billingKey: 'dcb_test_key',
            billingBaseUrl: 'http://' . stream_socket_get_name($server, false),
            billingTimeout: 0.5,
        );

        $started = hrtime(true);
        try {
            $client->billing->balance();
            self::fail('expected ApiTimeoutException');
        } catch (ApiTimeoutException $e) {
            self::assertStringNotContainsString('dcb_test_key', (string) $e);
        } finally {
            fclose($server);
        }
        self::assertLessThan(2.0, (hrtime(true) - $started) / 1e9);
    }

    public function testTimeoutDetectedWithoutCurl(): void
    {
        $client = new DoubleCrawl(billingKey: 'dcb_test_key', billingTimeout: 0.2, httpClient: $this->http([
            function (RequestInterface $request): never {
                usleep(300_000);
                throw new RequestException('stream timed out', $request);
            },
        ]));

        $this->expectException(ApiTimeoutException::class);
        $client->billing->balance();
    }

    /** @param list<\Psr\Http\Message\ResponseInterface|\Throwable|callable> $responses */
    private function billing(array $responses, ?string $billingKey = 'dcb_test_key'): DoubleCrawl
    {
        return new DoubleCrawl(billingKey: $billingKey, httpClient: $this->http($responses));
    }

    /**
     * An answer from contract/billing/<name>.json.
     *
     * @param array<string, string> $headers replace the fixture's headers of the same name
     */
    private static function fixture(string $name, array $headers = []): Response
    {
        /** @var array{status: int, headers: list<array{string, string}>, body: array<mixed>} $fixture */
        $fixture = self::contract('billing/' . $name . '.json');
        $response = new Response($fixture['status'], [], json_encode($fixture['body'], JSON_THROW_ON_ERROR));
        foreach ($fixture['headers'] as [$header, $value]) {
            $response = $response->withAddedHeader($header, $value);
        }
        foreach ($headers as $header => $value) {
            $response = $response->withHeader($header, $value);
        }

        return $response;
    }

    private static function balanceWithCreatedAt(string $createdAt): Response
    {
        return new Response(200, [], json_encode(['total' => '1', 'lots' => [[
            'id' => 'lot-1',
            'source' => 'signup',
            'amount' => '1',
            'remaining' => '1',
            'expiresAt' => null,
            'createdAt' => $createdAt,
        ]]], JSON_THROW_ON_ERROR));
    }

    private static function day(string $date): \DateTimeImmutable
    {
        return new \DateTimeImmutable($date . 'T00:00:00Z');
    }
}
