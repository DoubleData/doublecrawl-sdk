<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** No API server was usable; getPrevious() is the last node's error, if any. */
class ApiUnavailableException extends ApiConnectionException {}
