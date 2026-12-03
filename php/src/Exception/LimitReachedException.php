<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** A cost or key limit was reached (402); see retryAfterMs. */
class LimitReachedException extends ApiException {}
