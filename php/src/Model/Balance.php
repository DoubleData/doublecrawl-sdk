<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** Credits left, in total and per lot. */
final class Balance
{
    /**
     * @param int $total credits left across every lot
     * @param list<Lot> $lots the lots
     */
    public function __construct(
        public readonly int $total,
        public readonly array $lots,
    ) {}

    /**
     * @internal
     *
     * @param array<mixed> $data
     */
    public static function fromArray(array $data): self
    {
        return new self(
            Json::credits($data, 'total'),
            array_map(Lot::fromArray(...), Json::objects($data, 'lots')),
        );
    }
}
