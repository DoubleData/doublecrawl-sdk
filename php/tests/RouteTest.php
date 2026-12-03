<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiTimeoutException;
use DoubleCrawl\Exception\ApiUnavailableException;
use DoubleCrawl\Exception\ConfigurationException;
use DoubleCrawl\Nodes\NodeSet;
use DoubleCrawl\Nodes\Route;
use DoubleCrawl\Nodes\Selector;
use DoubleCrawl\Transport;
use GuzzleHttp\Client;
use GuzzleHttp\Exception\ConnectException;
use GuzzleHttp\Exception\RequestException;
use GuzzleHttp\Handler\CurlHandler;
use GuzzleHttp\Handler\CurlMultiHandler;
use GuzzleHttp\Handler\StreamHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Promise\Create;
use GuzzleHttp\Promise\PromiseInterface;
use GuzzleHttp\Psr7\Request;
use GuzzleHttp\Psr7\Response;
use GuzzleHttp\Utils;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\Attributes\RequiresPhpExtension;
use PHPUnit\Framework\TestCase;
use Psr\Http\Message\RequestInterface;

/** Route scenarios S1-S18 of contract/nodes.json against a fake send and clock, then the wiring on real sockets. */
final class RouteTest extends TestCase
{
    use MocksHttp;

    private const NODES = ['10.0.0.1', '10.0.0.2', '10.0.0.3'];

    private float $now = 1000.0;
    /** @var list<float> */
    private array $slept = [];
    /** @var list<?string> the node of every send, null by hostname */
    private array $sends = [];
    /** @var list<string> nodes asked for /nodes */
    private array $asked = [];
    private int $lookups = 0;
    /** @var list<resource> */
    private array $servers = [];
    private ?string $tmp = null;

    protected function tearDown(): void
    {
        foreach ($this->servers as $server) {
            proc_terminate($server);
            proc_close($server);
        }
        if ($this->tmp !== null) {
            foreach (glob($this->tmp . '/*') ?: [] as $file) {
                unlink($file);
            }
            rmdir($this->tmp);
        }
        foreach (['https_proxy', 'HTTPS_PROXY', 'all_proxy'] as $name) {
            putenv($name);
        }
    }

    public function testS1SessionPinsANode(): void
    {
        $route = $this->route();
        $first = (new Selector(fn(): array => self::NODES))->order('abc')[0];

        for ($i = 0; $i < 5; $i++) {
            $this->send($route, 'abc');
        }

        self::assertSame(array_fill(0, 5, $first), $this->sends);
    }

    public function testCallsWithoutASessionAreSpread(): void
    {
        $route = $this->route();

        for ($i = 0; $i < 200; $i++) {
            $this->send($route);
        }

        self::assertEqualsCanonicalizing(self::NODES, array_unique($this->sends));
    }

    /** @return iterable<string, array{ApiConnectionException}> */
    public static function neverReached(): iterable
    {
        yield 'S2 refused' => [self::refused()];
        yield 'S3 connect timeout' => [self::curlError(ConnectException::class, 28, false)];
        yield 'S4 TLS handshake failure' => [self::curlError(ConnectException::class, 35, false)];
        yield 'certificate rejected' => [self::curlError(RequestException::class, 60, false)];
    }

    #[DataProvider('neverReached')]
    public function testS2S3S4NeverReachedFailsOver(ApiConnectionException $error): void
    {
        $route = $this->route();
        [$a, $b] = (new Selector(fn(): array => self::NODES))->order('abc');

        $this->send($route, 'abc', [$a => $error]);
        $this->send($route, 'abc');

        self::assertSame([$a, $b, $b], $this->sends);
    }

    public function testS5ResetGoesToTheRetryPolicy(): void
    {
        $route = $this->route();
        [$a, $b] = (new Selector(fn(): array => self::NODES))->order('abc');
        $reset = self::curlError(RequestException::class, 56, true);

        try {
            $this->send($route, 'abc', [$a => $reset]);
            self::fail('expected the reset');
        } catch (ApiConnectionException $e) {
            self::assertSame($reset, $e);
        }
        $this->send($route, 'abc');

        self::assertSame([$a, $b], $this->sends, 'not failed over, then left out');
    }

    public function testS6ReadTimeoutAndTheBlackHoleWindow(): void
    {
        $route = $this->route();
        [$a, $b] = (new Selector(fn(): array => self::NODES))->order('abc');
        $timeout = new ApiTimeoutException('late');

        $this->sendExpecting($route, $timeout, 'abc', [$a => $timeout]);
        $this->send($route, 'abc');
        self::assertSame([$a, $b], $this->sends, 'a timeout with no success is a black hole');

        $route = $this->route(['10.0.0.9']);
        $this->send($route);
        $this->now += 9;
        $this->sendExpecting($route, $timeout, null, ['10.0.0.9' => $timeout]);
        $this->send($route);
        self::assertSame(['10.0.0.9', '10.0.0.9', '10.0.0.9'], array_slice($this->sends, 2), 'a node that succeeded 9 s before stays');
    }

    public function testS7AnyAnswerIsASuccess(): void
    {
        $route = $this->route(['10.0.0.1']);
        $timeout = new ApiTimeoutException('late');

        $answer = $route->send(null, $this->now + 95, true, null, fn(?string $ip): Response => new Response(502));
        $this->now += 5;
        $this->sendExpecting($route, $timeout, null, ['10.0.0.1' => $timeout]);
        $this->send($route);

        self::assertSame(502, $answer->getStatusCode());
        self::assertSame(['10.0.0.1', '10.0.0.1'], $this->sends, 'the 502 counted as a success, so no black hole');
    }

