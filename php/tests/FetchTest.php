<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\AbsentException;
use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\AuthenticationException;
use DoubleCrawl\Exception\ConfigurationException;
use DoubleCrawl\Exception\RateLimitException;
use DoubleCrawl\Exception\RefusedException;
use DoubleCrawl\Exception\ValidationException;
use DoubleCrawl\Page;
use GuzzleHttp\Exception\ConnectException;
use GuzzleHttp\Psr7\Request;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;

final class FetchTest extends TestCase
{
    use MocksHttp;

    protected function tearDown(): void
    {
        self::clearKeyEnvironment();
    }

    /** @return iterable<string, array{\Closure(DoubleCrawl): Page, string}> */
    public static function invalidArguments(): iterable
    {
        yield 'url: other scheme' => [fn(DoubleCrawl $c) => $c->fetch('ftp://example.com/'), 'url'];
        yield 'url: relative' => [fn(DoubleCrawl $c) => $c->fetch('/menu'), 'url'];
        yield 'url: no host' => [fn(DoubleCrawl $c) => $c->fetch('https://'), 'url'];
        yield 'url: only a port' => [fn(DoubleCrawl $c) => $c->fetch('https://:80/'), 'url'];
        yield 'url: empty host after user' => [fn(DoubleCrawl $c) => $c->fetch('https://user@/x'), 'url'];
        yield 'url: only user and port' => [fn(DoubleCrawl $c) => $c->fetch('https://user:pw@:80/'), 'url'];
        yield 'url: space' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/a b'), 'url must not contain whitespace'];
        yield 'url: NUL' => [fn(DoubleCrawl $c) => $c->fetch("https://example.com/\0"), 'url must not contain whitespace'];
        yield 'url: DEL' => [fn(DoubleCrawl $c) => $c->fetch("https://example.com/\x7f"), 'url must not contain whitespace'];
        yield 'url: port not digits' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com:abc/'), 'url must have a port'];
        yield 'url: port 0' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com:0/'), 'url must have a port'];
        yield 'url: port over 65535' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com:70000/'), 'url must have a port'];
        yield 'header name' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', headers: ['Bad Header' => 'x']), 'header'];
        /** @phpstan-ignore argument.type */
        yield 'header name: int key' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', headers: ['text/html']), 'header name'];
        /** @phpstan-ignore argument.type */
        yield 'header value: not a string' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', headers: ['X-Count' => 1]), 'list of strings'];
        /** @phpstan-ignore argument.type */
        yield 'header value: list item not a string' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', headers: ['Accept' => ['a', null]]), 'list of strings'];
        yield 'session id' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', sessionId: 'has spaces'), 'sessionId'];
        yield 'request id' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', requestId: str_repeat('a', 129)), 'requestId'];
        yield 'country' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', country: 'DEU'), 'country'];
        yield 'redirect' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', redirect: 'never'), 'redirect'];
        yield 'format' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', format: 'pdf'), 'format'];
        yield 'content' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', format: 'markdown', content: 'article'), 'content'];
        yield 'content main without format' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', content: 'main'), 'content main'];
        yield 'content main with raw' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', format: 'raw', content: 'main'), 'content main'];
        yield 'timeout' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', timeout: 10.0), '85 s'];
        yield 'timeout: just under 90 s' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', timeout: 89.999), '85 s'];
        yield 'timeout: infinite' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', timeout: INF), 'timeout'];
        yield 'timeout: not a number' => [fn(DoubleCrawl $c) => $c->fetch('https://example.com/', timeout: NAN), 'timeout'];
    }

    /** @param \Closure(DoubleCrawl): Page $fetch */
    #[DataProvider('invalidArguments')]
    public function testValidationRejects(\Closure $fetch, string $messagePart): void
    {
        try {
            $fetch($this->client([]));
            self::fail('expected ValidationException');
        } catch (ValidationException $e) {
            self::assertStringContainsString($messagePart, $e->getMessage());
        }
        self::assertSame([], $this->history);
    }

