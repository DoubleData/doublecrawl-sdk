<?php

declare(strict_types=1);

namespace DoubleCrawl;

use DoubleCrawl\Exception\ApiConnectionException;
use DoubleCrawl\Exception\ApiException;
use DoubleCrawl\Exception\ConfigurationException;
use DoubleCrawl\Model\Agent;
use DoubleCrawl\Model\Balance;
use DoubleCrawl\Model\InvoicePage;
use DoubleCrawl\Model\Key;
use DoubleCrawl\Model\Usage;
use GuzzleHttp\Psr7\Request;
use Psr\Http\Message\ResponseInterface;

/** The Billing API: read-only credits, usage, invoices, keys and agents. 429 and 503 are retried. */
final class Billing
{
    private const RETRIED = [429, 503];
    private const MAX_WAIT = 30.0;

    /** @internal built by DoubleCrawl */
    public function __construct(
        private readonly Transport $transport,
        #[\SensitiveParameter]
        private readonly ?string $key,
        private readonly string $baseUrl,
        private readonly float $timeout,
        private readonly int $maxRetries,
    ) {}

    /** @return array<string, mixed> what var_dump() and print_r() show: everything but the key */
    public function __debugInfo(): array
    {
        return ['baseUrl' => $this->baseUrl, 'timeout' => $this->timeout, 'maxRetries' => $this->maxRetries];
    }

    /**
     * Credits left, in total and per lot.
     *
     * @throws ConfigurationException when no billing key is set
     * @throws ApiException when the Billing API answers with an error
     * @throws ApiConnectionException when the Billing API cannot be reached (ApiTimeoutException when out of time),
     *     or when the answer is not what the Billing API documents
     */
    public function balance(): Balance
    {
        return Balance::fromArray($this->get('balance'));
    }

    /**
     * Requests and credits per key and agent, or per key, agent and UTC day.
     *
     * @param ?\DateTimeInterface $from first day included, sent as the date it shows in its own timezone (Y-m-d);
     *     without from and to the service reports the last 30 days, today included
     * @param ?\DateTimeInterface $to first day not included (exclusive), sent the same way; the service defaults to tomorrow
     * @param bool $byDay one item per key, agent and day instead of per key and agent
     *
     * @throws ConfigurationException when no billing key is set
     * @throws ApiException when the Billing API answers with an error
     * @throws ApiConnectionException when the Billing API cannot be reached (ApiTimeoutException when out of time),
     *     or when the answer is not what the Billing API documents
     */
    public function usage(?\DateTimeInterface $from = null, ?\DateTimeInterface $to = null, bool $byDay = false): Usage
    {
        return Usage::fromArray($this->get('usage', array_filter([
            'from' => $from?->format('Y-m-d'),
            'to' => $to?->format('Y-m-d'),
            'by' => $byDay ? 'day' : null,
        ], fn(?string $value): bool => $value !== null)));
    }

    /**
     * One page of invoices, newest first.
     *
     * @param ?string $cursor the previous page's nextCursor
     *
     * @throws ConfigurationException when no billing key is set
     * @throws ApiException when the Billing API answers with an error
     * @throws ApiConnectionException when the Billing API cannot be reached (ApiTimeoutException when out of time),
     *     or when the answer is not what the Billing API documents
     */
    public function invoices(?string $cursor = null): InvoicePage
    {
        return InvoicePage::fromArray($this->get('invoices', $cursor === null ? [] : ['cursor' => $cursor]));
    }

    /**
     * API keys of the workspace, newest first.
     *
     * @return list<Key>
     *
     * @throws ConfigurationException when no billing key is set
     * @throws ApiException when the Billing API answers with an error
     * @throws ApiConnectionException when the Billing API cannot be reached (ApiTimeoutException when out of time),
     *     or when the answer is not what the Billing API documents
     */
    public function keys(): array
    {
        return array_map(Key::fromArray(...), Json::objects($this->get('keys'), 'items'));
    }

    /**
     * Connected agents of the workspace, newest first.
     *
     * @return list<Agent>
     *
     * @throws ConfigurationException when no billing key is set
     * @throws ApiException when the Billing API answers with an error
     * @throws ApiConnectionException when the Billing API cannot be reached (ApiTimeoutException when out of time),
     *     or when the answer is not what the Billing API documents
     */
    public function agents(): array
    {
        return array_map(Agent::fromArray(...), Json::objects($this->get('agents'), 'items'));
    }

    /**
     * GETs a path, retrying 429 and 503 while the wait fits before the call's deadline.
     *
     * @param array<string, string> $query
     *
     * @return array<mixed> the decoded JSON object
     */
    private function get(string $path, array $query = []): array
    {
        if ($this->key === null) {
            throw new ConfigurationException('no billing key: pass billingKey or set DOUBLECRAWL_BILLING_KEY'
                . ' (create one at https://app.doublecrawl.com/keys)');
        }
        $deadline = Transport::now() + $this->timeout;
        $uri = $this->baseUrl . '/' . $path . ($query === [] ? '' : '?' . http_build_query($query));
        $request = new Request('GET', $uri, ['Authorization' => 'Bearer ' . $this->key, 'Accept' => 'application/json']);

        for ($retry = 0; ; $retry++) {
            $response = $this->transport->send($request, $deadline, $this->timeout);
            $status = $response->getStatusCode();
            if ($status >= 200 && $status < 300) {
                return Json::decode((string) $response->getBody());
            }
            $error = self::problem($response);
            $wait = min(self::MAX_WAIT, $error->retryAfterMs === null ? 2 ** $retry : $error->retryAfterMs / 1000);
            // A wait that leaves the next attempt under a second ends in a timeout; the error with its retryAfterMs says more.
            if (!in_array($status, self::RETRIED, true) || $retry >= $this->maxRetries || Transport::now() + $wait + 1 > $deadline) {
                throw $error;
            }
            Transport::sleep($wait);
        }
    }

    /** Maps an application/problem+json answer, or any other error answer, to its exception. */
    private static function problem(ResponseInterface $response): ApiException
    {
        $data = json_decode((string) $response->getBody(), true);
        $text = fn(string $name): ?string => is_array($data) && is_string($data[$name] ?? null) && $data[$name] !== '' ? $data[$name] : null;
        $code = $text('code') ?? 'unknown';
        $detail = $text('detail');
        return ApiException::create(
            ($text('title') ?? $code) . ($detail === null ? '' : ': ' . $detail),
            $response->getStatusCode(),
            $code,
            null,
            Transport::retryAfterMs($response),
        );
    }
}
