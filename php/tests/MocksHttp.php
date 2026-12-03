<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\DoubleCrawl;
use GuzzleHttp\Client;
use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Middleware;
use GuzzleHttp\Psr7\Response;
use Psr\Http\Message\RequestInterface;
use Psr\Http\Message\ResponseInterface;

trait MocksHttp
{
    /** @var list<array{request: RequestInterface, options: array<mixed>}> every request sent, in order */
    private array $history = [];

    /**
     * Decoded JSON from the repository's contract/ directory. Outside the repository, as in an installed
     * package, the directory is absent and the test is skipped.
     */
    private static function contract(string $path): mixed
    {
        $file = self::contractPath($path);
        if (!is_file($file)) {
            self::markTestSkipped('contract/' . $path . ' is absent: these tests run inside the doublecrawl-sdk repository');
        }

        return json_decode((string) file_get_contents($file), true, 512, JSON_THROW_ON_ERROR);
    }

    /** Clears both key variables from every place the SDK reads them, so exported keys never leak into a test. */
    private static function clearKeyEnvironment(): void
    {
        foreach (['DOUBLECRAWL_API_KEY', 'DOUBLECRAWL_BILLING_KEY'] as $name) {
            putenv($name);
            unset($_ENV[$name], $_SERVER[$name]);
        }
    }

    private static function contractPath(string $path): string
    {
        return __DIR__ . '/../../contract/' . $path;
    }

    /** @param list<ResponseInterface|\Throwable|callable> $responses */
    private function client(array $responses, ?string $apiKey = 'ddr_test_key', int $maxRetries = 0): DoubleCrawl
    {
        return new DoubleCrawl(apiKey: $apiKey, maxRetries: $maxRetries, httpClient: $this->http($responses));
    }

    /** @param list<ResponseInterface|\Throwable|callable> $responses */
    private function http(array $responses): Client
    {
        return $this->recording(new MockHandler($responses));
    }

    /** A Guzzle client that records every request it sends through $handler. */
    private function recording(callable $handler): Client
    {
        $stack = HandlerStack::create($handler);
        $stack->push(Middleware::tap(function (RequestInterface $request, array $options): void {
            $this->history[] = ['request' => $request, 'options' => $options];
        }));

        return new Client(['handler' => $stack]);
    }

    /** @param array<string, string|list<string>> $headers */
    private static function target(int $status = 200, string $body = '', array $headers = [], string $outcome = 'delivered'): Response
    {
        return new Response($status, $headers + [
            'X-DD-Answered-By' => 'target',
            'X-DD-Request-Id' => 'req-1',
            'X-DD-Target-Outcome' => $outcome,
        ], $body);
    }

    private function sentRequest(): RequestInterface
    {
        self::assertCount(1, $this->history);

        return $this->request(0);
    }

    private function request(int $call): RequestInterface
    {
        self::assertArrayHasKey($call, $this->history);

        return $this->history[$call]['request'];
    }

    /** @return array<string, mixed> */
    private function sentPayload(): array
    {
        $payload = json_decode((string) $this->sentRequest()->getBody(), true, 512, JSON_THROW_ON_ERROR);
        self::assertIsArray($payload);

        /** @var array<string, mixed> $payload */
        return $payload;
    }
}
