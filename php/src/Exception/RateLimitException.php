<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** Too many requests (429). */
class RateLimitException extends ApiException {}
