from doublecrawl import PermissionDeniedError, RateLimitError, TargetBlockedError
from doublecrawl._errors import api_error


def test_target_blocked_is_a_permission_denied() -> None:
    e = api_error(403, "target_blocked", "target domain is on the restricted list", "r1", None)
    assert type(e) is TargetBlockedError
    assert isinstance(e, PermissionDeniedError)


def test_other_403_stays_plain() -> None:
    e = api_error(403, "requester_suspended", "suspended", "r1", None)
    assert type(e) is PermissionDeniedError


def test_target_rate_limited_is_a_rate_limit() -> None:
    e = api_error(429, "target_rate_limited", "rate limited", "r1", 1000)
    assert type(e) is RateLimitError
