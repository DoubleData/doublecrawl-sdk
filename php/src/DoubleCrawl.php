<?php

declare(strict_types=1);

namespace DoubleCrawl;

use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiException;
use DoubleCrawl\Exception\ApiTimeoutException;
use DoubleCrawl\Exception\ApiUnavailableException;
use DoubleCrawl\Exception\ConfigurationException;
use DoubleCrawl\Exception\DoubleCrawlException;
use DoubleCrawl\Exception\TargetUnreachedException;
use DoubleCrawl\Exception\ValidationException;
use DoubleCrawl\Nodes\NodeSet;
use DoubleCrawl\Nodes\Route;
use GuzzleHttp\Client;
use GuzzleHttp\ClientInterface;
use GuzzleHttp\Psr7\Request;
use GuzzleHttp\Psr7\Uri;
use Psr\Http\Message\RequestInterface;
use Psr\Http\Message\ResponseInterface;

/** Client for the DoubleCrawl API. */
final class DoubleCrawl
{
    /** Version of this SDK, sent in the User-Agent header. */
    public const VERSION = '0.1.0'; // x-release-please-version
    /** Where fetch sends requests unless baseUrl says otherwise. */
    public const DEFAULT_BASE_URL = 'https://api.doublecrawl.com';
    /** Where billing calls go unless billingBaseUrl says otherwise. */
    public const DEFAULT_BILLING_BASE_URL = 'https://app.doublecrawl.com/api/v1';

    private const MIN_TIMEOUT = Route::FLOOR;
    private const TIMEOUT_RULE = 'timeout must be finite and at least 90 s: the service spends up to 85 s per request';
    /** Decoded bodies larger than this are kept as sent, so a small hostile body cannot exhaust memory. */
    // zlib peaks near twice this while decoding; stream through inflate_add() if pages this large matter.
    private const MAX_DECODED_BYTES = 16 << 20;
    private const ID_PATTERN = '/^[A-Za-z0-9._-]{1,128}$/';
    private const HEADER_NAME_PATTERN = '/^[!#$%&\'*+.^_`|~0-9A-Za-z-]+$/';
    /** The service accepts at most 64 names in headerOrder; it places unlisted headers after listed ones. */
    private const MAX_HEADER_ORDER = 64;

    /** Read-only access to credits, usage, invoices, keys and agents, with the billing key. */
    public readonly Billing $billing;

    private readonly ?string $apiKey;
    private readonly string $baseUrl;
    private readonly Transport $transport;
    /** Sends fetches over the API servers; null when they go by hostname. */
    private readonly ?Route $route;

    /**
     * @param ?string $apiKey API key; defaults to the DOUBLECRAWL_API_KEY environment variable ($_ENV, $_SERVER,
     *     then getenv()). Surrounding whitespace is stripped; empty means not set
     * @param ?string $billingKey Billing API key; defaults to the DOUBLECRAWL_BILLING_KEY environment variable, read
     *     the same way
     * @param string $baseUrl DoubleCrawl API base URL, without a query or fragment
     * @param string $billingBaseUrl Billing API base URL, without a query or fragment
     * @param float $timeout seconds for a whole fetch call, retries included; at least 90
     * @param float $billingTimeout seconds for a whole billing call, retries included; more than 0
     * @param int $maxRetries how many times a failed call may be retried; 0 or more
     * @param ?ClientInterface $httpClient Guzzle client to send requests with. Every request the SDK sends
     *     sets its own `curl` option array, which replaces one set on this client (CURLOPT_RESOLVE, proxy or
     *     certificate settings there are dropped); use Guzzle's `proxy`, `verify` and `cert` options instead.
     *     A client with a `curl` array, a proxy, or a handler other than Guzzle's curl handlers sends fetches by
     *     hostname, not to the API servers. Without ext-curl, Guzzle's stream handler applies the timeout per
     *     read, so a server that trickles bytes can keep a call past its timeout.
     * @param ?array<string> $nodes IPv4 addresses of the API servers `fetch` uses instead of finding them; `[]`
     *     sends by hostname. See the README's "Connections"
     *
     * @throws ConfigurationException when an option is out of range, a base URL is not an absolute http or https URL
     *     without a query or fragment, a key contains a control character, or nodes holds anything but IPv4 addresses
     */
    public function __construct(
        #[\SensitiveParameter]
        ?string $apiKey = null,
        #[\SensitiveParameter]
        ?string $billingKey = null,
        string $baseUrl = self::DEFAULT_BASE_URL,
        string $billingBaseUrl = self::DEFAULT_BILLING_BASE_URL,
        private readonly float $timeout = 95.0,
        float $billingTimeout = 30.0,
        private readonly int $maxRetries = 1,
        ?ClientInterface $httpClient = null,
        ?array $nodes = null,
    ) {
        $problem = self::baseUrlProblem('baseUrl', $baseUrl)
            ?? self::baseUrlProblem('billingBaseUrl', $billingBaseUrl)
            ?? (self::isFetchTimeout($timeout) ? null : self::TIMEOUT_RULE)
            ?? (is_finite($billingTimeout) && $billingTimeout > 0 ? null : 'billingTimeout must be a finite number of seconds more than 0')
            ?? ($maxRetries >= 0 ? null : 'maxRetries must be 0 or more')
            ?? ($nodes === null || self::isIpv4List($nodes) ? null : 'nodes must be a list of IPv4 addresses such as "192.0.2.10"');
        if ($problem !== null) {
            throw new ConfigurationException($problem);
        }
        $this->apiKey = self::key($apiKey, 'apiKey', 'DOUBLECRAWL_API_KEY');
        $this->baseUrl = rtrim($baseUrl, '/');
        $this->transport = new Transport($httpClient ?? new Client());
        $this->route = self::route($this->baseUrl, $nodes === null ? null : array_values($nodes), $this->askNodes(...));
        $this->billing = new Billing(
            $this->transport,
            self::key($billingKey, 'billingKey', 'DOUBLECRAWL_BILLING_KEY'),
            rtrim($billingBaseUrl, '/'),
            $billingTimeout,
            $maxRetries,
        );
    }