    public function testS8AllFailedQueueUntilABackoffEnds(): void
    {
        $route = $this->route();
        $refused = array_fill_keys(self::NODES, self::refused());

        $this->send($route, null, $refused, 200.0);

        self::assertCount(4, $this->sends);
        self::assertEqualsWithDelta(5.0, array_sum($this->slept), 0.001);
    }

    public function testS9QueueFull(): void
    {
        $route = null;
        $depth = 0;
        $messages = [];
        $refuse = fn(?string $ip): Response => throw self::refused();
        $route = $this->route(['10.0.0.1'], sleep: function (float $seconds) use (&$route, &$depth, &$messages, $refuse): void {
            if ($messages === [] && $depth < Route::QUEUE_MAX) {
                $depth++;
                // Another call of the same client comes in while this one waits.
                $this->assertInstanceOf(Route::class, $route);
                $messages[] = self::unavailable(fn() => $route->send(null, $this->now + 200, true, null, $refuse))->getMessage();
            }
            $this->now += $seconds;
        });

        self::unavailable(fn() => $route->send(null, $this->now + 200, true, null, $refuse));

        // The deepest call met the full queue; the others waited and ran out.
        self::assertCount(Route::QUEUE_MAX, $messages);
        self::assertStringContainsString('1000 calls already wait', $messages[0]);
        self::assertCount(1, preg_grep('/already wait/', $messages) ?: []);
    }

    public function testS10WaitRunsOutConnectEjectedNodesTriedAgain(): void
    {
        $route = $this->route();
        $refused = array_fill_keys(self::NODES, self::refused());

        // 95 s: the wait may last 4.95 s, less than the 5 s backoff, and leaves the 90 s floor.
        $this->send($route, null, $refused);
        $this->send($route);

        self::assertCount(5, $this->sends);
        self::assertEqualsWithDelta(4.95, array_sum($this->slept), 0.001);
    }

    public function testS11WaitCannotStart(): void
    {
        $route = $this->route();
        $last = null;
        $refuse = function (?string $ip) use (&$last): Response {
            $this->sends[] = $ip;
            throw $last = self::refused();
        };

        $e = self::unavailable(fn() => $route->send(null, $this->now + 90.03, true, null, $refuse));

        self::assertSame($last, $e->getPrevious());
        self::assertSame('could not connect to api.test: less than 90 s of the call\'s timeout left; retry later', $e->getMessage());
        self::assertCount(3, $this->sends);
        self::assertSame([], $this->slept);
    }

    public function testS12DnsGivesNothing(): void
    {
        $route = $this->route(null, lookup: []);

        $this->send($route);
        $this->now += 4;
        $this->send($route);
        $this->now += 1;
        $this->send($route);

        self::assertSame([null, null, null], $this->sends);
        self::assertSame(2, $this->lookups, 'read again after 5 s');
    }

    public function testS13NotServedKeepsDnsEvery30Seconds(): void
    {
        $route = $this->route(null, fn(string $ip): string => NodeSet::NOT_SERVED, ['10.0.0.1', '10.0.0.2']);

        $this->send($route);
        $this->now += 30;
        $this->send($route, 'abc', [(new Selector(fn(): array => ['10.0.0.1', '10.0.0.2']))->order('abc')[0] => self::refused()]);
        $this->now += 6;
        $this->send($route);
        $this->now += 24;
        $this->send($route);

        self::assertCount(2, $this->asked, 'an ejection does not hurry a router without /nodes');
        self::assertSame(3, $this->lookups);
    }

    public function testS14NodesBecomesTheSource(): void
    {
        $route = $this->route(null, fn(string $ip): array => ['10.0.0.2', '10.0.0.3'], ['10.0.0.1', '10.0.0.2']);

        for ($i = 0; $i < 4; $i++) {
            $this->send($route);
            $this->now += 30;
        }
        for ($i = 0; $i < 50; $i++) {
            $this->send($route);
        }

        self::assertSame(1, $this->lookups);
        self::assertCount(4, $this->asked);
        self::assertNotContains('10.0.0.1', array_slice($this->sends, 3), 'gone after the third answer without it');
        self::assertContains('10.0.0.3', $this->sends);
    }

    public function testS15NodesAnswerEndsAConnectEjection(): void
    {
        $route = $this->route(null, fn(string $ip): array => ['10.0.0.1'], ['10.0.0.1']);
        $this->send($route);
        $this->now += 3;

        $this->send($route, null, ['10.0.0.1' => self::refused()], 200.0);

        self::assertSame(['10.0.0.1', '10.0.0.1', '10.0.0.1'], $this->sends);
        self::assertEqualsWithDelta(2.0, array_sum($this->slept), 0.001, 'released by the answer, 3 s before the backoff ends');
        self::assertSame(['10.0.0.1'], $this->asked);
    }

    public function testS16NoFailoverUnderTheFloor(): void
    {
        $route = $this->route();
        $refused = self::refused();
        $slowRefusal = function (?string $ip) use ($refused): Response {
            $this->sends[] = $ip;
            $this->now += 1;
            throw $refused;
        };

        $e = self::unavailable(fn() => $route->send(null, $this->now + 90.5, true, null, $slowRefusal));
        self::assertSame($refused, $e->getPrevious());
        self::assertCount(1, $this->sends, 'the first send is exempt, the failover is not');

        $e = self::unavailable(fn() => $route->send(null, $this->now + 89.0, false, $refused, $slowRefusal));
        self::assertSame($refused, $e->getPrevious());
        self::assertCount(1, $this->sends, 'a later send under the floor sends nothing');
    }

