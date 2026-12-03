<?php

declare(strict_types=1);

namespace DoubleCrawl\Exception;

use DoubleCrawl\Page;

/** Thrown by Page::raiseForOutcome() for any outcome other than `delivered` or `absent`. */
class RefusedException extends DoubleCrawlException
{
    public function __construct(public readonly Page $page)
    {
        parent::__construct(sprintf('The target answered %d with outcome %s', $page->status, $page->outcome ?? 'none'));
    }
}
