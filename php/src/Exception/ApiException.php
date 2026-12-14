<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** DoubleCrawl answered for itself with an error. */
class ApiException extends DoubleCrawlException
{
    /**
     * The message ends with the status, code and request id, e.g. `no credits left (status 402, code
     * credits_exhausted, request id 3f1c)`.
     *
     * @param int $status HTTP status of the answer
     * @param string $errorCode machine-readable code, e.g. `credits_exhausted`; `unknown` when the body had none
     * @param ?string $requestId id of the request, for support
     * @param ?int $retryAfterMs how long to wait before asking again, when DoubleCrawl said
     */
    final public function __construct(
        string $message,
        public readonly int $status,
        public readonly string $errorCode,
        public readonly ?string $requestId = null,
        public readonly ?int $retryAfterMs = null,
    ) {
        $details = "status {$status}, code {$errorCode}";
        if ($requestId !== null && $requestId !== '') {
            $details .= ", request id {$requestId}";
        }
        parent::__construct("{$message} ({$details})");
    }

    /**
     * Builds the subclass that matches the status and code.
     *
     * @internal
     */
    public static function create(string $message, int $status, string $errorCode, ?string $requestId, ?int $retryAfterMs): self
    {
        $class = match (true) {
            in_array($status, [400, 404, 405, 408, 413, 422], true) => BadRequestException::class,
            $status === 401 => AuthenticationException::class,
            $status === 402 && $errorCode === 'credits_exhausted' => InsufficientCreditsException::class,
            $status === 402 => LimitReachedException::class,
            $status === 403 && $errorCode === 'target_blocked' => TargetBlockedException::class,
            $status === 403 => PermissionDeniedException::class,
            $status === 429 => RateLimitException::class,
            $status === 502 && $errorCode === 'target_unreached' => TargetUnreachedException::class,
            $status >= 500 => ServerException::class,
            default => self::class,
        };

        return new $class($message, $status, $errorCode, $requestId, $retryAfterMs);
    }
}