    /** @return array<string, mixed> what var_dump() and print_r() show: everything but the key */
    public function __debugInfo(): array
    {
        return ['baseUrl' => $this->baseUrl, 'timeout' => $this->timeout, 'maxRetries' => $this->maxRetries, 'billing' => $this->billing];
    }

    /**
     * Fetches a page through DoubleCrawl.
     *
     * @param string $url absolute http or https URL of the page
     * @param string $method HTTP method for the target, sent upper-cased; empty means GET
     * @param array<string, string|array<string>> $headers headers for the target; a list sends every value in order, and the order of the names is sent too
     * @param ?string $body request body bytes for the target
     * @param ?string $country two-letter country to fetch from; sent, takes effect when the service honours it
     * @param ?string $sessionId sends requests with the same id from one exit address
     * @param ?string $redirect `follow` (default) or `manual`
     * @param ?string $requestId id for this request; a random one when omitted
     * @param ?float $timeout seconds for this call, at least 90; defaults to the client's
     * @param ?string $format `raw` (default) or `markdown`; see Page::$format for what came back
     * @param ?string $content `full` (default) or `main`, the page without its menus, header and footer; needs `markdown`
     *
     * @throws ValidationException when an argument is invalid; nothing is sent
     * @throws ConfigurationException when no API key is set
     * @throws ApiException when DoubleCrawl answers with an error
     * @throws ApiConnectionException when DoubleCrawl cannot be reached
     * @throws ApiTimeoutException when the call runs out of time
     */
    public function fetch(
        string $url,
        string $method = 'GET',
        array $headers = [],
        ?string $body = null,
        ?string $country = null,
        ?string $sessionId = null,
        ?string $redirect = null,
        ?string $requestId = null,
        ?float $timeout = null,
        ?string $format = null,
        ?string $content = null,
    ): Page {
        if ($this->apiKey === null) {
            throw new ConfigurationException('no API key: pass apiKey or set DOUBLECRAWL_API_KEY'
                . ' (create one at https://app.doublecrawl.com/keys)');
        }
        $timeout ??= $this->timeout;
        $method = $method === '' ? 'GET' : strtoupper($method);
        $deadline = Transport::now() + $timeout;
        self::validate($url, $headers, $country, $sessionId, $redirect, $requestId, $timeout, $format, $content);
        $payload = self::payload($url, $method, $headers, $body, $country, $redirect, $format, $content);
        $requestId ??= bin2hex(random_bytes(16));

        $request = new Request('POST', $this->baseUrl . '/request', array_filter([
            'Authorization' => 'Bearer ' . $this->apiKey,
            'Content-Type' => 'application/json',
            'X-DD-Session-Id' => $sessionId,
        ], fn(?string $value): bool => $value !== null), $payload);

        return $this->send($request, $requestId, $sessionId, in_array($method, ['GET', 'HEAD'], true), $deadline, $timeout);
    }

