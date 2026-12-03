<?php

declare(strict_types=1);

namespace DoubleCrawl\Model;

use DoubleCrawl\Json;

/** One invoice. */
final class Invoice
{
    /**
     * @param string $id invoice id
     * @param \DateTimeImmutable $date when it was issued
     * @param ?string $number invoice number, once finalised
     * @param ?string $description what it was for
     * @param int $amountCents amount in cents
     * @param string $status `paid`, `partially_refunded`, `refunded`, `open`, `void` or `uncollectible`
     * @param ?string $pdfUrl link to the PDF
     * @param ?string $hostedUrl link to the hosted invoice page
     */
    public function __construct(
        public readonly string $id,
        public readonly \DateTimeImmutable $date,
        public readonly ?string $number,
        public readonly ?string $description,
        public readonly int $amountCents,
        public readonly string $status,
        public readonly ?string $pdfUrl,
        public readonly ?string $hostedUrl,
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
            Json::time($data, 'date'),
            Json::nullableString($data, 'number'),
            Json::nullableString($data, 'description'),
            Json::int($data, 'amountCents'),
            Json::string($data, 'status'),
            Json::nullableString($data, 'pdfUrl'),
            Json::nullableString($data, 'hostedUrl'),
        );
    }
}
