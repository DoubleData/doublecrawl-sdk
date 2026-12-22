<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** Too many requests (429 `concurrency_limit_reached`), or the target's domain is paced (429 `target_rate_limited`, not billed). */
class RateLimitException extends ApiException {}
