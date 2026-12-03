<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** One page of invoices, newest first. */
final class InvoicePage
{
    /**
     * @param list<Invoice> $items the invoices on this page
     * @param ?string $nextCursor pass to invoices() for the next page; null on the last page
     */
    public function __construct(
        public readonly array $items,
        public readonly ?string $nextCursor,
    ) {}

    /**
     * @internal
     *
     * @param array<mixed> $data
     */
    public static function fromArray(array $data): self
    {
        return new self(
            array_map(Invoice::fromArray(...), Json::objects($data, 'items')),
            Json::nullableString($data, 'nextCursor'),
        );
    }
}
