<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** Requests and credits of one key or agent, on one day when grouped by day. */
final class UsageItem
{
    /**
     * @param ?string $keyId the API key, when the requests came from one
     * @param ?string $agentId the agent, when the requests came from one
     * @param string $name name of the key or agent
     * @param ?\DateTimeImmutable $day the UTC day (midnight UTC) when grouped by day, else null
     * @param int $requests requests made
     * @param int $credits credits spent
     */
    public function __construct(
        public readonly ?string $keyId,
        public readonly ?string $agentId,
        public readonly string $name,
        public readonly ?\DateTimeImmutable $day,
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
            Json::nullableString($data, 'keyId'),
            Json::nullableString($data, 'agentId'),
            Json::string($data, 'name'),
            Json::nullableDate($data, 'day'),
            Json::int($data, 'requests'),
            Json::credits($data, 'credits'),
        );
    }
}
