<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

/** No route reached the target (502 target_unreached); see retryAfterMs. */
class TargetUnreachedException extends ApiException {}