    /** @return iterable<string, array{string}> */
    public static function lenientUrls(): iterable
    {
        yield 'non-ASCII host and path' => ['https://bücher.example/straße?q=ü'];
        yield 'invalid percent-escape' => ['https://example.com/%zz'];
        yield 'bare percent signs' => ['https://example.com/50%-off#a%'];
        yield 'upper-case scheme, port and user' => ['HTTP://user:pw@example.com:65535/'];
        yield 'empty port' => ['https://example.com:/'];
        yield 'IPv6 host' => ['http://[::1]:8080/'];
    }

    #[DataProvider('lenientUrls')]
    public function testUrlSentUnchanged(string $url): void
    {
        $this->client([self::target()])->fetch($url);

        self::assertSame($url, $this->sentPayload()['url']);
    }

    public function testAttemptGetsTheCallsRemainingTime(): void
    {
        $this->client([self::target()])->fetch('https://example.com/');

        $timeout = $this->history[0]['options']['timeout'];
        self::assertIsFloat($timeout);
        self::assertGreaterThan(94.0, $timeout);
        self::assertLessThanOrEqual(95.0, $timeout);
    }

    public function testTimeoutOfExactly90Accepted(): void
    {
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', timeout: 90.0, httpClient: $this->http([self::target(), self::target()]));

        $client->fetch('https://example.com/');
        $client->fetch('https://example.com/', timeout: 90.0);

        self::assertCount(2, $this->history);
    }

    public function testRequestBodyShape(): void
    {
        $this->client([self::target(), self::target()])->fetch('https://example.com/');
        $this->client([self::target()])->fetch(
            'https://example.com/a',
            method: 'post',
            headers: ['Accept' => 'text/html'],
            body: 'héllo',
            country: 'DE',
            sessionId: 's-1',
            redirect: 'manual',
            requestId: 'req-1',
        );

        self::assertSame(
            '{"url":"https://example.com/","method":"GET","headers":{}}',
            (string) $this->request(0)->getBody(),
        );
        self::assertSame(
            '{"url":"https://example.com/a","method":"POST","headers":{"Accept":["text/html"]},"headerOrder":["Accept"],'
            . '"body":"' . base64_encode('héllo') . '","country":"de","redirect":"manual"}',
            (string) $this->request(1)->getBody(),
        );
        $request = $this->request(1);
        self::assertSame('POST', $request->getMethod());
        self::assertSame('https://api.doublecrawl.com/request', (string) $request->getUri());
        self::assertSame('application/json', $request->getHeaderLine('Content-Type'));
        self::assertSame('req-1', $request->getHeaderLine('X-DD-Request-Id'));
        self::assertSame('s-1', $request->getHeaderLine('X-DD-Session-Id'));
        self::assertMatchesRegularExpression('/^[0-9a-f]{32}$/', $this->request(0)->getHeaderLine('X-DD-Request-Id'));
        self::assertFalse($this->request(0)->hasHeader('X-DD-Session-Id'));
    }

    public function testEmptyMethodIsGet(): void
    {
        $client = $this->client([new Response(500, ['X-DD-Answered-By' => 'double-router'], '{"code":"internal_error"}'), self::target()], maxRetries: 1);

        $client->fetch('https://example.com/', method: '');

        self::assertCount(2, $this->history, 'retried as a GET');
        $payload = json_decode((string) $this->request(0)->getBody(), true);
        self::assertIsArray($payload);
        self::assertSame('GET', $payload['method']);
    }

    public function testRedirectFollowIsOmitted(): void
    {
        $this->client([self::target()])->fetch('https://example.com/', redirect: 'follow');

        self::assertArrayNotHasKey('redirect', $this->sentPayload());
    }

    public function testFormatAndContentSent(): void
    {
        $this->client([self::target()])->fetch('https://example.com/', format: 'markdown', content: 'main');

        $payload = $this->sentPayload();
        self::assertSame('markdown', $payload['format']);
        self::assertSame('main', $payload['content']);
    }

