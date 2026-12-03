<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** No router node was usable; getPrevious() is the last node's error, if any. */
class ApiUnavailableException extends ApiConnectionException {}
