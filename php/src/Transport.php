<?php

declare(strict_types=1);

namespace DoubleCrawl;

use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiTimeoutException;
use GuzzleHttp\Client;
use GuzzleHttp\ClientInterface;
use GuzzleHttp\Exception\ConnectException;
use GuzzleHttp\Exception\GuzzleException;
use GuzzleHttp\Exception\RequestException;
use GuzzleHttp\Handler\CurlHandler;
use GuzzleHttp\Handler\CurlMultiHandler;
use GuzzleHttp\Handler\Proxy;
use GuzzleHttp\HandlerStack;
use Psr\Http\Message\RequestInterface;
use Psr\Http\Message\ResponseInterface;
use Psr\Http\Message\UriInterface;

/**
 * Sends single requests against a whole-call deadline. Retrying is the caller's job.
 *
 * @internal
 */
final class Transport
{
    private const USER_AGENT = 'doublecrawl-sdk-php/' . DoubleCrawl::VERSION;
    private const CURLE_COULDNT_CONNECT = 7;
    private const CURLE_OPERATION_TIMEDOUT = 28;
    /** curl's errors for a certificate it rejected or could not check: a setup error, never sent again. */
    private const CURLE_CERTIFICATE = [51, 58, 60, 77, 83, 90, 91];
    /**
     * Seconds a connection may idle and still be reused (curl's CURLOPT_MAXAGE_CONN), well under the router's
     * 2-minute idle timeout, so a reused connection is rarely one the router is closing. Node's SDK uses 4 s too.
     */
    private const MAX_IDLE = 4;

    /** Whether the client sends through curl, so a request can carry CURLOPT_CONNECT_TO. */
    private readonly bool $viaCurl;

    /**
     * Whether curl may reuse connections: only where CURLOPT_PREREQFUNCTION exists (PHP 8.4, libcurl 7.80),
     * which stops curl from sending a request a second time on its own.
     */
    private readonly bool $keepAlive;

    /** @var array<string, Client> one client, so one set of curl handles and connections, per base and node */
    private array $nodeClients = [];

    public function __construct(private readonly ClientInterface $http)
    {
        $this->viaCurl = self::viaCurl($http);
        $this->keepAlive = extension_loaded('curl') && defined('CURLOPT_PREREQFUNCTION');
    }

    /**
     * Sends $request with whatever time is left before $deadline.
     *
     * @param float $deadline monotonic seconds, from now()
     * @param float $timeout the whole call's timeout, for the error message
     * @param ?float $connectTimeout seconds for the connect, the TLS handshake included; one that is not done by
     *     then is an ApiConnectionException, unless the deadline came first
     * @param ?string $ip the router node to connect to, keeping the URL's host for TLS and the Host header
     *
     * @throws ApiTimeoutException when the deadline passes first
     * @throws ApiConnectionException when nothing answered
     */
    public function send(RequestInterface $request, float $deadline, float $timeout, ?float $connectTimeout = null, ?string $ip = null): ResponseInterface
    {
        $remaining = $deadline - self::now();
        if ($remaining <= 0) {
            throw self::timeoutError($timeout);
        }
        $options = [
            'timeout' => $remaining,
            'http_errors' => false,
            'allow_redirects' => false,
            // Undecoded, so a body the service could not decode arrives with its Content-Encoding and no Accept-Encoding is sent.
            'decode_content' => false,
        ];
        $connectLimited = $connectTimeout !== null && $connectTimeout < $remaining;
        if ($connectLimited) {
            $options['connect_timeout'] = $connectTimeout;
        }
        $http = $this->http;
        if (extension_loaded('curl')) {
            // libcurl silently re-sends a request whose reused connection closed before any answer. Without the
            // callback that stops it, a fresh connection per request, never pooled, rules that out.
            $options['curl'] = $this->keepAlive ? self::reuse() : [CURLOPT_FRESH_CONNECT => true, CURLOPT_FORBID_REUSE => true];
            if ($ip !== null) {
                $uri = $request->getUri();
                $port = self::port($uri);
                // Only the address changes: SNI, the certificate check and Host stay on the URL's host.
                $options['curl'][CURLOPT_CONNECT_TO] = [sprintf('%s:%d:%s:%d', $uri->getHost(), $port, $ip, $port)];
                // curl matches cached connections by host name, not by CONNECT_TO target: each node gets its own.
                if ($this->keepAlive && $this->viaCurl) {
                    $http = $this->nodeClient($uri, $ip);
                }
            }
        }

        try {
            return $http->send($request->withHeader('User-Agent', self::USER_AGENT), $options);
        } catch (GuzzleException $e) {
            $connectTimedOut = $connectLimited && self::errno($e) === self::CURLE_OPERATION_TIMEDOUT && !self::connected($e);
            if (!$connectTimedOut && (self::now() >= $deadline || self::errno($e) === self::CURLE_OPERATION_TIMEDOUT)) {
                throw self::timeoutError($timeout, $e);
            }
            throw new ApiConnectionException('Could not reach DoubleCrawl: ' . $e->getMessage(), null, $e);
        }
    }

