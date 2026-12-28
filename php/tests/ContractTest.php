<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\Exception\ApiException;
use DoubleCrawl\Exception\AuthenticationException;
use DoubleCrawl\Exception\BadRequestException;
use DoubleCrawl\Exception\InsufficientCreditsException;
use DoubleCrawl\Exception\LimitReachedException;
use DoubleCrawl\Exception\PermissionDeniedException;
use DoubleCrawl\Exception\RateLimitException;
use DoubleCrawl\Exception\ServerException;
use DoubleCrawl\Exception\TargetBlockedException;
use DoubleCrawl\Exception\TargetUnreachedException;
use DoubleCrawl\Exception\ValidationException;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

/**
 * Replays every `POST /request` case of contract/fixtures.json against a mocked transport.
 *
 * @phpstan-type ContractCase array{
 *     name: string,
 *     request: array{method: string, path: string, token: bool, headers: array<string, string>, body?: string},
 *     response: array{status: int, headers: list<array{string, string}>, bodyBase64: string},
 *     expect: array{
 *         answeredBy: string,
 *         requestId: ?string,
 *         code?: string,
 *         targetOutcome?: string,
 *         bodyText?: string,
 *         sessionId?: string,
 *         sessionState?: string,
 *         finalUrl?: string,
 *         redirects?: int,
 *         retryAfterMs?: int,
 *         format?: string,
 *         formatReason?: string,
 *     },
 * }
 */
final class ContractTest extends TestCase
{
    use MocksHttp;

    private const ID_PATTERN = '/^[A-Za-z0-9._-]{1,128}$/';

    /**
     * "<status> <code>" of every router error in the fixtures => the class it maps to. Keeps
     * 403 target_blocked for older routers, though the fixtures no longer carry it.
     */
    private const ERROR_CLASSES = [
        '400 invalid_request' => BadRequestException::class,
        '400 target_not_allowed' => BadRequestException::class,
        '401 unauthorized' => AuthenticationException::class,
        '402 cost_limit_exceeded' => LimitReachedException::class,
        '402 credits_exhausted' => InsufficientCreditsException::class,
        '402 key_limit_reached' => LimitReachedException::class,
        '403 requester_suspended' => PermissionDeniedException::class,
        '403 target_blocked' => TargetBlockedException::class,
        '405 method_not_allowed' => BadRequestException::class,
        '413 payload_too_large' => BadRequestException::class,
        '422 no_route' => BadRequestException::class,
        '429 concurrency_limit_reached' => RateLimitException::class,
        '429 target_rate_limited' => RateLimitException::class,
        '500 internal_error' => ServerException::class,
        '502 invalid_target_answer' => ServerException::class,
        '502 response_too_large' => ServerException::class,
        '502 target_unreached' => TargetUnreachedException::class,
    ];

    /** Data set name of the one case given when contract/ is absent, so the tests report a skip. */
    public const ABSENT = 'contract absent';

    /** @return iterable<string, array{string}> case names */
    public static function cases(): iterable
    {
        if (!is_file(self::contractPath('fixtures.json'))) {
            yield self::ABSENT => [self::ABSENT];

            return;
        }
        foreach (array_keys(self::replayCases()) as $name) {
            yield $name => [$name];
        }
    }

    /**
     * Every `POST /request` case, by "<number> <name>".
     *
     * @return array<string, ContractCase>
     */
    public static function replayCases(): array
    {
        /** @var ?array<string, ContractCase> $cases */
        static $cases = null;
        if ($cases === null) {
            /** @var array{cases: list<ContractCase>} $fixtures */
            $fixtures = self::contract('fixtures.json');
            $cases = [];
            foreach ($fixtures['cases'] as $i => $case) {
                if ($case['request']['path'] === '/request' && $case['request']['method'] === 'POST') {
                    $cases[sprintf('%02d %s', $i + 1, $case['name'])] = $case;
                }
            }
        }

        return $cases;
    }

