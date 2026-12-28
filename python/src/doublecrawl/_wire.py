"""Request building, answer parsing and the retry decision for `POST /request`, shared by both
clients."""

from __future__ import annotations

import base64
import json
import math
import re
import secrets
import ssl
import zlib
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass
from typing import Any, Union
from urllib.parse import urlsplit

import httpx

from ._errors import (
    APIConnectionError,
    APIError,
    APITimeoutError,
    APIUnavailableError,
    ConfigurationError,
    DoubleCrawlError,
    TargetUnreachedError,
    ValidationError,
    api_error,
)
from ._page import Page
from ._version import __version__

Answer = tuple[int, httpx.Headers, bytes]
HeadersArg = Union[Mapping[str, Union[str, Sequence[str]]], Sequence[tuple[str, str]]]

USER_AGENT = f"doublecrawl-sdk-python/{__version__}"
FETCH_TIMEOUT_FLOOR = 90.0
TIMEOUT_TOO_SHORT = (
    f"timeout must be at least {FETCH_TIMEOUT_FLOOR:g} s: the service spends up to 85 s per request"
)

_MAX_DECODED_BYTES = 16 << 20
_TOKEN = re.compile(r"[!#$%&'*+.^_`|~0-9A-Za-z-]+")
_ID = re.compile(r"[A-Za-z0-9._-]{1,128}")
_COUNTRY = re.compile(r"[A-Za-z]{2}")
_SPACE_OR_CONTROL = re.compile(r"[\x00-\x20\x7f]")
CONTROL = re.compile(r"[\x00-\x1f\x7f]")
_DIGITS = re.compile(r"[0-9]+")
_INT64_MAX = 2**63 - 1
_PORT = re.compile(r"[0-9]{1,5}")
_URL_RULE = "must be an absolute http(s) URL with a host, without spaces or control characters"


@dataclass(frozen=True)
class Request:
    method: str
    url: str
    headers: dict[str, str]
    content: bytes
    timeout: float


def build_request(
    base_url: str,
    api_key: str,
    url: str,
    *,
    method: str,
    headers: HeadersArg | None,
    body: bytes | str | None,
    country: str | None,
    session_id: str | None,
    redirect: str | None,
    format: str | None,
    content: str | None,
    request_id: str | None,
    timeout: float,
) -> Request:
    """Validates a fetch's arguments and builds the service request; raises `ValidationError`."""
    _check_url(url)
    _check_id("session_id", session_id)
    _check_id("request_id", request_id)
    if country is not None and not _COUNTRY.fullmatch(country):
        raise ValidationError(f"country must be two letters, got {country!r}")
    if redirect not in (None, "follow", "manual"):
        raise ValidationError(f"redirect must be 'follow' or 'manual', got {redirect!r}")
    if format not in (None, "raw", "markdown"):
        raise ValidationError(f"format must be 'raw' or 'markdown', got {format!r}")
    if content not in (None, "full", "main"):
        raise ValidationError(f"content must be 'full' or 'main', got {content!r}")
    if content == "main" and format != "markdown":
        raise ValidationError("content 'main' needs format 'markdown'")
    if not _is_number(timeout) or timeout < FETCH_TIMEOUT_FLOOR:
        raise ValidationError(TIMEOUT_TOO_SHORT)

    grouped = _headers(headers)
    payload: dict[str, Any] = {"url": url, "method": (method or "GET").upper(), "headers": grouped}
    if grouped:
        # The order the caller gave its headers in, kept by the service for application headers.
        # The service accepts at most 64 names in headerOrder and places unlisted ones after.
        payload["headerOrder"] = list(grouped)[:64]
    if body is not None:
        raw = body.encode() if isinstance(body, str) else body
        payload["body"] = base64.b64encode(raw).decode("ascii")
    if country is not None:
        payload["country"] = country.lower()
    if redirect == "manual":
        payload["redirect"] = "manual"
    if format is not None:
        payload["format"] = format
    if content is not None:
        payload["content"] = content

    sent = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
        "User-Agent": USER_AGENT,
        "X-DD-Request-Id": request_id or secrets.token_hex(16),
    }
    if session_id is not None:
        sent["X-DD-Session-Id"] = session_id
    data = json.dumps(payload, separators=(",", ":")).encode()
    return Request(payload["method"], f"{base_url.rstrip('/')}/request", sent, data, timeout)


def parse_answer(status: int, headers: httpx.Headers, body: bytes) -> Page:
    """Turns the service's answer into a `Page`, or raises the error it stands for."""
    answered_by = headers.get("X-DD-Answered-By")
    if answered_by == "target":
        return _page(status, headers, body)
    if answered_by == "double-router":
        raise _service_error(status, headers, body)
    origin = "no X-DD-Answered-By" if answered_by is None else f"X-DD-Answered-By: {answered_by}"
    raise APIConnectionError(
        f"answer with status {status} did not come from DoubleCrawl ({origin})", status
    )


