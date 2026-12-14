<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** The target's domain is on DoubleCrawl's restricted list (403 `target_blocked`). Not fetched, not billed, never retried. */
class TargetBlockedException extends PermissionDeniedException {}
