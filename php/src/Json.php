<?php

declare(strict_types=1);

namespace DoubleCrawl;

use DoubleCrawl\Exception\ApiConnectionException;

/**
 * Typed reads from decoded Billing API answers; anything off the documented shape throws.
 *
 * @internal
 */
final class Json
{
    /** @return array<mixed> */
    public static function decode(string $body): array
    {
        $data = json_decode($body, true);

        return is_array($data) ? $data : throw new ApiConnectionException('Unexpected billing answer: not a JSON object');
    }

    /** @param array<mixed> $data */
    public static function string(array $data, string $name): string
    {
        return is_string($data[$name] ?? null) ? $data[$name] : throw self::unexpected($name, 'a string');
    }

    /** @param array<mixed> $data */
    public static function nullableString(array $data, string $name): ?string
    {
        return ($data[$name] ?? null) === null ? null : self::string($data, $name);
    }

    /** @param array<mixed> $data */
    public static function int(array $data, string $name): int
    {
        return is_int($data[$name] ?? null) ? $data[$name] : throw self::unexpected($name, 'an integer');
    }

    /**
     * Credits, sent as a decimal string so no JSON parser rounds them.
     *
     * @param array<mixed> $data
     */
    public static function credits(array $data, string $name): int
    {
        $text = self::string($data, $name);
        $value = preg_match('/^-?\d+$/', $text) === 1 ? filter_var($text, FILTER_VALIDATE_INT) : false;

        return $value === false ? throw self::unexpected($name, 'a 64-bit integer string') : $value;
    }

    /**
     * An ISO-8601 timestamp such as `2026-11-15T10:02:11.000Z`, in UTC.
     *
     * @param array<mixed> $data
     */
    public static function time(array $data, string $name): \DateTimeImmutable
    {
        $value = self::string($data, $name);
        $time = self::parse('Y-m-d\TH:i:s.uP', $value) ?? self::parse('Y-m-d\TH:i:sP', $value);

        return $time === null ? throw self::unexpected($name, 'an ISO-8601 timestamp') : $time->setTimezone(new \DateTimeZone('UTC'));
    }

    /** @param array<mixed> $data */
    public static function nullableTime(array $data, string $name): ?\DateTimeImmutable
    {
        return ($data[$name] ?? null) === null ? null : self::time($data, $name);
    }

    /**
     * A `YYYY-MM-DD` day, as midnight UTC.
     *
     * @param array<mixed> $data
     */
    public static function date(array $data, string $name): \DateTimeImmutable
    {
        return self::parse('!Y-m-d', self::string($data, $name)) ?? throw self::unexpected($name, 'a YYYY-MM-DD day');
    }

    /** @param array<mixed> $data */
    public static function nullableDate(array $data, string $name): ?\DateTimeImmutable
    {
        return ($data[$name] ?? null) === null ? null : self::date($data, $name);
    }

    /**
     * @param array<mixed> $data
     *
     * @return array<mixed>
     */
    public static function object(array $data, string $name): array
    {
        return is_array($data[$name] ?? null) ? $data[$name] : throw self::unexpected($name, 'an object');
    }

    /**
     * @param array<mixed> $data
     *
     * @return list<array<mixed>>
     */
    public static function objects(array $data, string $name): array
    {
        $items = $data[$name] ?? null;
        if (!is_array($items) || !array_is_list($items)) {
            throw self::unexpected($name, 'a list');
        }

        return array_map(fn(mixed $item): array => is_array($item) ? $item : throw self::unexpected($name, 'a list of objects'), $items);
    }

    /** Parses exactly $format; null for anything else, including out-of-range fields that PHP would roll over. */
    private static function parse(string $format, string $value): ?\DateTimeImmutable
    {
        $parsed = \DateTimeImmutable::createFromFormat($format, $value, new \DateTimeZone('UTC'));
        $errors = \DateTimeImmutable::getLastErrors();

        return $parsed === false || ($errors !== false && $errors['warning_count'] > 0) ? null : $parsed;
    }

    private static function unexpected(string $name, string $type): ApiConnectionException
    {
        return new ApiConnectionException(sprintf('Unexpected billing answer: "%s" is not %s', $name, $type));
    }
}