    public function testASendAfterAWaitIsNotExemptFromTheFloor(): void
    {
        $slowAnswer = function (string $ip): array {
            $this->now += 9.97;

            return ['10.0.0.1'];
        };
        $route = $this->route(null, $slowAnswer, ['10.0.0.1']);
        $this->send($route);
        self::unavailable(fn() => $this->send($route, null, ['10.0.0.1' => self::refused()], 90.0));
        self::assertSame(['10.0.0.1', '10.0.0.1'], $this->sends);

        // Every node is ejected at the start: the wait's refresh answers late, with under 90 s left.
        $e = self::unavailable(fn() => $this->send($route, null, [], 100.0));

        self::assertSame(['10.0.0.1'], $this->asked);
        self::assertStringContainsString('less than', $e->getMessage());
        self::assertSame(['10.0.0.1', '10.0.0.1'], $this->sends, 'nothing sent below the floor after the wait');
    }

    public function testS18ARetryIsANewSend(): void
    {
        $route = $this->route();
        [$a, $b] = (new Selector(fn(): array => self::NODES))->order('abc');
        $reset = self::curlError(RequestException::class, 56, true);

        $this->sendExpecting($route, $reset, 'abc', [$a => $reset]);
        $none = [];
        $route->send('abc', $this->now + 95, false, $reset, fn(?string $ip): Response => $this->answer($ip, $none));

        self::assertSame([$a, $b], $this->sends);
    }

    public function testRefreshNeedsFloorAndTwoSecondsLeft(): void
    {
        $route = $this->route(null, fn(string $ip): array => ['10.0.0.1'], ['10.0.0.1']);
        $this->send($route);
        $this->now += 30;

        $this->send($route, null, [], 91.9);
        self::assertSame([], $this->asked, 'skipped with less than 92 s left');
        $this->send($route, null, [], 92.0);
        self::assertSame(['10.0.0.1'], $this->asked);
    }

    public function testNoDnsFallbackOnceTheAskHasUsedTheBudget(): void
    {
        $slowFailure = function (string $ip): ?array {
            $this->now += 2;

            return null;
        };
        $route = $this->route(null, $slowFailure, ['10.0.0.1']);
        $this->send($route);
        $this->now += 30;

        $this->send($route, null, [], 93.0);

        self::assertSame(['10.0.0.1'], $this->asked);
        self::assertSame(1, $this->lookups, 'no DNS with less than 92 s left after the ask');
        self::assertSame(['10.0.0.1', '10.0.0.1'], $this->sends, 'the send still went to the current set');

        $this->now += 30;
        $this->send($route);
        self::assertSame(2, $this->lookups, 'the next due refresh falls back to DNS');
    }

    public function testRefreshAsksOneUsableNode(): void
    {
        $nodes = ['10.0.0.1', '10.0.0.2'];
        $route = $this->route(null, fn(string $ip): ?array => null, $nodes);
        $this->send($route);
        $this->now += 3;
        for ($i = 0; (new Selector(fn(): array => $nodes))->order("s{$i}")[0] !== '10.0.0.1'; $i++);
        $session = "s{$i}";
        $this->send($route, $session, ['10.0.0.1' => self::refused()]);
        $this->now += 2;

        $this->send($route);

        self::assertSame(['10.0.0.2'], $this->asked, 'one node, a usable one, and DNS when it gives nothing');
        self::assertSame(2, $this->lookups);
    }

    public function testFixedNodesAreNeverRefreshed(): void
    {
        $route = $this->route(['10.0.0.1']);

        $this->send($route);
        $this->now += 100;
        $this->send($route);

        self::assertSame(0, $this->lookups);
        self::assertSame([], $this->asked);
    }

    public function testNodesOptionValidated(): void
    {
        foreach ([['10.0.0.256'], ['::1'], [' 10.0.0.1'], [7], ['api.doublecrawl.com']] as $nodes) {
            try {
                new DoubleCrawl(nodes: $nodes); // @phpstan-ignore argument.type (what an unchecked caller may pass)
                self::fail('expected ConfigurationException for ' . json_encode($nodes));
            } catch (ConfigurationException $e) {
                self::assertStringContainsString('nodes', $e->getMessage());
            }
        }
    }

    /** @return iterable<string, array{\Closure(): Client, bool}> */
    public static function clients(): iterable
    {
        yield 'Guzzle default' => [fn(): Client => new Client(), true];
        yield 'default stack in a HandlerStack' => [fn(): Client => new Client(['handler' => HandlerStack::create(Utils::chooseHandler())]), true];
        yield 'CurlHandler' => [fn(): Client => new Client(['handler' => HandlerStack::create(new CurlHandler())]), true];
        yield 'CurlMultiHandler, bare' => [fn(): Client => new Client(['handler' => new CurlMultiHandler()]), true];
        yield 'StreamHandler' => [fn(): Client => new Client(['handler' => HandlerStack::create(new StreamHandler())]), false];
        yield 'own callable' => [fn(): Client => new Client(['handler' => fn(RequestInterface $r, array $o): PromiseInterface => Create::promiseFor(new Response())]), false];
        yield 'proxy option' => [fn(): Client => new Client(['proxy' => 'http://proxy.test:3128']), false];
        yield 'https proxy option' => [fn(): Client => new Client(['proxy' => ['https' => 'http://proxy.test:3128']]), false];
        yield 'http proxy only' => [fn(): Client => new Client(['proxy' => ['http' => 'http://proxy.test:3128']]), true];
        yield 'curl options' => [fn(): Client => new Client(['curl' => [CURLOPT_RESOLVE => ['api.doublecrawl.com:443:127.0.0.1']]]), false];
        yield 'stream option' => [fn(): Client => new Client(['stream' => true]), false];
    }