    /**
     * Whether a request to $uri can be sent to a router node: the client sends through curl, and neither its
     * `proxy` option nor a proxy variable in the environment applies to the URI's scheme.
     */
    public function routable(UriInterface $uri): bool
    {
        if (!$this->viaCurl) {
            return false;
        }
        $scheme = strtolower($uri->getScheme());
        /** @var Client $http viaCurl holds only for a Client */
        $http = $this->http;
        $proxy = $http->getConfig('proxy');
        if (is_string($proxy) ? $proxy !== '' : is_array($proxy) && ($proxy[$scheme] ?? '') !== '') {
            return false;
        }
        // The variables libcurl and Guzzle read; no_proxy is not, so a host it excludes goes by hostname too.
        foreach ([$scheme . '_proxy', strtoupper($scheme) . '_PROXY', 'all_proxy', 'ALL_PROXY'] as $name) {
            if (!in_array(getenv($name), [false, ''], true)) {
                return false;
            }
        }

        return true;
    }

    /**
     * How a send failed: `connect` when the connection (TLS included) was never made, so nothing was sent;
     * `reset` when it failed after that; `timeout` when the call ran out of time; null when it is not known.
     */
    public static function failure(ApiConnectionException $e): ?string
    {
        if ($e instanceof ApiTimeoutException) {
            return 'timeout';
        }
        $previous = $e->getPrevious();
        if (!$previous instanceof GuzzleException || self::errno($previous) === null) {
            return null;
        }

        return self::connected($previous) ? 'reset' : 'connect';
    }

    /** Whether curl rejected the server's certificate, or could not check it. */
    public static function certificateRejected(ApiConnectionException $e): bool
    {
        $previous = $e->getPrevious();

        return $previous instanceof GuzzleException && in_array(self::errno($previous), self::CURLE_CERTIFICATE, true);
    }

    /** Whether the connection was never made, so nothing was sent. */
    public static function couldNotConnect(ApiConnectionException $e): bool
    {
        $previous = $e->getPrevious();

        return $previous instanceof GuzzleException && self::errno($previous) === self::CURLE_COULDNT_CONNECT;
    }

    /** A header holding a non-negative integer, or null when it is absent, negative, not an integer or too large. */
    public static function intHeader(ResponseInterface $response, string $name): ?int
    {
        $value = filter_var($response->getHeaderLine($name), FILTER_VALIDATE_INT, ['options' => ['min_range' => 0]]);

        return $value === false ? null : $value;
    }

    /** The Retry-After header's seconds in milliseconds, or null when it is absent, unusable or too large. */
    public static function retryAfterMs(ResponseInterface $response): ?int
    {
        $seconds = self::intHeader($response, 'Retry-After');

        return $seconds === null || $seconds > intdiv(PHP_INT_MAX, 1000) ? null : $seconds * 1000;
    }

    /** Monotonic seconds, so wall-clock jumps do not move a deadline. */
    public static function now(): float
    {
        return hrtime(true) / 1e9;
    }

    public static function sleep(float $seconds): void
    {
        usleep((int) round($seconds * 1e6));
    }