    /**
     * Sends the request, retrying the failures that are safe to send again while time remains.
     *
     * @param bool $idempotent whether the target method is GET or HEAD, so a request that may have arrived can be sent again
     */
    private function send(RequestInterface $request, string $requestId, ?string $sessionId, bool $idempotent, float $deadline, float $timeout): Page
    {
        $previous = null;
        for ($retry = 0; ; $retry++) {
            $id = $retry === 0 ? $requestId : self::retryId($requestId, $retry);
            $sent = $request->withHeader('X-DD-Request-Id', $id);
            $attempt = fn(?string $ip): ResponseInterface => $this->transport->send($sent, $deadline, $timeout, Route::CONNECT_TIMEOUT, $ip);
            try {
                $response = $this->route !== null && $this->transport->routable($sent->getUri())
                    ? $this->route->send($sessionId, $deadline, $retry === 0, $previous, $attempt)
                    : $attempt(null);
            } catch (ApiTimeoutException $e) {
                throw $e;
            } catch (ApiConnectionException $e) {
                $this->pause($previous = $e, $retry, self::retryable($e, $idempotent), $deadline);
                continue;
            }

            $status = $response->getStatusCode();
            $failure = match ($response->getHeaderLine('X-DD-Answered-By')) {
                'target' => null,
                'double-router' => self::apiError($response),
                default => new ApiConnectionException(sprintf('DoubleCrawl did not answer: status %d without X-DD-Answered-By', $status), $status),
            };
            if ($failure === null) {
                return self::page($response, $id);
            }
            $this->pause($previous = $failure, $retry, match (true) {
                $failure instanceof ApiConnectionException => $idempotent && $status >= 500,
                // The session's identity was replaced: sending again would quietly continue under the new one.
                $response->getHeaderLine('X-DD-Session-State') === 'rotated' => false,
                // "Now" is the service's own X-DD-Retry-After-Ms: 0; a bare Retry-After: 0 is not.
                $failure instanceof TargetUnreachedException => Transport::intHeader($response, 'X-DD-Retry-After-Ms') === 0,
                default => $idempotent && $status === 500,
            }, $deadline);
        }
    }

    /**
     * Waits about a second before the next attempt, or throws $failure when it may not be retried.
     *
     * @throws DoubleCrawlException $failure
     */
    private function pause(DoubleCrawlException $failure, int $retry, bool $retryable, float $deadline): void
    {
        $delay = 0.8 + 0.4 * mt_rand() / mt_getrandmax();
        if (!$retryable || $retry >= $this->maxRetries || $deadline - Transport::now() - $delay < self::MIN_TIMEOUT) {
            throw $failure;
        }
        Transport::sleep($delay);
    }

    /**
     * Whether a connection error may be sent again: a refused connection for any method, any other for GET and
     * HEAD, never a rejected certificate. No usable API server counts as its last node's error, and as a refused
     * connection when no node was tried.
     */
    private static function retryable(ApiConnectionException $e, bool $idempotent): bool
    {
        if ($e instanceof ApiUnavailableException) {
            $last = $e->getPrevious();

            return $last instanceof ApiConnectionException ? self::retryable($last, $idempotent) : true;
        }

        return !Transport::certificateRejected($e) && ($idempotent || Transport::couldNotConnect($e));
    }

    /**
     * Routing over the API servers: for an https base URL with a hostname (not an IP address or localhost), or
     * for the nodes given; never for `nodes: []`.
     *
     * @param ?list<string> $nodes
     * @param callable(string): (list<string>|string|null) $askNodes
     */
    private static function route(string $baseUrl, ?array $nodes, callable $askNodes): ?Route
    {
        $uri = new Uri($baseUrl);
        $host = $uri->getHost();
        $dnsName = strtolower($host) !== 'localhost' && filter_var(trim($host, '[]'), FILTER_VALIDATE_IP) === false;
        if ($nodes === null ? !($uri->getScheme() === 'https' && $dnsName) : $nodes === []) {
            return null;
        }

        return new Route($host, $nodes, $askNodes);
    }

    /**
     * Asks the API server at $ip for the current nodes, within the 2 s a refresh may take.
     *
     * @return list<string>|string|null see NodeSet::readAnswer()
     *
     * @throws ApiConnectionException when the node did not answer
     */
    private function askNodes(string $ip): array|string|null
    {
        $request = new Request('GET', $this->baseUrl . '/nodes', ['Authorization' => 'Bearer ' . $this->apiKey]);
        $limit = Route::NODES_TIMEOUT;

        return NodeSet::readAnswer($this->transport->send($request, Transport::now() + $limit, $limit, $limit, $ip));
    }

