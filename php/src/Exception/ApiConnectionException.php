<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** No answer from DoubleCrawl: the connection failed, or something other than DoubleCrawl answered. */
class ApiConnectionException extends DoubleCrawlException
{
    /** @param ?int $status HTTP status of the foreign answer, null when there was none */
    public function __construct(string $message, public readonly ?int $status = null, ?\Throwable $previous = null)
    {
        parent::__construct($message, 0, $previous);
    }
}
