<?php

declare(strict_types=1);

namespace DoubleCrawl;

use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiTimeoutException;
use GuzzleHttp\ClientInterface;
use GuzzleHttp\Exception\ConnectException;
use GuzzleHttp\Exception\GuzzleException;
use GuzzleHttp\Exception\RequestException;
use Psr\Http\Message\RequestInterface;
use Psr\Http\Message\ResponseInterface;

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

    public function __construct(private readonly ClientInterface $http) {}

    /**
     * Sends $request with whatever time is left before $deadline.
     *
     * @param float $deadline monotonic seconds, from now()
     * @param float $timeout the whole call's timeout, for the error message
     *
     * @throws ApiTimeoutException when the deadline passes first
     * @throws ApiConnectionException when nothing answered
     */
    public function send(RequestInterface $request, float $deadline, float $timeout): ResponseInterface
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
        if (extension_loaded('curl')) {
            // libcurl silently re-sends a request whose reused connection died before answering; a fresh connection per request, never pooled, rules that out.
            $options['curl'] = [CURLOPT_FRESH_CONNECT => true, CURLOPT_FORBID_REUSE => true];
        }

        try {
            return $this->http->send($request->withHeader('User-Agent', self::USER_AGENT), $options);
        } catch (GuzzleException $e) {
            if (self::now() >= $deadline || self::errno($e) === self::CURLE_OPERATION_TIMEDOUT) {
                throw self::timeoutError($timeout, $e);
            }
            throw new ApiConnectionException('Could not reach DoubleCrawl: ' . $e->getMessage(), null, $e);
        }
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

    private static function errno(GuzzleException $e): mixed
    {
        return $e instanceof ConnectException || $e instanceof RequestException ? ($e->getHandlerContext()['errno'] ?? null) : null;
    }

    private static function timeoutError(float $timeout, ?\Throwable $previous = null): ApiTimeoutException
    {
        return new ApiTimeoutException(sprintf('DoubleCrawl did not answer within %s s', $timeout), null, $previous);
    }
}