    public function testFormatHeadersRead(): void
    {
        $client = $this->client([
            self::target(headers: ['X-DD-Format' => 'raw', 'X-DD-Format-Reason' => 'not_html']),
            self::target(),
        ]);

        $page = $client->fetch('https://example.com/', format: 'markdown');
        self::assertSame('raw', $page->format);
        self::assertSame('not_html', $page->formatReason);
        $page = $client->fetch('https://example.com/');
        self::assertNull($page->format);
        self::assertNull($page->formatReason);
        self::assertSame('{"url":"https://example.com/","method":"GET","headers":{}}', (string) $this->request(1)->getBody());
    }

    public function testTextReplacesInvalidUtf8(): void
    {
        $page = $this->client([self::target(body: "caf\xE9 ok")])->fetch('https://example.com/');

        self::assertSame("caf\u{FFFD} ok", $page->text());
        self::assertSame("caf\xE9 ok", $page->body);
    }

    public function testBinaryBodyBytesExact(): void
    {
        $bytes = implode('', array_map('chr', range(0, 255)));

        $page = $this->client([self::target(body: $bytes)])->fetch('https://example.com/');

        self::assertSame($bytes, $page->body);
    }

    public function testMultiValueHeadersSentInOrder(): void
    {
        $this->client([self::target()])->fetch('https://example.com/', headers: [
            'Accept' => ['text/html', 'application/json'],
            'Cookie' => ['a=1', 'b=2'],
        ]);

        self::assertSame(
            ['Accept' => ['text/html', 'application/json'], 'Cookie' => ['a=1', 'b=2']],
            $this->sentPayload()['headers'],
        );
    }

    public function testHeaderOrderSentAsGiven(): void
    {
        $this->client([self::target()])->fetch('https://example.com/', headers: [
            'X-Zeta' => 'z',
            'Cookie' => ['a=1', 'b=2'],
            'Accept' => 'text/html',
        ]);

        self::assertSame(['X-Zeta', 'Cookie', 'Accept'], $this->sentPayload()['headerOrder']);
    }

    public function testHeaderOrderCappedAt64(): void
    {
        $names = array_map(fn(int $i): string => 'X-H' . $i, range(1, 70));
        $this->client([self::target()])->fetch('https://example.com/', headers: array_fill_keys($names, 'v'));

        $payload = $this->sentPayload();
        self::assertSame(array_slice($names, 0, 64), $payload['headerOrder']);
        self::assertIsArray($payload['headers']);
        self::assertCount(70, $payload['headers']);
    }

    public function testNoHeaderOrderWithoutHeaders(): void
    {
        $this->client([self::target()])->fetch('https://example.com/');

        self::assertArrayNotHasKey('headerOrder', $this->sentPayload());
    }

    public function testListHeaderValuesSentAsList(): void
    {
        $this->client([self::target()])->fetch('https://example.com/', headers: ['Accept' => [2 => 'text/html', 5 => 'text/plain']]);

        self::assertSame(['Accept' => ['text/html', 'text/plain']], $this->sentPayload()['headers']);
    }

    public function testNoAcceptEncodingByDefault(): void
    {
        $this->client([self::target()])->fetch('https://example.com/');

        self::assertSame([], $this->sentPayload()['headers']);
        self::assertFalse($this->sentRequest()->hasHeader('Accept-Encoding'));
        self::assertFalse($this->history[0]['options']['decode_content']);
    }

    public function testGzipDecodedAndHeadersCleaned(): void
    {
        $encoded = [
            'gzip' => gzencode('hello gzip'),
            'deflate' => gzcompress('hello zlib'),
            'Deflate' => gzdeflate('hello raw'),
        ];
        $client = $this->client(array_map(
            fn(string $encoding): Response => self::target(body: (string) $encoded[$encoding], headers: [
                'Content-Encoding' => $encoding,
                'Content-Length' => (string) strlen((string) $encoded[$encoding]),
                'Content-Type' => 'text/plain',
            ]),
            array_keys($encoded),
        ));

        foreach (['hello gzip', 'hello zlib', 'hello raw'] as $text) {
            $page = $client->fetch('https://example.com/');
            self::assertSame($text, $page->body);
            self::assertSame(['text/plain'], $page->headers['content-type']);
            self::assertArrayNotHasKey('content-encoding', $page->headers);
            self::assertArrayNotHasKey('content-length', $page->headers);
            self::assertNull($page->header('Content-Encoding'));
        }
    }

