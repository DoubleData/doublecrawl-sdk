from __future__ import annotations

from functools import partial
from typing import TYPE_CHECKING, Any, Optional

if TYPE_CHECKING:
    from ._page import Page


class DoubleCrawlError(Exception):
    """Base class of every error this SDK raises."""


class ValidationError(DoubleCrawlError):
    """A call's arguments are invalid; nothing was sent."""


class ConfigurationError(DoubleCrawlError):
    """The client lacks something it needs, such as an API key."""


class APIConnectionError(DoubleCrawlError):
    """The service could not be reached, or its answer was not one it gives.

    `status` is the HTTP status when an answer arrived without `X-DD-Answered-By`.
    """

    def __init__(self, message: str, status: Optional[int] = None) -> None:
        super().__init__(message)
        self.status = status


class APITimeoutError(APIConnectionError):
    """The call's timeout passed before the service answered."""


class APIUnavailableError(APIConnectionError):
    """No API server was usable; `__cause__` is the last node's error, if any. Retried as that
    error would be, and as a refused connection when no node was tried."""


class OutcomeError(DoubleCrawlError):
    """Raised by `Page.raise_for_outcome()` for a page that was not delivered; `page` holds the
    target's answer. Catch this to handle `AbsentError` and `RefusedError` alike."""

    def __init__(self, page: Page) -> None:
        super().__init__(f"target {page.outcome} with status {page.status}")
        self.page = page

    def __reduce__(self) -> tuple[Any, ...]:
        return type(self), (self.page,)


class AbsentError(OutcomeError):
    """The target said the page does not exist; `page` holds its answer."""


class RefusedError(OutcomeError):
    """The target refused or rejected the request; `page` holds its answer."""


class APIError(DoubleCrawlError):
    """The service answered with an error.

    Attributes:
        status: The HTTP status of the answer.
        code: A stable machine-readable code, `unknown` when the answer gave none.
        message: What went wrong, in words.
        request_id: The id the service filed the request under; None for Billing errors.
        retry_after_ms: How long the service advises waiting before asking again, if it says.
    """

    def __init__(
        self,
        message: str,
        *,
        status: int,
        code: str,
        request_id: Optional[str] = None,
        retry_after_ms: Optional[int] = None,
    ) -> None:
        super().__init__(message)
        self.message = message
        self.status = status
        self.code = code
        self.request_id = request_id
        self.retry_after_ms = retry_after_ms

    def __str__(self) -> str:
        details = f"status {self.status}, code {self.code}"
        if self.request_id:
            details += f", request id {self.request_id}"
        return f"{self.message} ({details})"

    def __repr__(self) -> str:
        return (
            f"{type(self).__name__}(status={self.status}, code={self.code!r}, "
            f"message={self.message!r}, request_id={self.request_id!r}, "
            f"retry_after_ms={self.retry_after_ms!r})"
        )

    def __reduce__(self) -> tuple[Any, ...]:
        return partial(type(self), self.message, status=self.status, code=self.code), (), vars(self)


class BadRequestError(APIError):
    """The service rejected the request as malformed or not carriable (400, 404, 405, 408, 413,
    422)."""


class AuthenticationError(APIError):
    """The key is missing, unknown or revoked (401)."""


class InsufficientCreditsError(APIError):
    """The account has no credits left (402 `credits_exhausted`)."""


class LimitReachedError(APIError):
    """A cost or key limit is reached (402)."""


class PermissionDeniedError(APIError):
    """This key or account may not do this (403)."""


class TargetBlockedError(PermissionDeniedError):
    """The target's domain is on DoubleCrawl's restricted list (403 `target_blocked`, from routers
    before ADR 0076). Not fetched and not billed, unless the URL redirected to a restricted domain:
    then the fetch is billed and its content withheld. Never retried."""


class RateLimitError(APIError):
    """Too many requests (429 `concurrency_limit_reached`), or the target's domain is paced (429
    `target_rate_limited`, not billed)."""


class TargetUnreachedError(APIError):
    """No route reached the target in time (502 `target_unreached`)."""


class ServerError(APIError):
    """The service failed (5xx)."""


def api_error(
    status: int, code: str, message: str, request_id: Optional[str], retry_after_ms: Optional[int]
) -> APIError:
    """Builds the `APIError` subclass that `status` and `code` map to."""
    cls: type[APIError]
    if status in (400, 404, 405, 408, 413, 422):
        cls = BadRequestError
    elif status == 401:
        cls = AuthenticationError
    elif status == 402:
        cls = InsufficientCreditsError if code == "credits_exhausted" else LimitReachedError
    elif status == 403 and code == "target_blocked":
        cls = TargetBlockedError
    elif status == 403:
        cls = PermissionDeniedError
    elif status == 429:
        cls = RateLimitError
    elif status == 502 and code == "target_unreached":
        cls = TargetUnreachedError
    elif status >= 500:
        cls = ServerError
    else:
        cls = APIError
    return cls(
        message, status=status, code=code, request_id=request_id, retry_after_ms=retry_after_ms
    )
