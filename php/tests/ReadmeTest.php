<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use GuzzleHttp\HandlerStack;
use GuzzleHttp\Promise\Create;
use GuzzleHttp\Promise\PromiseInterface;
use GuzzleHttp\Psr7\Query;
use GuzzleHttp\Psr7\Response;
use PHPUnit\Framework\Attributes\DataProvider;
use PHPUnit\Framework\TestCase;
use Psr\Http\Message\RequestInterface;

/**
 * Runs every PHP sample in README.md against a fake service, checking the values the samples' comments show.
 * Each `new DoubleCrawl(` (or, where the sample brings its own client, `new Client([`) gets the fake handler;
 * a sample with its own MockHandler runs as written.
 */
final class ReadmeTest extends TestCase
{
    use MocksHttp;

    /** `echo ...; // value`: a line the sample prints. A value with "…" is only a sketch. */
    private const SHOWN = '/^\h*echo .*; \/\/ ([^…\n]+)$/m';

    /** @var array<string, true> session ids seen */
    private array $sessions = [];

    protected function setUp(): void
    {
        putenv('DOUBLECRAWL_API_KEY=ddr_test_key');
        putenv('DOUBLECRAWL_BILLING_KEY=dcb_test_key');
    }

    protected function tearDown(): void
    {
        self::clearKeyEnvironment();
    }

    /** @return list<string> */
    private static function samples(): array
    {
        preg_match_all('/```php\n(.*?)```/s', (string) file_get_contents(__DIR__ . '/../README.md'), $matches);

        return $matches[1];
    }

    /** @return iterable<string, array{string}> */
    public static function readmeSamples(): iterable
    {
        foreach (self::samples() as $i => $sample) {
            yield 'sample ' . ($i + 1) => [$sample];
        }
    }

    public function testReadmeHasSamples(): void
    {
        $samples = self::samples();

        self::assertCount(11, $samples);
        self::assertSame(7, array_sum(array_map(fn(string $sample): int => (int) preg_match_all(self::SHOWN, $sample), $samples)));
    }

    #[DataProvider('readmeSamples')]
    public function testReadmeSampleRuns(string $sample): void
    {
        $readmeHandler = HandlerStack::create($this->fakeService(...));
        $readmeHttp = new \GuzzleHttp\Client(['handler' => $readmeHandler]);
        $code = (string) preg_replace('/^(<\?php|require .*;)$/m', '', $sample);
        $ownHandler = str_contains($sample, 'new MockHandler(');
        if (!$ownHandler) {
            $code = str_contains($sample, 'httpClient:')
                ? str_replace('new Client([', "new Client(['handler' => \$readmeHandler, ", $code)
                : str_replace('new DoubleCrawl(', 'new DoubleCrawl(httpClient: $readmeHttp, ', $code);
        }

        ob_start();
        try {
            eval($code);
        } finally {
            $printed = explode("\n", (string) ob_get_clean());
        }

        preg_match_all(self::SHOWN, $sample, $shown);
        foreach ($shown[1] as $value) {
            self::assertContains($value, $printed);
        }
        if (!$ownHandler) {
            self::assertNotSame([], $this->history);
        }
    }

    /**
     * The service: target pages, an httpbin-style echo, a missing page, sessions that are new the first time their
     * id is seen, and the recorded Billing answers.
     *
     * @param array<mixed> $options
     */
    private function fakeService(RequestInterface $request, array $options): PromiseInterface
    {
        $this->history[] = ['request' => $request, 'options' => $options];
        if ($request->getUri()->getHost() === 'app.doublecrawl.com') {
            $name = basename($request->getUri()->getPath());
            $query = Query::parse($request->getUri()->getQuery());
            $name .= match (true) {
                $name === 'usage' && ($query['by'] ?? null) === 'day' => '-by-day',
                $name === 'invoices' && isset($query['cursor']) => '-page2',
                default => '',
            };
            /** @var array{status: int, body: array<mixed>} $fixture */
            $fixture = self::contract('billing/' . $name . '.json');

            return Create::promiseFor(new Response($fixture['status'], ['Content-Type' => 'application/json'], json_encode($fixture['body'], JSON_THROW_ON_ERROR)));
        }

        /** @var array{url: string, method: string, headers: array<string, list<string>>, body?: string} $sent */
        $sent = json_decode((string) $request->getBody(), true, 512, JSON_THROW_ON_ERROR);
        if (str_ends_with($sent['url'], '/doublecrawl-sdk-missing')) {
            return Create::promiseFor(self::target(404, 'Not found', outcome: 'absent'));
        }
        if (str_starts_with($sent['url'], 'https://httpbin.org/')) {
            $data = base64_decode($sent['body'] ?? '', true);
            $echo = [
                'method' => $sent['method'],
                'data' => $data,
                'headers' => array_map(fn(array $values): string => implode(', ', $values), $sent['headers']),
                'json' => $data === '' ? null : json_decode((string) $data, true),
            ];

            return Create::promiseFor(self::target(200, json_encode($echo, JSON_THROW_ON_ERROR), ['Content-Type' => 'application/json']));
        }
        $headers = [];
        $session = $request->getHeaderLine('X-DD-Session-Id');
        if ($session !== '') {
            $headers = ['X-DD-Session-Id' => $session, 'X-DD-Session-State' => isset($this->sessions[$session]) ? 'continued' : 'new'];
            $this->sessions[$session] = true;
        }

        return Create::promiseFor(self::target(200, '<title>Example Domain</title>', $headers));
    }
}