    public function testRaiseForOutcome(): void
    {
        $client = $this->client([
            self::target(),
            self::target(404, outcome: 'absent'),
            self::target(403, outcome: 'refused'),
            self::target(414, outcome: 'request_error'),
        ]);

        $page = $client->fetch('https://example.com/');
        self::assertSame($page, $page->raiseForOutcome());

        $absent = $client->fetch('https://example.com/');
        try {
            $absent->raiseForOutcome();
            self::fail('expected AbsentException');
        } catch (AbsentException $e) {
            self::assertSame($absent, $e->page);
        }

        foreach (['refused', 'request_error'] as $outcome) {
            $refused = $client->fetch('https://example.com/');
            try {
                $refused->raiseForOutcome();
                self::fail('expected RefusedException for ' . $outcome);
            } catch (RefusedException $e) {
                self::assertSame($refused, $e->page);
            }
        }
    }

    public function testErrorTextHasNoKey(): void
    {
        $key = 'ddr_secret_0123456789abcdef';
        $client = $this->client([new Response(401, ['X-DD-Answered-By' => 'double-router', 'X-DD-Request-Id' => 'req-9'], json_encode([
            'code' => 'unauthorized',
            'error' => 'missing or unknown bearer token',
            'requestId' => 'req-9',
        ], JSON_THROW_ON_ERROR))], $key);

        try {
            $client->fetch('https://example.com/');
            self::fail('expected AuthenticationException');
        } catch (AuthenticationException $e) {
            self::assertSame('missing or unknown bearer token (status 401, code unauthorized, request id req-9)', $e->getMessage());
            self::assertSame('req-9', $e->requestId);
            self::assertStringNotContainsString($key, $e->getMessage());
            self::assertStringNotContainsString($key, (string) $e);
        }
    }

    public function testDumpedClientHasNoKey(): void
    {
        $client = new DoubleCrawl(apiKey: 'ddr_SECRETKEY', billingKey: 'dcb_SECRETKEY');
        ob_start();
        var_dump($client);
        $dump = ob_get_clean() . print_r($client, true) . print_r($client->billing, true);

        self::assertStringNotContainsString('SECRETKEY', $dump);
        self::assertStringContainsString(DoubleCrawl::DEFAULT_BASE_URL, $dump);
    }

    public function testMissingApiKeyConfigurationError(): void
    {
        putenv('DOUBLECRAWL_API_KEY');
        $client = $this->client([], null);

        $this->expectException(ConfigurationException::class);
        try {
            $client->fetch('https://example.com/');
        } finally {
            self::assertSame([], $this->history);
        }
    }

    public function testEmptyApiKeyIsMissing(): void
    {
        putenv('DOUBLECRAWL_API_KEY');
        try {
            $this->client([], '')->fetch('https://example.com/');
            self::fail('expected ConfigurationException');
        } catch (ConfigurationException) {
            self::assertSame([], $this->history);
        }

        putenv('DOUBLECRAWL_API_KEY=ddr_from_env');
        $this->client([self::target()], '')->fetch('https://example.com/');
        self::assertSame('Bearer ddr_from_env', $this->sentRequest()->getHeaderLine('Authorization'));
    }