    #[DataProvider('cases')]
    public function testContractReplay(string $name): void
    {
        $case = self::replayCases()[$name];
        $request = $case['request'];
        $target = json_decode($request['body'] ?? '', true);
        $replayable = is_array($target) && !array_key_exists('expect', $target);
        /** @var array{url: string, method: string, headers: array<string, list<string>>, format?: string, content?: string} $target */
        $target = $replayable ? $target : ['url' => 'https://example.com/', 'method' => 'GET', 'headers' => []];

        $requestId = $request['headers']['X-DD-Request-Id'] ?? null;
        $sessionId = $request['headers']['X-DD-Session-Id'] ?? null;
        $idsValid = ($requestId === null || preg_match(self::ID_PATTERN, $requestId) === 1)
            && ($sessionId === null || preg_match(self::ID_PATTERN, $sessionId) === 1);

        $client = $this->client([self::response($case)], 'ddr_contract_key');
        $call = fn() => $client->fetch(
            $target['url'],
            method: $target['method'],
            headers: $target['headers'],
            sessionId: $sessionId === null ? null : ($idsValid ? $sessionId : 'client-chosen-session'),
            requestId: $requestId !== null && preg_match(self::ID_PATTERN, $requestId) === 1 ? $requestId : null,
            format: $target['format'] ?? null,
            content: $target['content'] ?? null,
        );

        $expect = $case['expect'];
        // A format or content the service rejects is rejected here first, before anything is sent.
        if (($expect['code'] ?? null) === 'invalid_request' && (isset($target['format']) || isset($target['content']))) {
            try {
                $call();
                self::fail('expected a ValidationException');
            } catch (ValidationException) {
                self::assertSame([], $this->history);
            }

            return;
        }
        if ($expect['answeredBy'] === 'target') {
            $page = $call();
            self::assertSame($expect['targetOutcome'] ?? null, $page->outcome);
            self::assertSame($expect['requestId'], $page->requestId);
            $encoding = self::responseHeader($case, 'Content-Encoding');
            if (in_array($encoding, ['br', 'zstd'], true)) {
                self::assertSame(base64_decode($case['response']['bodyBase64'], true), $page->body);
                self::assertSame($encoding, $page->header('Content-Encoding'));
            } elseif (array_key_exists('bodyText', $expect)) {
                self::assertSame($expect['bodyText'], $page->text());
            }
            self::assertSame($expect['sessionId'] ?? null, $page->sessionId);
            self::assertSame($expect['sessionState'] ?? null, $page->sessionState);
            self::assertSame($expect['finalUrl'] ?? null, $page->finalUrl);
            self::assertSame($expect['redirects'] ?? null, $page->redirects);
            self::assertSame($expect['retryAfterMs'] ?? null, $page->retryAfterMs);
            self::assertSame($expect['format'] ?? null, $page->format);
            self::assertSame($expect['formatReason'] ?? null, $page->formatReason);
        } else {
            try {
                $call();
                self::fail('expected an ApiException');
            } catch (ApiException $e) {
                $code = $expect['code'] ?? '';
                $key = $case['response']['status'] . ' ' . $code;
                self::assertArrayHasKey($key, self::ERROR_CLASSES, 'no expected class for ' . $key);
                self::assertSame(self::ERROR_CLASSES[$key], $e::class);
                self::assertSame($code, $e->errorCode);
                self::assertNotEmpty($e->requestId);
                self::assertSame($expect['requestId'] ?? self::responseHeader($case, 'X-DD-Request-Id'), $e->requestId);
                if (array_key_exists('retryAfterMs', $expect)) {
                    self::assertSame($expect['retryAfterMs'], $e->retryAfterMs);
                }
            }
        }

        if ($replayable && $idsValid && $request['token']) {
            $sent = $this->sentRequest();
            // The fixtures predate headerOrder: the SDK adds it in the order the headers were given.
            /** @var array{headers: array<string, list<string>>, headerOrder?: list<string>} $expected */
            $expected = json_decode($request['body'] ?? '', true);
            if ($expected['headers'] !== []) {
                $expected['headerOrder'] = array_keys($expected['headers']);
            }
            self::assertEquals($expected, json_decode((string) $sent->getBody(), true));
            self::assertSame($requestId, $sent->getHeaderLine('X-DD-Request-Id'));
            self::assertSame($sessionId ?? '', $sent->getHeaderLine('X-DD-Session-Id'));
            self::assertSame('Bearer ddr_contract_key', $sent->getHeaderLine('Authorization'));
        }
    }

    /**
     * The fixture's answer, headers in order with duplicates kept.
     *
     * @param ContractCase $case
     */
    public static function response(array $case): Response
    {
        $response = new Response($case['response']['status'], [], (string) base64_decode($case['response']['bodyBase64'], true));
        foreach ($case['response']['headers'] as [$name, $value]) {
            $response = $response->withAddedHeader($name, $value);
        }

        return $response;
    }

    /**
     * First value of a header of the fixture's answer, looked up case-insensitively.
     *
     * @param ContractCase $case
     */
    private static function responseHeader(array $case, string $name): ?string
    {
        foreach ($case['response']['headers'] as [$header, $value]) {
            if (strcasecmp($header, $name) === 0) {
                return $value;
            }
        }

        return null;
    }
}