def settle(
    method: str, answer: Answer | httpx.TransportError | APIUnavailableError, timeout: float
) -> tuple[Page | DoubleCrawlError, bool]:
    """Turns one attempt into its page or error, and says whether to retry it at once.

    `method` is the target's: what is not known to be unanswered is retried only for GET and
    HEAD. A rejected certificate is never retried. No usable API server is retried as its last
    node's error would be, and as a refused connection when no node was tried. Whether time
    remains for a retry is the caller's to judge.
    """
    safe = method in ("GET", "HEAD")
    if isinstance(answer, APIUnavailableError):
        cause = answer.__cause__
        if isinstance(cause, httpx.TransportError):
            return answer, settle(method, cause, timeout)[1]
        return answer, True
    if isinstance(answer, httpx.TransportError):
        error = transport_error(answer, timeout)
        if isinstance(answer, httpx.ConnectError):
            return error, not _certificate_rejected(answer)
        if isinstance(answer, httpx.ConnectTimeout):
            return error, safe
        return error, safe and isinstance(answer, (httpx.NetworkError, httpx.RemoteProtocolError))
    status, headers, body = answer
    try:
        return parse_answer(status, headers, body), False
    except APIError as err:
        if headers.get("X-DD-Session-State") == "rotated":
            # The session's identity was replaced: sending again would act under a new one.
            return err, False
        if isinstance(err, TargetUnreachedError):
            # Only the service's own "0" means another route has room now; Retry-After: 0 does not.
            return err, parse_int(headers.get("X-DD-Retry-After-Ms")) == 0
        # Any 500 of the service is an internal error, whatever its code.
        return err, safe and status == 500
    except APIConnectionError as err:
        return err, safe and status >= 500
    except DoubleCrawlError as err:
        return err, False


def _certificate_rejected(exc: BaseException) -> bool:
    """Whether the TLS certificate was rejected: a setup error, not a passing one."""
    seen: BaseException | None = exc
    while seen is not None:
        if isinstance(seen, ssl.SSLCertVerificationError):
            return True
        seen = seen.__cause__ or seen.__context__
    return False


def transport_error(exc: httpx.TransportError, timeout: float) -> APIConnectionError:
    """The SDK error for a failure to get an answer within `timeout` seconds. Not connecting in
    time is a connection error: the connect has its own limit, shorter than the call's."""
    error = (
        APITimeoutError(f"no answer from the service within {timeout:g} s")
        if isinstance(exc, httpx.TimeoutException) and not isinstance(exc, httpx.ConnectTimeout)
        else APIConnectionError(f"could not reach the service: {exc}")
    )
    error.__cause__ = exc
    return error


def check_base_url(name: str, url: str) -> None:
    """Raises `ConfigurationError` unless `url` is an absolute http(s) URL with a host and no
    query or fragment."""
    if not _is_http_url(url):
        raise ConfigurationError(f"{name} {_URL_RULE}, got {url!r}")
    if "?" in url or "#" in url:
        raise ConfigurationError(f"{name} must not have a query or fragment, got {url!r}")


def _is_number(value: object) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def check_client_options(timeout: float, billing_timeout: float, max_retries: int) -> None:
    """Raises `ConfigurationError` for a client option no call could work with."""
    if not _is_number(timeout) or timeout < FETCH_TIMEOUT_FLOOR:
        raise ConfigurationError(TIMEOUT_TOO_SHORT)
    if not _is_number(billing_timeout) or billing_timeout <= 0:
        raise ConfigurationError(f"billing_timeout must be positive, got {billing_timeout!r}")
    if not isinstance(max_retries, int) or isinstance(max_retries, bool) or max_retries < 0:
        raise ConfigurationError(f"max_retries must be an int of 0 or more, got {max_retries!r}")


def _check_url(url: str) -> None:
    if not _is_http_url(url):
        raise ValidationError(f"url {_URL_RULE}, got {url!r}")


def _is_http_url(url: object) -> bool:
    """Whether `url` has an http(s) scheme and a host, and no spaces or control characters.
    Nothing else is checked: the path, query and fragment are the caller's, so a stray `%` or
    non-ASCII text passes as given."""
    if not isinstance(url, str) or _SPACE_OR_CONTROL.search(url):
        return False
    try:
        parts = urlsplit(url)
        ok = parts.scheme.lower() in ("http", "https") and bool(parts.hostname)
    except ValueError:
        return False
    return ok and _port_ok(parts.netloc)


def _port_ok(netloc: str) -> bool:
    """Whether the port, when given, is 1-65535 in ASCII digits; urlsplit's own reading of it
    differs across Python versions."""
    host_port = netloc.rpartition("@")[2]
    after_host = host_port.rpartition("]")[2] if host_port.startswith("[") else host_port
    port = after_host.rpartition(":")[2] if ":" in after_host else ""
    return not port or (_PORT.fullmatch(port) is not None and 1 <= int(port) <= 65535)


