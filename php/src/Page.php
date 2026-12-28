<?php

declare(strict_types=1);

namespace DoubleCrawl;

use DoubleCrawl\Exception\AbsentException;
use DoubleCrawl\Exception\RefusedException;

/** The target's answer, relayed by DoubleCrawl. */
final class Page
{
    /** Values of $outcome. New ones may appear: treat any other than delivered and absent as not delivered. */
    public const OUTCOME_DELIVERED = 'delivered';
    public const OUTCOME_ABSENT = 'absent';
    public const OUTCOME_REFUSED = 'refused';
    public const OUTCOME_REQUEST_ERROR = 'request_error';
    public const OUTCOME_UNREACHED = 'unreached';

    /** Values of $sessionState. */
    public const SESSION_NEW = 'new';
    public const SESSION_CONTINUED = 'continued';
    public const SESSION_ROTATED = 'rotated';

    /**
     * @param int $status the target's HTTP status
     * @param array<string, list<string>> $headers the target's headers, lower-cased names, every value kept
     * @param string $body the target's body bytes. gzip and deflate are decoded and `content-encoding` and
     *     `content-length` dropped from $headers; a body that cannot be decoded, would decode to more than 16 MiB,
     *     or uses another encoding is kept as sent, with its `content-encoding`
     * @param ?string $outcome `delivered`, `absent`, `refused`, `unreached`, `request_error`, or a newer value
     * @param string $requestId id of the request, for support
     * @param ?string $finalUrl URL after redirects, when DoubleCrawl reported one
     * @param ?int $redirects redirects followed, when DoubleCrawl reported them
     * @param ?string $sessionId the session this request ran in
     * @param ?string $sessionState `new`, `continued` or `rotated`
     * @param ?int $retryAfterMs DoubleCrawl's advice on when to ask again; the target's Retry-After is never read
     * @param ?string $format `markdown` when the body was converted, `raw` when it is as the website sent it; null
     *     when Markdown was not asked for. New values may appear
     * @param ?string $formatReason why the body is `raw`, such as `not_html`; new values may appear
     */
    public function __construct(
        public readonly int $status,
        public readonly array $headers,
        public readonly string $body,
        public readonly ?string $outcome,
        public readonly string $requestId,
        public readonly ?string $finalUrl = null,
        public readonly ?int $redirects = null,
        public readonly ?string $sessionId = null,
        public readonly ?string $sessionState = null,
        public readonly ?int $retryAfterMs = null,
        public readonly ?string $format = null,
        public readonly ?string $formatReason = null,
    ) {}

    /** First value of a header, looked up case-insensitively. */
    public function header(string $name): ?string
    {
        return $this->headers[strtolower($name)][0] ?? null;
    }

    /** The body as UTF-8, with U+FFFD in place of invalid bytes. */
    public function text(): string
    {
        $text = json_decode(json_encode($this->body, JSON_INVALID_UTF8_SUBSTITUTE | JSON_THROW_ON_ERROR), false, 1, JSON_THROW_ON_ERROR);

        return is_string($text) ? $text : '';
    }

    /**
     * The body parsed as JSON, objects as associative arrays.
     *
     * @throws \JsonException when the body is not JSON
     */
    public function json(): mixed
    {
        return json_decode($this->body, true, 512, JSON_THROW_ON_ERROR);
    }

    /**
     * Returns the page when the target delivered it.
     *
     * @throws AbsentException when the outcome is `absent`
     * @throws RefusedException for any other outcome
     */
    public function raiseForOutcome(): self
    {
        return match ($this->outcome) {
            self::OUTCOME_DELIVERED => $this,
            self::OUTCOME_ABSENT => throw new AbsentException($this),
            default => throw new RefusedException($this),
        };
    }
}
