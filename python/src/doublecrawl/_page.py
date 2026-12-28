from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any, Literal, Optional, Union

import httpx

from ._errors import AbsentError, RefusedError

Outcome = Union[Literal["delivered", "absent", "refused", "request_error", "unreached"], str]
"""The service's verdict on a page. New values may appear: treat any other than `delivered`
and `absent` as not delivered."""

SessionState = Union[Literal["new", "continued", "rotated"], str]
"""What the service did with a call's session."""


@dataclass(frozen=True, eq=False)
class Page:
    """The target's answer, relayed by the service.

    Attributes:
        status: The target's HTTP status.
        headers: The target's headers; case-insensitive, repeated headers such as `Set-Cookie`
            kept apart (`headers.get_list("set-cookie")`).
        body: The body bytes, gzip/deflate already decoded.
        outcome: The service's verdict: `delivered`, `absent`, `refused`, `unreached`
            or `request_error`.
        request_id: The id the service filed the request under.
        final_url: The URL the target answered from after redirects, when the service says.
        redirects: How many redirects were followed, when the service says.
        session_id: The session the request ran in, when one was asked for.
        session_state: `new`, `continued` or `rotated`, for a session request.
        retry_after_ms: When the service advises trying again, how long to wait.
        format: `markdown` when the body was turned into Markdown, `raw` when it is as the
            website sent it; None unless `format="markdown"` was asked for.
        format_reason: Why the body stayed `raw` (`not_html`, `status`, `empty`,
            `too_large`, ...); new values may appear.
    """

    status: int
    headers: httpx.Headers = field(repr=False)
    body: bytes = field(repr=False)
    outcome: Outcome
    request_id: Optional[str]
    final_url: Optional[str]
    redirects: Optional[int]
    session_id: Optional[str]
    session_state: Optional[SessionState]
    retry_after_ms: Optional[int]
    format: Optional[Union[Literal["markdown", "raw"], str]] = None
    format_reason: Optional[str] = None

    def text(self) -> str:
        """The body as UTF-8, invalid bytes replaced with U+FFFD."""
        return self.body.decode("utf-8", errors="replace")

    def json(self) -> Any:
        """The body parsed as JSON; raises `ValueError` when it is not JSON."""
        return json.loads(self.body)

    def raise_for_outcome(self) -> Page:
        """Returns this page when delivered; raises `AbsentError` or `RefusedError` otherwise."""
        if self.outcome == "delivered":
            return self
        if self.outcome == "absent":
            raise AbsentError(self)
        raise RefusedError(self)
