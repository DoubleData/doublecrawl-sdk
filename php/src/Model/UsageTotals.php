<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** Requests and credits over the whole range. */
final class UsageTotals
{
    /**
     * @param int $requests requests made
     * @param int $credits credits spent
     */
    public function __construct(
        public readonly int $requests,
        public readonly int $credits,
    ) {}

    /**
     * @internal
     *
     * @param array<mixed> $data
     */
    public static function fromArray(array $data): self
    {
        return new self(
            Json::int($data, 'requests'),
            Json::credits($data, 'credits'),
        );
    }
}
