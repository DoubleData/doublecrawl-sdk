<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** An agent connected to the workspace. */
final class Agent
{
    /**
     * @param string $id agent id
     * @param string $name agent name
     * @param string $client the client it connected with, e.g. `claude-code`
     * @param ?string $owner email of the member who connected it, when known
     * @param string $status `active` or `revoked`
     * @param \DateTimeImmutable $createdAt when it was connected
     * @param ?\DateTimeImmutable $lastUsedAt when it was last used; null when never
     */
    public function __construct(
        public readonly string $id,
        public readonly string $name,
        public readonly string $client,
        public readonly ?string $owner,
        public readonly string $status,
        public readonly \DateTimeImmutable $createdAt,
        public readonly ?\DateTimeImmutable $lastUsedAt,
    ) {}

    /**
     * @internal
     *
     * @param array<mixed> $data
     */
    public static function fromArray(array $data): self
    {
        return new self(
            Json::string($data, 'id'),
            Json::string($data, 'name'),
            Json::string($data, 'client'),
            Json::nullableString($data, 'owner'),
            Json::string($data, 'status'),
            Json::time($data, 'createdAt'),
            Json::nullableTime($data, 'lastUsedAt'),
        );
    }
}
