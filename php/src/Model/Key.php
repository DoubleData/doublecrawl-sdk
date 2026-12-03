<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** An API key of the workspace. */
final class Key
{
    /**
     * @param string $id key id
     * @param string $name key name
     * @param string $owner email of the member who owns it
     * @param string $status `active`, `expired` or `revoked`
     * @param \DateTimeImmutable $createdAt when it was created
     * @param ?\DateTimeImmutable $lastUsedAt when it was last used; null when never
     */
    public function __construct(
        public readonly string $id,
        public readonly string $name,
        public readonly string $owner,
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
            Json::string($data, 'owner'),
            Json::string($data, 'status'),
            Json::time($data, 'createdAt'),
            Json::nullableTime($data, 'lastUsedAt'),
        );
    }
}