    /**
     * curl options for a request that may reuse a connection: none idle longer than MAX_IDLE, and the request
     * is never sent twice. curl calls the pre-request callback before each send of the request; a second call
     * means it is about to send it again on a new connection after a reused one closed without answering, and
     * the request may have reached the router, so the send stops there (curl error 42) instead.
     *
     * @return array<int, mixed>
     */
    private static function reuse(): array
    {
        $sends = 0;

        $ok = self::curlConstant('CURL_PREREQFUNC_OK');
        $abort = self::curlConstant('CURL_PREREQFUNC_ABORT');

        return [
            self::curlConstant('CURLOPT_MAXAGE_CONN') => self::MAX_IDLE,
            self::curlConstant('CURLOPT_PREREQFUNCTION') => static function () use (&$sends, $ok, $abort): int {
                return $sends++ === 0 ? $ok : $abort;
            },
        ];
    }

    /** The value of a curl constant that PHP 8.1, where the linters run, does not have. */
    private static function curlConstant(string $name): int
    {
        $value = \constant($name);
        \assert(is_int($value));

        return $value;
    }

    /**
     * The client for sends to node $ip at $uri's base (scheme, host, port): the caller's client with its own curl
     * handler, so a connection is reused only for the base and node it was made for.
     */
    private function nodeClient(UriInterface $uri, string $ip): Client
    {
        $key = sprintf('%s://%s:%d|%s', strtolower($uri->getScheme()), strtolower($uri->getHost()), self::port($uri), $ip);
        if (!isset($this->nodeClients[$key])) {
            /** @var Client $http viaCurl holds only for a Client */
            $http = $this->http;
            /** @var array<string, mixed> $config */
            $config = $http->getConfig();
            $handler = $config['handler'];
            if ($handler instanceof HandlerStack) {
                $handler = clone $handler;
                $handler->setHandler(new CurlHandler());
            } else {
                $handler = new CurlHandler();
            }
            $this->nodeClients[$key] = new Client(['handler' => $handler] + $config);
        }

        return $this->nodeClients[$key];
    }

    private static function port(UriInterface $uri): int
    {
        return $uri->getPort() ?? ($uri->getScheme() === 'https' ? 443 : 80);
    }

    private static function errno(GuzzleException $e): mixed
    {
        return $e instanceof ConnectException || $e instanceof RequestException ? ($e->getHandlerContext()['errno'] ?? null) : null;
    }

    /** Whether curl had made the connection, the TLS handshake included, when $e happened. */
    private static function connected(GuzzleException $e): bool
    {
        if (!$e instanceof ConnectException && !$e instanceof RequestException) {
            return false;
        }
        $context = $e->getHandlerContext();
        $time = $e->getRequest()->getUri()->getScheme() === 'https' ? $context['appconnect_time'] ?? 0 : $context['connect_time'] ?? 0;

        return is_numeric($time) && $time > 0;
    }

    /**
     * Whether a Guzzle client sends a synchronous, non-streaming request through curl: its handler is a curl
     * handler, or Guzzle's own proxies over one (as Guzzle's default is), and no client option of its own sends
     * elsewhere or sets the `curl` array, which the SDK's own array replaces. Anything unknown is no.
     */
    private static function viaCurl(ClientInterface $http): bool
    {
        if (!extension_loaded('curl') || !$http instanceof Client || !in_array($http->getConfig('curl'), [null, []], true) || !empty($http->getConfig('stream'))) {
            return false;
        }
        $handler = $http->getConfig('handler');
        try {
            if ($handler instanceof HandlerStack) {
                $handler = (new \ReflectionProperty(HandlerStack::class, 'handler'))->getValue($handler);
            }

            return self::curlHandler($handler);
        } catch (\ReflectionException) {
            return false;
        }
    }

    /** @throws \ReflectionException */
    private static function curlHandler(mixed $handler): bool
    {
        if ($handler instanceof CurlHandler || $handler instanceof CurlMultiHandler) {
            return true;
        }
        if (!$handler instanceof \Closure) {
            return false;
        }
        $function = new \ReflectionFunction($handler);
        if ($function->getClosureScopeClass()?->getName() !== Proxy::class) {
            return false;
        }
        // A synchronous request takes wrapSync()'s $sync; wrapStreaming() and wrapTlsFallback() send it to $default.
        $next = $function->getStaticVariables();

        return self::curlHandler($next['sync'] ?? $next['default'] ?? null);
    }

    private static function timeoutError(float $timeout, ?\Throwable $previous = null): ApiTimeoutException
    {
        return new ApiTimeoutException(sprintf('DoubleCrawl did not answer within %s s', $timeout), null, $previous);
    }
}