def _check_id(name: str, value: str | None) -> None:
    if value is not None and not _ID.fullmatch(value):
        raise ValidationError(f"{name} must be 1-128 characters of A-Z a-z 0-9 . _ -")


def _headers(headers: HeadersArg | None) -> dict[str, list[str]]:
    pairs: Iterable[tuple[str, str | Sequence[str]]]
    if isinstance(headers, httpx.Headers):
        # .raw rather than .items(), which joins repeated values, or .multi_items(), which
        # lower-cases names.
        pairs = [(k.decode(headers.encoding), v.decode(headers.encoding)) for k, v in headers.raw]
    elif isinstance(headers, Mapping):
        pairs = headers.items()
    else:
        pairs = headers or ()
    grouped: dict[str, list[str]] = {}
    for name, value in pairs:
        if not isinstance(name, str) or not _TOKEN.fullmatch(name):
            raise ValidationError(f"invalid header name {name!r}")
        values = [value] if isinstance(value, str) else value
        if not isinstance(values, (list, tuple)) or not all(isinstance(v, str) for v in values):
            raise ValidationError(f"header {name!r} value must be a str or a list of str")
        grouped.setdefault(name, []).extend(values)
    return grouped


def _page(status: int, headers: httpx.Headers, body: bytes) -> Page:
    decoded = _decode(body, _encoding(headers))
    if decoded is not None:
        body = decoded
        headers = _without_encoding(headers)
    return Page(
        status=status,
        headers=headers,
        body=body,
        outcome=headers.get("X-DD-Target-Outcome", ""),
        request_id=headers.get("X-DD-Request-Id"),
        final_url=headers.get("X-DD-Final-Url"),
        redirects=parse_int(headers.get("X-DD-Redirects")),
        session_id=headers.get("X-DD-Session-Id"),
        session_state=headers.get("X-DD-Session-State"),
        retry_after_ms=parse_int(headers.get("X-DD-Retry-After-Ms")),
        format=headers.get("X-DD-Format"),
        format_reason=headers.get("X-DD-Format-Reason"),
    )


def pre_read(response: httpx.Response) -> Answer:
    """The answer of a response httpx read before the SDK could (a test's `MockTransport`, say):
    its body is already decoded, so a gzip or deflate `Content-Encoding` no longer applies."""
    headers = response.headers
    if _encoding(headers) in ("gzip", "deflate"):
        headers = _without_encoding(headers)
    return response.status_code, headers, response.content


def _encoding(headers: httpx.Headers) -> str:
    encoding: str = headers.get("Content-Encoding", "")
    return encoding.strip().lower()


def _without_encoding(headers: httpx.Headers) -> httpx.Headers:
    dropped = (b"content-encoding", b"content-length")
    return httpx.Headers([(k, v) for k, v in headers.raw if k.lower() not in dropped])


def _decode(body: bytes, encoding: str) -> bytes | None:
    """Decodes a gzip or deflate (zlib or raw) body; None when it is not one, fails to decode,
    has bytes after its end or would decode to more than 16 MiB."""
    wbits = {"gzip": [16 + zlib.MAX_WBITS], "deflate": [zlib.MAX_WBITS, -zlib.MAX_WBITS]}
    for bits in wbits.get(encoding, []):
        decoder = zlib.decompressobj(bits)
        try:
            decoded = decoder.decompress(body, _MAX_DECODED_BYTES + 1)
        except zlib.error:
            continue
        if decoder.eof and not decoder.unused_data and len(decoded) <= _MAX_DECODED_BYTES:
            return decoded
    return None


def _service_error(status: int, headers: httpx.Headers, body: bytes) -> APIError:
    try:
        data = json.loads(body)
    except ValueError:
        data = None
    if not isinstance(data, dict):
        data = {}
    code = data.get("code")
    if not isinstance(code, str) or not code:
        code = "unknown"
    error = data.get("error")
    body_id = data.get("requestId")
    retry_after_ms = parse_int(headers.get("X-DD-Retry-After-Ms"))
    if retry_after_ms is None:
        retry_after_ms = seconds_to_ms(parse_int(headers.get("Retry-After")))
    return api_error(
        status,
        code,
        error if isinstance(error, str) and error else code,
        headers.get("X-DD-Request-Id") or (body_id if isinstance(body_id, str) else None),
        retry_after_ms,
    )


def parse_int(value: str | None) -> int | None:
    """The header value as a non-negative 64-bit int, or None when absent or anything else."""
    if value is None or not _DIGITS.fullmatch(value.strip()):
        return None
    number = int(value)
    return number if number <= _INT64_MAX else None


def seconds_to_ms(seconds: int | None) -> int | None:
    """`Retry-After` seconds in ms, or None when absent or past a 64-bit int."""
    return None if seconds is None or seconds > _INT64_MAX // 1000 else seconds * 1000