    /** @return iterable<string, array{\Closure(): DoubleCrawl, string}> */
    public static function keysWithControlCharacters(): iterable
    {
        yield 'api key argument' => [fn() => new DoubleCrawl(apiKey: "ddr_SECRETKEY\r\nX-Injected: 1"), 'apiKey'];
        yield 'billing key argument' => [fn() => new DoubleCrawl(billingKey: "dcb_SECRETKEY\x00tail"), 'billingKey'];
        yield 'api key environment variable' => [function (): DoubleCrawl {
            putenv("DOUBLECRAWL_API_KEY=ddr_SECRETKEY\x7ftail");

            return new DoubleCrawl();
        }, 'DOUBLECRAWL_API_KEY'];
        yield 'billing key environment variable' => [function (): DoubleCrawl {
            putenv("DOUBLECRAWL_BILLING_KEY=dcb_SECRETKEY\ttail");

            return new DoubleCrawl();
        }, 'DOUBLECRAWL_BILLING_KEY'];
    }

    /** @param \Closure(): DoubleCrawl $build */
    #[DataProvider('keysWithControlCharacters')]
    public function testKeyWithControlCharacterRejected(\Closure $build, string $name): void
    {
        try {
            $build();
            self::fail('expected ConfigurationException');
        } catch (ConfigurationException $e) {
            self::assertStringContainsString($name, $e->getMessage());
            self::assertStringNotContainsString('SECRETKEY', $e->getMessage());
            if (PHP_VERSION_ID >= 80200) {
                // From 8.2, #[\SensitiveParameter] keeps the key out of the trace too.
                self::assertStringNotContainsString('SECRETKEY', (string) $e);
            }
        }
    }

    public function testKeysStrippedOfSurroundingWhitespace(): void
    {
        $http = $this->http([self::target(), new Response(200, [], '{"items": []}')]);
        $client = new DoubleCrawl(apiKey: "  ddr_from_file\n", billingKey: "\tdcb_from_file\r\n", httpClient: $http);

        $client->fetch('https://example.com/');
        $client->billing->keys();

        self::assertSame('Bearer ddr_from_file', $this->request(0)->getHeaderLine('Authorization'));
        self::assertSame('Bearer dcb_from_file', $this->request(1)->getHeaderLine('Authorization'));
    }

    public function testBlankKeyIsMissing(): void
    {
        $this->expectException(ConfigurationException::class);
        $this->client([], " \n")->fetch('https://example.com/');
    }

    /** @return iterable<string, array{\Closure(): void, string}> */
    public static function environments(): iterable
    {
        yield '$_ENV' => [function (): void {
            $_ENV['DOUBLECRAWL_API_KEY'] = 'ddr_from_env_array';
            $_SERVER['DOUBLECRAWL_API_KEY'] = 'ddr_from_server';
            putenv('DOUBLECRAWL_API_KEY=ddr_from_getenv');
        }, 'ddr_from_env_array'];
        yield '$_SERVER' => [function (): void {
            $_SERVER['DOUBLECRAWL_API_KEY'] = 'ddr_from_server';
            putenv('DOUBLECRAWL_API_KEY=ddr_from_getenv');
        }, 'ddr_from_server'];
        yield 'getenv' => [function (): void {
            putenv('DOUBLECRAWL_API_KEY=ddr_from_getenv');
        }, 'ddr_from_getenv'];
    }

    /** @param \Closure(): void $set */
    #[DataProvider('environments')]
    public function testEnvApiKeyRead(\Closure $set, string $expected): void
    {
        $set();

        $this->client([self::target()], null)->fetch('https://example.com/');

        self::assertSame('Bearer ' . $expected, $this->sentRequest()->getHeaderLine('Authorization'));
    }

    public function testSetCookieValuesKeptApart(): void
    {
        $page = $this->client([self::target(headers: ['Set-Cookie' => ['a=1; Path=/', 'b=2, c']])])->fetch('https://example.com/');

        self::assertSame(['a=1; Path=/', 'b=2, c'], $page->headers['set-cookie']);
        self::assertSame('a=1; Path=/', $page->header('Set-Cookie'));
    }

