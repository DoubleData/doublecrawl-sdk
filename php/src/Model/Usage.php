<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** Requests and credits per key and agent over a range of UTC days. */
final class Usage
{
    /**
     * @param \DateTimeImmutable $from first day included (midnight UTC)
     * @param \DateTimeImmutable $to first day not included (midnight UTC); the range is exclusive
     * @param string $by `key`, or `day` when grouped by day
     * @param list<UsageItem> $items one per key or agent (and day)
     * @param UsageTotals $totals sums over every item
     */
    public function __construct(
        public readonly \DateTimeImmutable $from,
        public readonly \DateTimeImmutable $to,
        public readonly string $by,
        public readonly array $items,
        public readonly UsageTotals $totals,
    ) {}

    /**
     * @internal
     *
     * @param array<mixed> $data
     */
    public static function fromArray(array $data): self
    {
        return new self(
            Json::date($data, 'from'),
            Json::date($data, 'to'),
            Json::string($data, 'by'),
            array_map(UsageItem::fromArray(...), Json::objects($data, 'items')),
            UsageTotals::fromArray(Json::object($data, 'totals')),
        );
    }
}