    /** `<id>.r<n>`, the id cut so the whole stays within 128 characters. */
    private static function retryId(string $requestId, int $retry): string
    {
        $suffix = '.r' . $retry;

        return substr($requestId, 0, 128 - strlen($suffix)) . $suffix;
    }

    /** @param array<mixed> $headers checked, since callers without static analysis may pass anything */
    private static function validate(string $url, array $headers, ?string $country, ?string $sessionId, ?string $redirect, ?string $requestId, float $timeout, ?string $format, ?string $content): void
    {
        $problem = self::urlProblem($url);
        self::check($problem === null, 'url ' . $problem);
        foreach ($headers as $name => $value) {
            self::check(is_string($name) && preg_match(self::HEADER_NAME_PATTERN, $name) === 1, sprintf('header name "%s" is not a valid HTTP token', $name));
            self::check(
                is_string($value) || (is_array($value) && array_filter($value, fn(mixed $item): bool => !is_string($item)) === []),
                sprintf('header "%s" must be a string or a list of strings', $name),
            );
        }
        self::check($sessionId === null || preg_match(self::ID_PATTERN, $sessionId) === 1, 'sessionId must be 1-128 characters of [A-Za-z0-9._-]');
        self::check($requestId === null || preg_match(self::ID_PATTERN, $requestId) === 1, 'requestId must be 1-128 characters of [A-Za-z0-9._-]');
        self::check($country === null || preg_match('/^[A-Za-z]{2}$/', $country) === 1, 'country must be two letters');
        self::check($redirect === null || $redirect === 'follow' || $redirect === 'manual', 'redirect must be follow or manual');
        self::check($format === null || $format === 'raw' || $format === 'markdown', 'format must be raw or markdown');
        self::check($content === null || $content === 'full' || $content === 'main', 'content must be full or main');
        self::check($content !== 'main' || $format === 'markdown', 'content main needs format markdown');
        self::check(self::isFetchTimeout($timeout), self::TIMEOUT_RULE);
    }

    /** @param array<string, string|array<string>> $headers */
    private static function payload(string $url, string $method, array $headers, ?string $body, ?string $country, ?string $redirect, ?string $format, ?string $content): string
    {
        $sent = array_map(fn(string|array $value): array => is_array($value) ? array_values($value) : [$value], $headers);

        $payload = ['url' => $url, 'method' => $method, 'headers' => (object) $sent];
        if ($sent !== []) {
            // The order the caller gave its headers in, kept by the service for application headers.
            $payload['headerOrder'] = array_slice(array_keys($sent), 0, self::MAX_HEADER_ORDER);
        }
        if ($body !== null) {
            $payload['body'] = base64_encode($body);
        }
        if ($country !== null) {
            $payload['country'] = strtolower($country);
        }
        if ($redirect === 'manual') {
            $payload['redirect'] = 'manual';
        }
        if ($format !== null) {
            $payload['format'] = $format;
        }
        if ($content !== null) {
            $payload['content'] = $content;
        }

        try {
            return json_encode($payload, JSON_UNESCAPED_SLASHES | JSON_THROW_ON_ERROR);
        } catch (\JsonException $e) {
            throw new ValidationException('url, method and header values must be UTF-8', 0, $e);
        }
    }

    /**
     * Why $url is not an http or https URL with a host, or null when it is. Only the scheme and authority are
     * checked: the rest of the URL is the server's business, so it is never parsed.
     */
    private static function urlProblem(string $url): ?string
    {
        if (preg_match('/[\x00-\x20\x7f]/', $url) === 1) {
            return 'must not contain whitespace or control characters';
        }
        if (preg_match('~^https?://(?:[^/?#]*@)?(?:\[[^/?#\]]+\]|[^/?#:@\[]+)(?::([^/?#@]*))?(?=[/?#]|$)~i', $url, $match) !== 1) {
            return 'must be an absolute http or https URL with a host';
        }
        $port = $match[1] ?? '';
        if ($port !== '' && (preg_match('/^\d{1,5}$/', $port) !== 1 || (int) $port < 1 || (int) $port > 65535)) {
            return 'must have a port from 1 to 65535';
        }

        return null;
    }

    /**
     * urlProblem() for a base URL, as "<name> <problem>". A base URL also may not carry a query or fragment, and
     * must parse as a Guzzle URI, so a bad one fails here rather than on the first call.
     */
    private static function baseUrlProblem(string $name, string $url): ?string
    {
        $problem = self::urlProblem($url) ?? (strpbrk($url, '?#') === false ? null : 'must not have a query or fragment');
        if ($problem === null) {
            try {
                new Uri($url);
            } catch (\InvalidArgumentException $e) {
                $problem = 'is not a valid URL: ' . $e->getMessage();
            }
        }

        return $problem === null ? null : $name . ' ' . $problem;
    }