    public function testOversizedGzipKeptAsSent(): void
    {
        $deflate = deflate_init(ZLIB_ENCODING_GZIP);
        self::assertNotFalse($deflate);
        $encoded = '';
        $chunk = str_repeat("\0", 1 << 20);
        for ($i = 0; $i < 16; $i++) {
            $encoded .= deflate_add($deflate, $chunk, ZLIB_NO_FLUSH);
        }
        $encoded .= deflate_add($deflate, "\0", ZLIB_FINISH);

        $page = $this->client([self::target(body: $encoded, headers: ['Content-Encoding' => 'gzip'])])->fetch('https://example.com/');

        self::assertSame($encoded, $page->body);
        self::assertSame('gzip', $page->header('Content-Encoding'));
    }

    /** @return iterable<string, array{array<string, string>}> */
    public static function unusableRetryAdvice(): iterable
    {
        foreach (['negative' => '-1', 'fraction' => '1.5', 'overflow' => '99999999999999999999', 'text' => 'soon'] as $kind => $value) {
            yield 'X-DD-Retry-After-Ms ' . $kind => [['X-DD-Retry-After-Ms' => $value]];
            yield 'Retry-After ' . $kind => [['Retry-After' => $value]];
        }
        yield 'Retry-After whose milliseconds overflow' => [['Retry-After' => (string) PHP_INT_MAX]];
    }

    /** @param array<string, string> $headers */
    #[DataProvider('unusableRetryAdvice')]
    public function testUnusableRetryAdviceIsAbsent(array $headers): void
    {
        $error = new Response(429, $headers + ['X-DD-Answered-By' => 'double-router'], '{"code": "rate_limited", "error": "slow down"}');
        $client = $this->client([$error, self::target(headers: $headers)]);

        try {
            $client->fetch('https://example.com/');
            self::fail('expected RateLimitException');
        } catch (RateLimitException $e) {
            self::assertNull($e->retryAfterMs);
        }
        self::assertNull($client->fetch('https://example.com/')->retryAfterMs);
    }

    public function testEnvApiKeyUsed(): void
    {
        putenv('DOUBLECRAWL_API_KEY=ddr_from_env');

        $this->client([self::target()], null)->fetch('https://example.com/');

        self::assertSame('Bearer ddr_from_env', $this->sentRequest()->getHeaderLine('Authorization'));
    }

    public function testOptionApiKeyWinsOverEnv(): void
    {
        putenv('DOUBLECRAWL_API_KEY=ddr_from_env');

        $this->client([self::target()], 'ddr_from_option')->fetch('https://example.com/');

        self::assertSame('Bearer ddr_from_option', $this->sentRequest()->getHeaderLine('Authorization'));
    }

    public function testUserAgent(): void
    {
        $this->client([self::target()])->fetch('https://example.com/');

        self::assertSame('doublecrawl-sdk-php/' . DoubleCrawl::VERSION, $this->sentRequest()->getHeaderLine('User-Agent'));
    }

    public function testBaseUrlOption(): void
    {
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: 'http://localhost:8080/', httpClient: $this->http([self::target()]));

        $client->fetch('https://example.com/');