    /** @param \Closure(): Client $client */
    #[DataProvider('clients')]
    #[RequiresPhpExtension('curl')]
    public function testS17ClientsThatCanBeRouted(\Closure $client, bool $routable): void
    {
        self::assertSame($routable, (new Transport($client()))->routable((new Request('GET', 'https://api.doublecrawl.com/request'))->getUri()));
    }

    /** @return iterable<string, array{string}> */
    public static function proxyVariables(): iterable
    {
        yield 'https_proxy' => ['https_proxy'];
        yield 'HTTPS_PROXY' => ['HTTPS_PROXY'];
        yield 'all_proxy' => ['all_proxy'];
    }

    #[DataProvider('proxyVariables')]
    #[RequiresPhpExtension('curl')]
    public function testS17ProxyEnvironmentGoesByHostname(string $name): void
    {
        $transport = new Transport(new Client());
        $uri = (new Request('GET', 'https://api.doublecrawl.com/request'))->getUri();
        self::assertTrue($transport->routable($uri));

        putenv($name . '=http://proxy.test:3128');

        self::assertFalse($transport->routable($uri));
    }

    #[RequiresPhpExtension('curl')]
    public function testNodeSendsCarryConnectToAndTheConnectLimit(): void
    {
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', nodes: ['10.0.0.1'], httpClient: $this->fakeCurl(fn(): Response => self::target()));

        $client->fetch('https://example.com/');

        self::assertSame(['api.doublecrawl.com:443:10.0.0.1:443'], $this->option(0, 'curl', CURLOPT_CONNECT_TO));
        if (self::keepsAlive()) {
            // 288 is CURLOPT_MAXAGE_CONN, which PHP 8.1, where the linters run, does not define.
            self::assertSame(4, $this->option(0, 'curl', 288));
            self::assertNull($this->option(0, 'curl', CURLOPT_FRESH_CONNECT));
        } else {
            self::assertTrue($this->option(0, 'curl', CURLOPT_FRESH_CONNECT));
            self::assertTrue($this->option(0, 'curl', CURLOPT_FORBID_REUSE));
        }
        self::assertSame(5.0, $this->option(0, 'connect_timeout'));
        self::assertSame('api.doublecrawl.com', $this->request(0)->getUri()->getHost());
    }

    public function testByHostnameSendsHaveTheConnectLimitToo(): void
    {
        $this->client([self::target()])->fetch('https://example.com/');

        self::assertSame(5.0, $this->option(0, 'connect_timeout'));
        self::assertNull($this->option(0, 'curl', CURLOPT_CONNECT_TO));
    }

