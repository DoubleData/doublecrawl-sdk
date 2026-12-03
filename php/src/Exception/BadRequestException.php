<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** DoubleCrawl rejected the request (400, 404, 405, 408, 413, 422). */
class BadRequestException extends ApiException {}
