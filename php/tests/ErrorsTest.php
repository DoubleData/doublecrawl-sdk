<?php

declare(strict_types=1);

namespace DoubleCrawl\Tests;

use DoubleCrawl\Exception\ApiException;
use DoubleCrawl\Exception\PermissionDeniedException;
use DoubleCrawl\Exception\RateLimitException;
use DoubleCrawl\Exception\TargetBlockedException;
use PHPUnit\Framework\TestCase;

final class ErrorsTest extends TestCase
{
    public function testTargetBlockedIsAPermissionDenied(): void
    {
        $e = ApiException::create('target domain is on the restricted list', 403, 'target_blocked', 'r1', null);
        self::assertInstanceOf(TargetBlockedException::class, $e);
        self::assertInstanceOf(PermissionDeniedException::class, $e);
    }

    public function testOther403StaysPlain(): void
    {
        $e = ApiException::create('suspended', 403, 'requester_suspended', 'r1', null);
        self::assertSame(PermissionDeniedException::class, $e::class);
    }

    public function testTargetRateLimitedIsARateLimit(): void
    {
        $e = ApiException::create('rate limited', 429, 'target_rate_limited', 'r1', 1000);
        self::assertSame(RateLimitException::class, $e::class);
    }
}
