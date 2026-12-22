<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** The target's domain is on DoubleCrawl's restricted list (403 `target_blocked`, from older routers). Not fetched and not billed, unless the URL redirected to a restricted domain: then the fetch is billed and its content withheld. Never retried. */
class TargetBlockedException extends PermissionDeniedException {}