    #[RequiresPhpExtension('curl')]
    public function testFailoverKeepsTheRequestId(): void
    {
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', nodes: ['10.0.0.1', '10.0.0.2'], httpClient: $this->fakeCurl(
            fn(RequestInterface $request): Response|\Throwable => count($this->history) === 1 ? self::guzzleError($request, 7, false) : self::target(),
        ));

        $client->fetch('https://example.com/', method: 'POST', requestId: 'req-9');

        self::assertCount(2, $this->history);
        self::assertSame(['req-9', 'req-9'], array_map(fn(array $sent): string => $sent['request']->getHeaderLine('X-DD-Request-Id'), $this->history));
        self::assertNotSame($this->connectTo(0), $this->connectTo(1));
    }

    #[RequiresPhpExtension('curl')]
    public function testS18RetryAfterAResetGoesToAnotherNode(): void
    {
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', maxRetries: 1, nodes: ['10.0.0.1', '10.0.0.2'], httpClient: $this->fakeCurl(
            fn(RequestInterface $request): Response|\Throwable => count($this->history) === 1 ? self::guzzleError($request, 56, true) : self::target(),
        ));

        $client->fetch('https://example.com/', requestId: 'req-9', sessionId: 'abc');

        self::assertSame('req-9.r1', $this->request(1)->getHeaderLine('X-DD-Request-Id'));
        self::assertNotSame($this->connectTo(0), $this->connectTo(1));
    }

    /** @return iterable<string, array{?ApiConnectionException, bool, bool}> last node error, idempotent, retried */
    public static function unavailableRetries(): iterable
    {
        yield 'no node tried, POST' => [null, false, true];
        yield 'refused, POST' => [self::refused(), false, true];
        yield 'connect timeout, POST' => [self::curlError(ConnectException::class, 28, false), false, false];
        yield 'connect timeout, GET' => [self::curlError(ConnectException::class, 28, false), true, true];
        yield 'certificate, GET' => [self::curlError(RequestException::class, 60, false), true, false];
    }

    #[DataProvider('unavailableRetries')]
    public function testUnavailableIsRetriedAsItsLastNodeError(?ApiConnectionException $last, bool $idempotent, bool $retried): void
    {
        $retryable = new \ReflectionMethod(DoubleCrawl::class, 'retryable');

        self::assertSame($retried, $retryable->invoke(null, new ApiUnavailableException('could not connect to api.doublecrawl.com: test; retry later', null, $last), $idempotent));
    }

    #[RequiresPhpExtension('curl')]
    public function testNodesRequest(): void
    {
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', nodes: ['10.0.0.1'], httpClient: $this->fakeCurl(
            fn(): Response => new Response(200, [], '{"nodes":[{"ip":"10.0.0.2"}]}'),
        ));

        $answer = (new \ReflectionMethod($client, 'askNodes'))->invoke($client, '10.0.0.1');

        self::assertSame(['10.0.0.2'], $answer);
        $request = $this->request(0);
        self::assertSame('GET https://api.doublecrawl.com/nodes', $request->getMethod() . ' ' . $request->getUri());
        self::assertSame('Bearer ddr_test_key', $request->getHeaderLine('Authorization'));
        self::assertSame(['api.doublecrawl.com:443:10.0.0.1:443'], $this->option(0, 'curl', CURLOPT_CONNECT_TO));
        self::assertIsFloat($timeout = $this->option(0, 'timeout'));
        self::assertEqualsWithDelta(2.0, $timeout, 0.1);
    }

    #[RequiresPhpExtension('curl')]
    public function testCertificateIsCheckedForTheBaseHost(): void
    {
        $ca = $this->certificates();
        $port = $this->server('tls', '127.0.0.1', $this->tmp . '/other.pem', $this->tmp . '/api.pem');
        $client = $this->tlsClient("https://api.test:{$port}", $ca);

        // The default certificate is for other.test; api.test's is served only to SNI api.test.
        self::assertSame("api.test:{$port}", $client->fetch('https://example.com/')->header('X-Host'));

        foreach (['other', 'ip-127'] as $wrong) {
            $port = $this->server('tls', '127.0.0.1', "{$this->tmp}/{$wrong}.pem");
            $this->assertRejected($this->tlsClient("https://api.test:{$port}", $ca));
        }
    }

    #[RequiresPhpExtension('curl')]
    public function testCertificateIsCheckedForAnIpBase(): void
    {
        $ca = $this->certificates();
        $port = $this->server('tls', '127.0.0.1', $this->tmp . '/ip-10.pem');

        self::assertSame("10.9.9.9:{$port}", $this->tlsClient("https://10.9.9.9:{$port}", $ca)->fetch('https://example.com/')->header('X-Host'));

        $port = $this->server('tls', '127.0.0.1', $this->tmp . '/ip-127.pem');
        $this->assertRejected($this->tlsClient("https://10.9.9.9:{$port}", $ca));
    }

    #[RequiresPhpExtension('curl')]
    public function testRejectedCertificateIsNotRetried(): void
    {
        $ca = $this->certificates();
        $port = $this->server('tls', '127.0.0.1', $this->tmp . '/other.pem');
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: "https://127.0.0.1:{$port}", maxRetries: 3, httpClient: $this->verifying($ca));

        try {
            $client->fetch('https://example.com/');
            self::fail('expected ApiConnectionException');
        } catch (ApiConnectionException $e) {
            self::assertNotInstanceOf(ApiTimeoutException::class, $e);
        }
        self::assertCount(1, $this->history);
    }

    #[RequiresPhpExtension('curl')]
    public function testS17NodesOverHttp(): void
    {
        $port = $this->server('http');
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: "http://api.test:{$port}", nodes: ['127.0.0.1'], httpClient: $this->recording(Utils::chooseHandler()));

        $page = $client->fetch('https://example.com/', method: 'POST');

        self::assertSame("api.test:{$port}", $page->header('X-Host'));
        self::assertSame('/request', $this->request(0)->getUri()->getPath());
    }

    /** @return iterable<string, array{string, string, ?string}> mode, host, failure */
    public static function nodeFailures(): iterable
    {
        yield 'hung TLS handshake' => ['silent', 'https', 'connect'];
        yield 'reset after the request' => ['reset', 'http', 'reset'];
        yield 'no answer' => ['hang', 'http', 'timeout'];
    }

    #[DataProvider('nodeFailures')]
    #[RequiresPhpExtension('curl')]
    public function testNodeFailuresAreClassified(string $mode, string $scheme, string $failure): void
    {
        $port = $this->server($mode);
        $transport = new Transport(new Client());
        $start = Transport::now();

        try {
            $transport->send(new Request('POST', "{$scheme}://api.test:{$port}/request"), $start + 1.5, 95.0, 0.5, '127.0.0.1');
            self::fail('expected ApiConnectionException');
        } catch (ApiConnectionException $e) {
            self::assertSame($failure, Transport::failure($e), $e->getMessage());
        }
        self::assertLessThan(1.7, Transport::now() - $start);
    }

    #[RequiresPhpExtension('curl')]
    public function testUnroutableNodeIsAConnectFailure(): void
    {
        $transport = new Transport(new Client());

        try {
            $transport->send(new Request('POST', 'https://api.test/request'), Transport::now() + 3, 95.0, 0.5, '10.255.255.1');
            self::fail('expected ApiConnectionException');
        } catch (ApiConnectionException $e) {
            self::assertSame('connect', Transport::failure($e), $e->getMessage());
        }
    }

    #[RequiresPhpExtension('curl')]
    public function testConnectByHostnameEndsAfterFiveSeconds(): void
    {
        $port = $this->server('silent');
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: "https://127.0.0.1:{$port}", maxRetries: 0, httpClient: new Client());
        $start = Transport::now();

        try {
            $client->fetch('https://example.com/');
            self::fail('expected ApiConnectionException');
        } catch (ApiConnectionException $e) {
            self::assertNotInstanceOf(ApiTimeoutException::class, $e);
        }
        self::assertEqualsWithDelta(5.0, Transport::now() - $start, 0.5);
    }

    /** @return iterable<string, array{string, string}> base host, certificate */
    public static function bases(): iterable
    {
        yield 'hostname base' => ['api.test', 'api'];
        yield 'IP base' => ['10.9.9.9', 'ip-10'];
    }

    /** Each send reaches the node it was meant for, for both kinds of base URL, on that node's own connection. */
    #[DataProvider('bases')]
    #[RequiresPhpExtension('curl')]
    public function testEachSendReachesItsNode(string $host, string $certificate): void
    {
        if (@stream_socket_server('tcp://127.0.0.2:0') === false) {
            self::markTestSkipped('127.0.0.2 is not a local address here (Linux has it)');
        }
        $ca = $this->certificates();
        $port = $this->server('tls', '0.0.0.0', "{$this->tmp}/{$certificate}.pem");
        $nodes = ['127.0.0.1', '127.0.0.2'];
        $client = new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: "https://{$host}:{$port}", nodes: $nodes, httpClient: $this->verifying($ca));
        $sessions = [];
        for ($i = 0; count($sessions) < 2; $i++) {
            $sessions[(new Selector(fn(): array => $nodes))->order("s{$i}")[0]] ??= "s{$i}";
        }

        $connections = [];
        foreach ([1, 2] as $round) {
            foreach ($sessions as $ip => $session) {
                $page = $client->fetch('https://example.com/', method: 'POST', sessionId: $session);
                self::assertSame($ip, $page->header('X-Local'));
                $connections[$ip][] = $page->header('X-Connection');
            }
        }

        [$a, $b] = array_values($connections);
        if (self::keepsAlive()) {
            self::assertSame([$a[0], $a[0]], $a, 'the second send to a node reuses its connection');
            self::assertSame([$b[0], $b[0]], $b, 'the second send to a node reuses its connection');
            self::assertNotSame($a[0], $b[0]);
        } else {
            self::assertCount(4, array_unique([...$a, ...$b]));
        }
    }

    #[RequiresPhpExtension('curl')]
    public function testIdleConnectionIsNotReusedAfterItsMaxAge(): void
    {
        $port = $this->server('http');
        $transport = new Transport(new Client());
        $send = fn(): string => $transport->send(new Request('POST', "http://api.test:{$port}/request"), Transport::now() + 10, 95.0, 5.0, '127.0.0.1')
            ->getHeaderLine('X-Connection');

        $first = $send();
        self::assertSame(self::keepsAlive(), $send() === $first);
        sleep(5);

        self::assertNotSame($first, $send());
    }

    /** A reused connection that closes without answering fails the send; curl does not send it again. */
    #[RequiresPhpExtension('curl')]
    public function testFailureOnAReusedConnectionIsNotResent(): void
    {
        $port = $this->server('once');
        $transport = new Transport(new Client());
        $send = fn(): string => $transport->send(new Request('POST', "http://api.test:{$port}/request", [], '{}'), Transport::now() + 10, 95.0, 5.0, '127.0.0.1')
            ->getHeaderLine('X-Requests');

        self::assertSame('1', $send());
        if (self::keepsAlive()) {
            try {
                $send();
                self::fail('expected ApiConnectionException');
            } catch (ApiConnectionException $e) {
                self::assertSame('reset', Transport::failure($e), $e->getMessage());
            }
        } else {
            self::assertSame('2', $send());
        }

        self::assertSame('3', $send(), 'the server read each request once');
    }

    /** The pre-request callback lets one send through, and only on a connection to the node chosen for it. */
    #[RequiresPhpExtension('curl')]
    public function testReuseLetsOneSendThroughToItsNode(): void
    {
        if (!self::keepsAlive()) {
            self::assertFalse(defined('CURLOPT_PREREQFUNCTION') && (curl_version() ?: [])['version_number'] >= 0x075000);

            return;
        }
        $ok = \constant('CURL_PREREQFUNC_OK');
        $abort = \constant('CURL_PREREQFUNC_ABORT');
        $handle = curl_init();
        $callback = function (?string $ip): \Closure {
            // 20312 is CURLOPT_PREREQFUNCTION, which PHP 8.1, where the linters run, does not define.
            $callback = Transport::reuse($ip)[20312];
            self::assertInstanceOf(\Closure::class, $callback);

            return $callback;
        };

        $wrong = $callback('10.0.0.1');
        self::assertSame($abort, $wrong($handle, '10.0.0.2', '10.0.0.9', 443, 50000));
        self::assertSame($abort, $wrong($handle, '10.0.0.1', '10.0.0.9', 443, 50000), 'nor sent after a wrong node');

        $right = $callback('10.0.0.1');
        self::assertSame($ok, $right($handle, '10.0.0.1', '10.0.0.9', 443, 50000));
        self::assertSame($abort, $right($handle, '10.0.0.1', '10.0.0.9', 443, 50000), 'never sent twice');

        self::assertSame($ok, $callback('10.0.0.1')($handle, '::ffff:10.0.0.1', '::1', 443, 50000));
        self::assertSame($abort, $callback('10.0.0.1')($handle, '::1', '::1', 443, 50000));
        self::assertSame($ok, $callback(null)($handle, '192.0.2.7', '10.0.0.9', 443, 50000), 'by hostname, any address');
    }

    /** libcurl before 7.80 has no pre-request callback: every request gets a fresh connection. */
    #[RequiresPhpExtension('curl')]
    public function testOldLibcurlUsesFreshConnections(): void
    {
        $http = $this->fakeCurl(fn(): Response => self::target());
        $send = fn(int $version) => (new Transport($http, $version))->send(new Request('POST', 'https://api.test/request'), Transport::now() + 10, 95.0, 5.0, '10.0.0.1');

        $send(0x074F00);
        $send(0x075000);

        self::assertTrue($this->option(0, 'curl', CURLOPT_FRESH_CONNECT));
        self::assertTrue($this->option(0, 'curl', CURLOPT_FORBID_REUSE));
        self::assertSame(defined('CURLOPT_PREREQFUNCTION') ? null : true, $this->option(1, 'curl', CURLOPT_FRESH_CONNECT));
    }

    /** Whether this PHP and its libcurl let curl reuse connections (see Transport). */
    private static function keepsAlive(): bool
    {
        return defined('CURLOPT_PREREQFUNCTION') && (curl_version() ?: [])['version_number'] >= 0x075000;
    }

    private function assertRejected(DoubleCrawl $client): void
    {
        try {
            $client->fetch('https://example.com/', timeout: 90.0);
            self::fail('expected ApiUnavailableException');
        } catch (ApiUnavailableException $e) {
            $last = $e->getPrevious();
            self::assertInstanceOf(ApiConnectionException::class, $last);
            self::assertSame('connect', Transport::failure($last));
            self::assertTrue(Transport::certificateRejected($last), $last->getMessage());
        }
    }

    /** @param array<string, Response|ApiConnectionException> $outcomes by node; others answer 200 */
    private function send(Route $route, ?string $sessionId = null, array $outcomes = [], float $timeout = 95.0): Response
    {
        return $route->send($sessionId, $this->now + $timeout, true, null, function (?string $ip) use (&$outcomes): Response {
            return $this->answer($ip, $outcomes);
        });
    }

    /** @param array<string, Response|ApiConnectionException> $outcomes */
    private function sendExpecting(Route $route, \Throwable $expected, ?string $sessionId, array $outcomes): void
    {
        try {
            $this->send($route, $sessionId, $outcomes);
            self::fail('expected ' . $expected->getMessage());
        } catch (\Throwable $e) {
            self::assertSame($expected, $e);
        }
    }

    /**
     * The outcome for $ip, used once.
     *
     * @param array<string, Response|ApiConnectionException> $outcomes
     */
    private function answer(?string $ip, array &$outcomes): Response
    {
        $this->sends[] = $ip;
        $outcome = $outcomes[$ip ?? ''] ?? new Response(200);
        unset($outcomes[$ip ?? '']);
        if ($outcome instanceof \Throwable) {
            throw $outcome;
        }

        return $outcome;
    }

    /**
     * @param ?list<string> $fixed
     * @param ?callable(string): (list<string>|string|null) $ask
     * @param list<string> $lookup
     * @param ?callable(float): void $sleep
     */
    private function route(?array $fixed = self::NODES, ?callable $ask = null, array $lookup = [], ?callable $sleep = null): Route
    {
        return new Route(
            'api.test',
            $fixed,
            function (string $ip) use ($ask): array|string|null {
                $this->asked[] = $ip;

                return $ask === null ? null : $ask($ip);
            },
            function (string $host) use ($lookup): array {
                $this->lookups++;

                return $lookup;
            },
            fn(): float => $this->now,
            $sleep ?? function (float $seconds): void {
                $this->slept[] = $seconds;
                $this->now += $seconds;
            },
        );
    }

    private static function refused(): ApiConnectionException
    {
        return self::curlError(ConnectException::class, 7, false);
    }

    /** @param class-string<ConnectException|RequestException> $class */
    private static function curlError(string $class, int $errno, bool $connected): ApiConnectionException
    {
        $request = new Request('POST', 'https://api.test/request');
        $previous = $class === ConnectException::class
            ? self::guzzleError($request, $errno, $connected)
            : new RequestException("cURL error {$errno}", $request, null, null, self::context($errno, $connected));

        return new ApiConnectionException('Could not reach DoubleCrawl', null, $previous);
    }

    private static function guzzleError(RequestInterface $request, int $errno, bool $connected): ConnectException|RequestException
    {
        return $errno === 56
            ? new RequestException("cURL error {$errno}", $request, null, null, self::context($errno, $connected))
            : new ConnectException("cURL error {$errno}", $request, null, self::context($errno, $connected));
    }

    /** @return array<string, mixed> what Guzzle's curl handlers put in a failure's handler context */
    private static function context(int $errno, bool $connected): array
    {
        return ['errno' => $errno, 'connect_time' => $connected ? 0.001 : 0.0, 'appconnect_time' => $connected ? 0.002 : 0.0];
    }

    /**
     * A client the SDK sees as curl, whose sends $answer fakes.
     *
     * @param callable(RequestInterface): (Response|\Throwable) $answer
     */
    private function fakeCurl(callable $answer): Client
    {
        $stack = HandlerStack::create(new CurlHandler());
        $stack->push(fn(callable $next): \Closure => function (RequestInterface $request, array $options) use ($answer): PromiseInterface {
            $this->history[] = ['request' => $request, 'options' => $options];
            $outcome = $answer($request);

            return $outcome instanceof \Throwable ? Create::rejectionFor($outcome) : Create::promiseFor($outcome);
        });

        return new Client(['handler' => $stack]);
    }

    private function connectTo(int $call): string
    {
        $connectTo = $this->option($call, 'curl', CURLOPT_CONNECT_TO, 0);
        self::assertIsString($connectTo);

        return $connectTo;
    }

    /** The request option at $path of send $call, null when it is not set. */
    private function option(int $call, string|int ...$path): mixed
    {
        $value = $this->history[$call]['options'] ?? null;
        foreach ($path as $key) {
            $value = is_array($value) ? $value[$key] ?? null : null;
        }

        return $value;
    }

    /** The ApiUnavailableException that $call throws. */
    private static function unavailable(\Closure $call): ApiUnavailableException
    {
        try {
            $call();
        } catch (ApiUnavailableException $e) {
            return $e;
        }
        self::fail('expected ApiUnavailableException');
    }

    private function tlsClient(string $baseUrl, string $ca): DoubleCrawl
    {
        return new DoubleCrawl(apiKey: 'ddr_test_key', baseUrl: $baseUrl, nodes: ['127.0.0.1'], httpClient: $this->verifying($ca));
    }

    /** A curl client that trusts $ca and records every request. */
    private function verifying(string $ca): Client
    {
        $stack = HandlerStack::create(new CurlHandler());
        $stack->push(\GuzzleHttp\Middleware::tap(function (RequestInterface $request, array $options): void {
            $this->history[] = ['request' => $request, 'options' => $options];
        }));

        return new Client(['handler' => $stack, 'verify' => $ca]);
    }

    /** Starts node-server.php; returns its port. */
    private function server(string $mode, string $host = '127.0.0.1', string $cert = '', string $sniCert = ''): int
    {
        $process = proc_open([PHP_BINARY, __DIR__ . '/node-server.php', $mode, $host, $cert, $sniCert], [1 => ['pipe', 'w']], $pipes);
        self::assertIsResource($process);
        $this->servers[] = $process;
        $port = (int) fgets($pipes[1]);
        self::assertGreaterThan(0, $port, 'node-server.php did not start');

        return $port;
    }

    /**
     * A CA and server certificates (PEM with key) signed by it in a temporary directory: api.pem for DNS:api.test,
     * other.pem for DNS:other.test, ip-10.pem for IP:10.9.9.9 and ip-127.pem for IP:127.0.0.1.
     *
     * @return string the CA certificate's path
     */
    private function certificates(): string
    {
        $this->tmp = sys_get_temp_dir() . '/doublecrawl-nodes-' . bin2hex(random_bytes(4));
        mkdir($this->tmp);
        $config = $this->tmp . '/openssl.cnf';
        $sans = ['api' => 'DNS:api.test', 'other' => 'DNS:other.test', 'ip-10' => 'IP:10.9.9.9', 'ip-127' => 'IP:127.0.0.1'];
        $sections = "[req]\ndistinguished_name = dn\n[dn]\n[ca]\nbasicConstraints = critical,CA:TRUE\nkeyUsage = keyCertSign\n";
        foreach ($sans as $name => $san) {
            $sections .= "[{$name}]\nsubjectAltName = {$san}\nextendedKeyUsage = serverAuth\n";
        }
        file_put_contents($config, $sections);
        $caKey = self::rsaKey();
        // openssl_csr_new() takes the key by reference.
        $key = $caKey;
        $caCsr = openssl_csr_new(['commonName' => 'test CA'], $key, ['config' => $config, 'digest_alg' => 'sha256']);
        self::assertNotFalse($caCsr);
        self::assertNotTrue($caCsr);
        $ca = openssl_csr_sign($caCsr, null, $caKey, 1, ['config' => $config, 'digest_alg' => 'sha256', 'x509_extensions' => 'ca'], 1);
        self::assertNotFalse($ca);
        openssl_x509_export_to_file($ca, $this->tmp . '/ca.pem');

        foreach (array_keys($sans) as $serial => $name) {
            $serverKey = self::rsaKey();
            $key = $serverKey;
            $csr = openssl_csr_new(['commonName' => $name], $key, ['config' => $config, 'digest_alg' => 'sha256']);
            self::assertNotFalse($csr);
            self::assertNotTrue($csr);
            $cert = openssl_csr_sign($csr, $ca, $caKey, 1, ['config' => $config, 'digest_alg' => 'sha256', 'x509_extensions' => $name], $serial + 2);
            self::assertNotFalse($cert);
            openssl_x509_export($cert, $pem);
            openssl_pkey_export($serverKey, $pemKey, null, ['config' => $config]);
            self::assertIsString($pem);
            self::assertIsString($pemKey);
            file_put_contents("{$this->tmp}/{$name}.pem", $pem . $pemKey);
        }

        return $this->tmp . '/ca.pem';
    }

    private static function rsaKey(): \OpenSSLAsymmetricKey
    {
        $key = openssl_pkey_new(['private_key_bits' => 2048, 'private_key_type' => OPENSSL_KEYTYPE_RSA]);
        self::assertNotFalse($key);

        return $key;
    }
}
