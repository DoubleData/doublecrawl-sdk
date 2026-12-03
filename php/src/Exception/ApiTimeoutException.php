<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** The call ran out of time before DoubleCrawl answered. */
class ApiTimeoutException extends ApiConnectionException {}