    /**
     * The key from the argument, else from the environment variable; surrounding whitespace stripped, null when empty.
     *
     * @throws ConfigurationException when the key contains a control character; the message never shows the key
     */
    private static function key(#[\SensitiveParameter] ?string $key, string $argument, string $variable): ?string
    {
        $key = trim($key ?? '');
        $source = $argument;
        if ($key === '') {
            $key = trim(self::env($variable) ?? '');
            $source = $variable;
        }
        if (preg_match('/[\x00-\x1f\x7f]/', $key) === 1) {
            throw new ConfigurationException($source . ' contains a control character');
        }

        return $key === '' ? null : $key;
    }

    /** An environment variable from $_ENV, $_SERVER, then getenv(), as frameworks' .env loaders may fill any of them. */
    private static function env(string $name): ?string
    {
        foreach ([$_ENV[$name] ?? null, $_SERVER[$name] ?? null, getenv($name)] as $value) {
            if (is_string($value) && trim($value) !== '') {
                return $value;
            }
        }

        return null;
    }

    /** @param array<mixed> $nodes checked, since callers without static analysis may pass anything */
    private static function isIpv4List(array $nodes): bool
    {
        return array_filter($nodes, fn(mixed $ip): bool => !NodeSet::isIpv4($ip)) === [];
    }

    private static function isFetchTimeout(float $timeout): bool
    {
        return is_finite($timeout) && $timeout >= self::MIN_TIMEOUT;
    }

    private static function check(bool $valid, string $message): void
    {
        if (!$valid) {
            throw new ValidationException($message);
        }
    }

    private static function page(ResponseInterface $response, string $requestId): Page
    {
        $headers = [];
        foreach ($response->getHeaders() as $name => $values) {
            $headers[strtolower((string) $name)] = array_values($values);
        }
        $body = (string) $response->getBody();
        $decoded = match (strtolower(trim($response->getHeaderLine('Content-Encoding')))) {
            'gzip' => @gzdecode($body, self::MAX_DECODED_BYTES),
            'deflate' => self::inflate($body),
            default => false,
        };
        // zlib's own limit is approximate, so the length is checked again.
        if ($decoded !== false && strlen($decoded) <= self::MAX_DECODED_BYTES) {
            $body = $decoded;
            unset($headers['content-encoding'], $headers['content-length']);
        }

        return new Page(
            status: $response->getStatusCode(),
            headers: $headers,
            body: $body,
            outcome: $response->getHeaderLine('X-DD-Target-Outcome') ?: null,
            requestId: $response->getHeaderLine('X-DD-Request-Id') ?: $requestId,
            finalUrl: $response->getHeaderLine('X-DD-Final-Url') ?: null,
            redirects: Transport::intHeader($response, 'X-DD-Redirects'),
            sessionId: $response->getHeaderLine('X-DD-Session-Id') ?: null,
            sessionState: $response->getHeaderLine('X-DD-Session-State') ?: null,
            retryAfterMs: Transport::intHeader($response, 'X-DD-Retry-After-Ms'),
            format: $response->getHeaderLine('X-DD-Format') ?: null,
            formatReason: $response->getHeaderLine('X-DD-Format-Reason') ?: null,
        );
    }

    /** Deflate is zlib-wrapped by the spec but raw in the wild; accept both. */
    private static function inflate(string $body): string|false
    {
        $inflated = @gzuncompress($body, self::MAX_DECODED_BYTES);

        return $inflated !== false ? $inflated : @gzinflate($body, self::MAX_DECODED_BYTES);
    }

    private static function apiError(ResponseInterface $response): ApiException
    {
        $data = json_decode((string) $response->getBody(), true);
        $data = is_array($data) ? $data : [];
        $code = is_string($data['code'] ?? null) && $data['code'] !== '' ? $data['code'] : 'unknown';
        $message = is_string($data['error'] ?? null) && $data['error'] !== '' ? $data['error'] : $code;
        $bodyRequestId = is_string($data['requestId'] ?? null) ? $data['requestId'] : null;
        return ApiException::create(
            $message,
            $response->getStatusCode(),
            $code,
            $response->getHeaderLine('X-DD-Request-Id') ?: $bodyRequestId,
            Transport::intHeader($response, 'X-DD-Retry-After-Ms') ?? Transport::retryAfterMs($response),
        );
    }
}