        self::assertSame('http://localhost:8080/request', (string) $this->sentRequest()->getUri());
    }

    public function testMissingAnsweredByIsConnectionError(): void
    {
        $client = $this->client([new Response(502, [], 'Bad Gateway')]);

        try {
            $client->fetch('https://example.com/');
            self::fail('expected ApiConnectionException');
        } catch (ApiConnectionException $e) {
            self::assertSame(502, $e->status);
        }
    }

    public function testTransportFailureIsConnectionError(): void
    {
        $client = $this->client([new ConnectException('connection refused', new Request('POST', 'http://localhost/request'))]);

        try {
            $client->fetch('https://example.com/');
            self::fail('expected ApiConnectionException');
        } catch (ApiConnectionException $e) {
            self::assertNull($e->status);
            self::assertInstanceOf(ConnectException::class, $e->getPrevious());
        }
    }

    /** @return iterable<string, array{\Closure(): DoubleCrawl, string}> */
    public static function invalidOptions(): iterable
    {
        yield 'base URL: scheme' => [fn() => new DoubleCrawl(baseUrl: 'ftp://example.com'), 'baseUrl'];
        yield 'billing base URL: no scheme' => [fn() => new DoubleCrawl(billingBaseUrl: 'localhost:3000'), 'billingBaseUrl'];
        yield 'billing base URL: no host' => [fn() => new DoubleCrawl(billingBaseUrl: 'https://'), 'billingBaseUrl'];
        yield 'base URL: only a port' => [fn() => new DoubleCrawl(baseUrl: 'https://:80/'), 'baseUrl'];
        yield 'base URL: empty host after user' => [fn() => new DoubleCrawl(baseUrl: 'https://user@/x'), 'baseUrl'];
        yield 'base URL: only user and port' => [fn() => new DoubleCrawl(baseUrl: 'https://user:pw@:80/'), 'baseUrl'];
        yield 'base URL: space' => [fn() => new DoubleCrawl(baseUrl: 'https://api.example.com /'), 'baseUrl must not contain whitespace'];
        yield 'billing base URL: NUL' => [fn() => new DoubleCrawl(billingBaseUrl: "https://example.com/\0"), 'billingBaseUrl must not contain whitespace'];
        yield 'base URL: port not digits' => [fn() => new DoubleCrawl(baseUrl: 'https://api.example.com:abc'), 'baseUrl must have a port'];
        yield 'base URL: port 0' => [fn() => new DoubleCrawl(baseUrl: 'https://api.example.com:0'), 'baseUrl must have a port'];
        yield 'base URL: port over 65535' => [fn() => new DoubleCrawl(baseUrl: 'https://api.example.com:99999'), 'baseUrl must have a port'];
        yield 'base URL: query' => [fn() => new DoubleCrawl(baseUrl: 'https://api.example.com?x=1'), 'baseUrl must not have a query or fragment'];
        yield 'base URL: bracket in host' => [fn() => new DoubleCrawl(baseUrl: 'https://a]b'), 'baseUrl'];
        yield 'base URL: backslash in host' => [fn() => new DoubleCrawl(baseUrl: 'https://ho\\st'), 'baseUrl'];
        yield 'billing base URL: fragment' => [fn() => new DoubleCrawl(billingBaseUrl: 'https://app.example.com/api/v1#top'), 'billingBaseUrl must not have a query or fragment'];
        yield 'timeout infinite' => [fn() => new DoubleCrawl(timeout: INF), 'timeout'];
        yield 'billing timeout infinite' => [fn() => new DoubleCrawl(billingTimeout: INF), 'billingTimeout'];
        yield 'timeout under 90 s' => [fn() => new DoubleCrawl(timeout: 20.0), '85 s'];
        yield 'timeout just under 90 s' => [fn() => new DoubleCrawl(timeout: 89.999), '85 s'];
        yield 'timeout not a number' => [fn() => new DoubleCrawl(timeout: NAN), 'timeout'];
        yield 'billing timeout zero' => [fn() => new DoubleCrawl(billingTimeout: 0.0), 'billingTimeout'];
        yield 'billing timeout not a number' => [fn() => new DoubleCrawl(billingTimeout: NAN), 'billingTimeout'];
        yield 'max retries negative' => [fn() => new DoubleCrawl(maxRetries: -1), 'maxRetries'];
    }

    /** @param \Closure(): DoubleCrawl $build */
    #[DataProvider('invalidOptions')]
    public function testClientOptionsRejected(\Closure $build, string $messagePart): void
    {
        try {
            $build();
            self::fail('expected ConfigurationException');
        } catch (ConfigurationException $e) {
            self::assertStringContainsString($messagePart, $e->getMessage());
        }
    }

    public function testBaseUrlWithPercentAccepted(): void
    {
        $this->expectNotToPerformAssertions();
        new DoubleCrawl(baseUrl: 'https://example.com/50%-off', billingBaseUrl: 'https://example.com/%zz');
    }
}
