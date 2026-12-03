<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** The account has no credits left (402 credits_exhausted). */
class InsufficientCreditsException extends ApiException {}
