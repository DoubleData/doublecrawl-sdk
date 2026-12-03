<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** Credits from one source. */
final class Lot
{
    /**
     * @param string $id lot id
     * @param string $source where the credits came from, e.g. `signup`
     * @param int $amount credits granted
     * @param int $remaining credits left
     * @param ?\DateTimeImmutable $expiresAt when the credits expire; null when they never do
     * @param \DateTimeImmutable $createdAt when the lot was granted
     */
    public function __construct(
        public readonly string $id,
        public readonly string $source,
        public readonly int $amount,
        public readonly int $remaining,
        public readonly ?\DateTimeImmutable $expiresAt,
        public readonly \DateTimeImmutable $createdAt,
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
            Json::string($data, 'source'),
            Json::credits($data, 'amount'),
            Json::credits($data, 'remaining'),
            Json::nullableTime($data, 'expiresAt'),
            Json::time($data, 'createdAt'),
        );
    }
}
