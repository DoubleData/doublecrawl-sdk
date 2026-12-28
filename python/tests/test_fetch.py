from __future__ import annotations

import asyncio
import gzip
import pickle
import zlib
from collections.abc import AsyncIterator
from typing import Any

import httpx
import pytest

import doublecrawl
from doublecrawl import (
    AbsentError,
    APIConnectionError,
    AsyncDoubleCrawl,
    AuthenticationError,
    ConfigurationError,
    DoubleCrawl,
    RefusedError,
    ValidationError,
)
from doublecrawl._wire import parse_int

from .conftest import KEY, Call, Fetch, Recorder, answer, closed_port_url, router, target


@pytest.mark.parametrize(
    ("name", "kwargs"),
    [
        ("url", {"url": "ftp://example.com/"}),
        ("url", {"url": "/relative"}),
        ("url", {"url": "https:///no-host"}),
        ("url", {"url": "https://:80/"}),
        ("url", {"url": "https://example.com/a b"}),
        ("url", {"url": "https://example.com/\ta"}),
        ("url", {"url": "https://exa\x00mple.com/"}),
        ("url", {"url": "https://example.com/\x7f"}),
        ("url", {"url": "https://e.com:abc/"}),
        ("url", {"url": "https://e.com:0/"}),
        ("url", {"url": "https://e.com:70000/"}),
        ("url", {"url": "https://e.com:+1/"}),
        ("url", {"url": "https://[::1]:99999/"}),
        ("header_name", {"headers": {"Bad Header": "x"}}),
        ("header_value", {"headers": {"X-B": b"ab"}}),
        ("header_value", {"headers": {"X-N": 1}}),
        ("header_value", {"headers": {"X-L": ["a", 2]}}),
        ("session_id", {"session_id": "has spaces"}),
        ("session_id", {"session_id": "x" * 129}),
        ("request_id", {"request_id": "has spaces"}),
        ("request_id", {"request_id": ""}),
        ("country", {"country": "DEU"}),
        ("redirect", {"redirect": "error"}),
        ("format", {"format": "pdf"}),
        ("content", {"format": "markdown", "content": "some"}),
        ("content", {"content": "main"}),
        ("content", {"format": "raw", "content": "main"}),
        ("timeout", {"timeout": 10}),
        ("timeout", {"timeout": 89.999}),
        ("timeout", {"timeout": "95"}),
        ("timeout", {"timeout": float("nan")}),
        ("timeout", {"timeout": float("inf")}),
    ],
)
def test_validation_rejects(name: str, kwargs: dict[str, Any], fetch: Fetch) -> None:
    recorder = Recorder()
    with pytest.raises(ValidationError) as err:
        fetch(recorder, **{"url": "https://example.com/", **kwargs})
    assert recorder.requests == []
    if name == "timeout":
        assert "85 s" in str(err.value)


@pytest.mark.parametrize(
    "options",
    [
        {"timeout": 20},
        {"timeout": 89.999},
        {"timeout": "95"},
        {"timeout": float("nan")},
        {"timeout": float("inf")},
        {"billing_timeout": 0},
        {"billing_timeout": float("nan")},
        {"billing_timeout": float("inf")},
        {"billing_timeout": None},
        {"max_retries": -1},
        {"max_retries": 1.5},
        {"max_retries": True},
    ],
)
def test_client_options_validated(options: dict[str, Any]) -> None:
    for cls in (DoubleCrawl, AsyncDoubleCrawl):
        with pytest.raises(ConfigurationError) as err:
            cls(**options)
        assert next(iter(options)) in str(err.value)


@pytest.mark.parametrize(
    "where", [{"options": {"timeout": 90}}, {"timeout": 90}], ids=["client", "call"]
)
def test_timeout_of_exactly_90_accepted(where: dict[str, Any], fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, **where)
    assert len(recorder.requests) == 1


@pytest.mark.parametrize(
    "url",
    [
        "https://example.com/żółw",
        "HTTPS://bücher.example/a?q=ä#x",
        "http://例え.jp/",
        "https://example.com/%zz",
        "https://example.com/50%-off#a%",
        "https://e.com:65535/",
        "https://user:pw@e.com:8080/",
        "http://[::1]:80/",
        "https://e.com:/",
    ],
)
def test_url_sent_as_given(url: str, fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, url)
    assert recorder.body["url"] == url


def test_request_body_shape(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(
        recorder,
        "https://example.com/a",
        method="post",
        headers={"Accept": "text/html"},
        body="zażółć",
        country="DE",
        redirect="manual",
        session_id="s-1",
        request_id="r-1",
    )
    got = recorder.requests[0]
    assert got.method == "POST"
    assert str(got.url) == "https://api.doublecrawl.com/request"
    assert got.headers["Content-Type"] == "application/json"
    assert got.headers["X-DD-Request-Id"] == "r-1"
    assert got.headers["X-DD-Session-Id"] == "s-1"
    assert got.content == (
        b'{"url":"https://example.com/a","method":"POST","headers":{"Accept":["text/html"]},'
        b'"headerOrder":["Accept"],'
        b'"body":"emHFvMOzxYLEhw==","country":"de","redirect":"manual"}'
    )

    fetch(recorder, "https://example.com/c", format="markdown", content="main")
    assert recorder.requests[-1].content == (
        b'{"url":"https://example.com/c","method":"GET","headers":{},'
        b'"format":"markdown","content":"main"}'
    )

    fetch(recorder, "https://example.com/b", redirect="follow")
    got = recorder.requests[-1]
    assert got.content == b'{"url":"https://example.com/b","method":"GET","headers":{}}'
    assert "X-DD-Session-Id" not in got.headers
    assert len(got.headers["X-DD-Request-Id"]) == 32
    int(got.headers["X-DD-Request-Id"], 16)


def test_bytes_body_base64(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, method="PUT", body=b"\x00\xff")
    assert recorder.body["body"] == "AP8="


def test_text_replaces_invalid_utf8(fetch: Fetch) -> None:
    page = fetch(Recorder(target("café".encode("latin-1"))))
    assert page.text() == "caf�"


def test_binary_body_bytes_exact(fetch: Fetch) -> None:
    png = bytes(range(256)) + b"\x89PNG\r\n\x1a\n"
    page = fetch(Recorder(target(png, [("Content-Type", "image/png")])))
    assert page.body == png


def test_multi_value_headers_sent_in_order(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, headers={"Accept": ["text/html", "application/json"], "Cookie": ["a=1", "b=2"]})
    assert recorder.body["headers"] == {
        "Accept": ["text/html", "application/json"],
        "Cookie": ["a=1", "b=2"],
    }
    fetch(recorder, headers=[("Accept", "text/html"), ("X-A", "1"), ("Accept", "*/*")])
    assert recorder.body["headers"] == {"Accept": ["text/html", "*/*"], "X-A": ["1"]}


def test_header_order_sent_as_given(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(
        recorder, headers=[("X-Zeta", "z"), ("Cookie", "a=1"), ("Accept", "a"), ("Cookie", "b=2")]
    )
    assert recorder.body["headerOrder"] == ["X-Zeta", "Cookie", "Accept"]

    fetch(recorder, headers={"X-Zeta": "z", "Cookie": ["a=1", "b=2"], "Accept": "a"})
    assert recorder.body["headerOrder"] == ["X-Zeta", "Cookie", "Accept"]

    fetch(recorder, headers=httpx.Headers([("X-Zeta", "z"), ("Cookie", "a=1"), ("Accept", "a")]))
    assert recorder.body["headerOrder"] == ["X-Zeta", "Cookie", "Accept"]


def test_empty_method_sends_get(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, method="")
    assert recorder.body["method"] == "GET"


def test_header_order_capped_at_64(fetch: Fetch) -> None:
    recorder = Recorder()
    names = [f"X-H{i}" for i in range(70)]
    fetch(recorder, headers=[(n, "v") for n in names])
    assert recorder.body["headerOrder"] == names[:64]
    assert list(recorder.body["headers"]) == names


def test_no_header_order_without_headers(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder)
    assert "headerOrder" not in recorder.body
    fetch(recorder, headers={})
    assert "headerOrder" not in recorder.body


def test_no_accept_encoding_by_default(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder)
    assert recorder.requests[0].headers["Accept-Encoding"] == "identity"
    assert recorder.body["headers"] == {}

    fetch(recorder, headers={"Accept-Encoding": "br"})
    assert recorder.body["headers"] == {"Accept-Encoding": ["br"]}


def test_gzip_decoded_and_headers_cleaned(fetch: Fetch) -> None:
    packed = gzip.compress(b"hello")
    page = fetch(
        Recorder(
            target(
                packed,
                [
                    ("Content-Encoding", "gzip"),
                    ("Content-Length", str(len(packed))),
                    ("Content-Type", "text/plain"),
                ],
            )
        )
    )
    assert page.body == b"hello"
    assert "Content-Encoding" not in page.headers
    assert "Content-Length" not in page.headers
    assert page.headers["content-type"] == "text/plain"


def test_body_decoding_past_16_mib_kept_as_sent(fetch: Fetch) -> None:
    packed = gzip.compress(bytes((16 << 20) + 1))
    page = fetch(Recorder(target(packed, [("Content-Encoding", "gzip")])))
    assert page.body == packed
    assert page.headers["content-encoding"] == "gzip"


def test_multi_member_gzip_kept_as_sent(fetch: Fetch) -> None:
    packed = gzip.compress(b"a") + gzip.compress(b"b")
    page = fetch(Recorder(target(packed, [("Content-Encoding", "gzip")])))
    assert page.body == packed
    assert page.headers["content-encoding"] == "gzip"


def test_raw_deflate_decoded(fetch: Fetch) -> None:
    packer = zlib.compressobj(wbits=-zlib.MAX_WBITS)
    packed = packer.compress(b"hello") + packer.flush()
    page = fetch(Recorder(target(packed, [("Content-Encoding", "deflate")])))
    assert page.body == b"hello"
    assert "Content-Encoding" not in page.headers


def test_httpx_headers_keep_repeats_and_case(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, headers=httpx.Headers([("Accept", "text/html"), ("Accept", "*/*")]))
    assert recorder.body["headers"] == {"Accept": ["text/html", "*/*"]}


def test_plain_mock_transport_response(call: Call) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("/keys"):
            return httpx.Response(200, json={"items": []})
        return httpx.Response(200, headers={"X-DD-Answered-By": "target"}, content=b"x")

    assert call(handler, lambda c: c.fetch("https://example.com/")).body == b"x"
    assert call(handler, lambda c: c.billing.keys()) == []


def test_plain_mock_transport_gzip_response(call: Call) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        headers = {"X-DD-Answered-By": "target", "Content-Encoding": "gzip", "X-A": "1"}
        return httpx.Response(200, headers=headers, content=gzip.compress(b"hello"))

    page = call(handler, lambda c: c.fetch("https://example.com/"))
    assert page.body == b"hello"
    assert "Content-Encoding" not in page.headers
    assert "Content-Length" not in page.headers
    assert page.headers["X-A"] == "1"


def test_close_leaves_callers_http_client_open() -> None:
    with httpx.Client() as http:
        DoubleCrawl(http_client=http).close()
        assert not http.is_closed
    owned = DoubleCrawl()
    owned.close()
    assert owned._http.is_closed

    async def run() -> None:
        async with httpx.AsyncClient() as http:
            await AsyncDoubleCrawl(http_client=http).aclose()
            assert not http.is_closed
        owned = AsyncDoubleCrawl()
        await owned.aclose()
        assert owned._http.is_closed

    asyncio.run(run())


def test_cancelled_async_fetch_closes_response() -> None:
    closed: list[bool] = []

    class Stalling(httpx.AsyncByteStream):
        async def __aiter__(self) -> AsyncIterator[bytes]:
            await asyncio.sleep(10)
            yield b""

        async def aclose(self) -> None:
            closed.append(True)

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, headers={"X-DD-Answered-By": "target"}, stream=Stalling())

    async def run() -> None:
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http:
            client = AsyncDoubleCrawl(api_key=KEY, http_client=http)
            task = asyncio.ensure_future(client.fetch("https://example.com/"))
            await asyncio.sleep(0.05)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
            assert closed == [True]

    asyncio.run(run())


def test_page_fields(fetch: Fetch) -> None:
    page = fetch(
        Recorder(
            answer(
                200,
                [
                    ("Set-Cookie", "a=1"),
                    ("Set-Cookie", "b=2"),
                    ("X-DD-Answered-By", "target"),
                    ("X-DD-Target-Outcome", "delivered"),
                    ("X-DD-Request-Id", "r-9"),
                    ("X-DD-Session-Id", "s-9"),
                    ("X-DD-Session-State", "new"),
                    ("Retry-After", "120"),
                ],
                b'{"a": [1]}',
            )
        )
    )
    assert page.status == 200
    assert page.headers.get_list("set-cookie") == ["a=1", "b=2"]
    assert page.json() == {"a": [1]}
    assert (page.request_id, page.session_id, page.session_state) == ("r-9", "s-9", "new")
    assert (page.final_url, page.redirects, page.retry_after_ms) == (None, None, None)
    assert (page.format, page.format_reason) == (None, None)


def test_page_format_fields(fetch: Fetch) -> None:
    headers = [("X-DD-Format", "raw"), ("X-DD-Format-Reason", "not_html")]
    page = fetch(Recorder(target(b"{}", headers)))
    assert (page.format, page.format_reason) == ("raw", "not_html")


def test_raise_for_outcome(fetch: Fetch) -> None:
    page = fetch(Recorder(target(b"ok")))
    assert page.raise_for_outcome() is page

    absent = fetch(Recorder(target(status=404, outcome="absent")))
    with pytest.raises(AbsentError) as err:
        absent.raise_for_outcome()
    assert err.value.page is absent

    for outcome in ("refused", "request_error"):
        refused = fetch(Recorder(target(status=403, outcome=outcome)))
        with pytest.raises(RefusedError) as refusal:
            refused.raise_for_outcome()
        assert refusal.value.page is refused


@pytest.mark.parametrize(
    ("status", "code", "cls"),
    [
        (405, "method_not_allowed", doublecrawl.BadRequestError),
        (408, "request_timeout", doublecrawl.BadRequestError),
        (429, "too_many_requests", doublecrawl.RateLimitError),
        (409, "conflict", doublecrawl.APIError),
        (503, "unavailable", doublecrawl.ServerError),
        (502, "invalid_target_answer", doublecrawl.ServerError),
    ],
)
def test_router_error_mapping(
    status: int, code: str, cls: type[doublecrawl.APIError], fetch: Fetch
) -> None:
    with pytest.raises(cls) as err:
        fetch(Recorder(router(status, code, "it broke")))
    assert type(err.value) is cls
    assert (err.value.status, err.value.code, err.value.message) == (status, code, "it broke")
    assert err.value.request_id == "rid"


@pytest.mark.parametrize("body", [b'{"code": ""}', b"{}", b'{"code": null}'])
def test_router_error_without_code_is_unknown(body: bytes, fetch: Fetch) -> None:
    response = answer(400, [("X-DD-Answered-By", "double-router")], body)
    with pytest.raises(doublecrawl.BadRequestError) as err:
        fetch(Recorder(response))
    assert err.value.code == "unknown"
    assert err.value.message == "unknown"


def test_router_error_not_json(fetch: Fetch) -> None:
    response = answer(
        503, [("X-DD-Answered-By", "double-router"), ("Retry-After", "2")], b"<html>busy</html>"
    )
    with pytest.raises(doublecrawl.ServerError) as err:
        fetch(Recorder(response))
    assert err.value.code == "unknown"
    assert err.value.request_id is None
    assert err.value.retry_after_ms == 2000


def test_missing_answered_by_is_connection_error(fetch: Fetch) -> None:
    with pytest.raises(APIConnectionError) as err:
        fetch(Recorder(answer(503, [], b"bad gateway")))
    assert err.value.status == 503


def test_error_text_has_no_key(fetch: Fetch) -> None:
    with pytest.raises(AuthenticationError) as err:
        fetch(Recorder(router(401, "unauthorized", "missing or unknown bearer token")))
    assert KEY not in str(err.value)
    assert KEY not in repr(err.value)


def test_missing_api_key_configuration_error(fetch: Fetch, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("DOUBLECRAWL_API_KEY", raising=False)
    recorder = Recorder()
    with pytest.raises(ConfigurationError) as err:
        fetch(recorder, options={"api_key": None})
    assert "DOUBLECRAWL_API_KEY" in str(err.value)
    assert recorder.requests == []


@pytest.mark.parametrize("given", [None, ""])
def test_env_api_key_used(given: str | None, fetch: Fetch, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("DOUBLECRAWL_API_KEY", "ddr_from_env")
    recorder = Recorder()
    fetch(recorder, options={"api_key": given})
    assert recorder.requests[0].headers["Authorization"] == "Bearer ddr_from_env"


@pytest.mark.parametrize("value", ["-1", "1.5", "+2", "99999999999999999999"])
def test_bad_retry_after_is_absent(value: str, fetch: Fetch) -> None:
    page = fetch(Recorder(target(headers=[("X-DD-Retry-After-Ms", value)])))
    assert page.retry_after_ms is None
    for name in ("X-DD-Retry-After-Ms", "Retry-After"):
        failed = answer(
            429,
            [("X-DD-Answered-By", "double-router"), (name, value)],
            b'{"code": "rate_limited", "error": "slow down"}',
        )
        with pytest.raises(doublecrawl.RateLimitError) as err:
            fetch(Recorder(failed))
        assert err.value.retry_after_ms is None


def test_retry_after_digits_are_ascii() -> None:
    # httpx decodes a UTF-8 header value, and int() would read Arabic-Indic digits.
    assert parse_int("\u0661") is None
    assert parse_int(" 7 ") == 7


def test_keys_stripped(fetch: Fetch, monkeypatch: pytest.MonkeyPatch) -> None:
    recorder = Recorder()
    fetch(recorder, options={"api_key": "  ddr_padded \n"})
    assert recorder.requests[0].headers["Authorization"] == "Bearer ddr_padded"
    monkeypatch.setenv("DOUBLECRAWL_API_KEY", "\tddr_from_env ")
    fetch(recorder, options={"api_key": "   "})
    assert recorder.requests[1].headers["Authorization"] == "Bearer ddr_from_env"


def test_blank_key_is_missing(fetch: Fetch, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("DOUBLECRAWL_API_KEY", " \t ")
    with pytest.raises(ConfigurationError, match="no API key"):
        fetch(Recorder(), options={"api_key": None})


def test_key_with_control_character(fetch: Fetch) -> None:
    key = "ddr_bad\nkey"
    recorder = Recorder()
    with pytest.raises(ConfigurationError) as err:
        fetch(recorder, options={"api_key": key})
    assert "control character" in str(err.value)
    assert "ddr_bad" not in str(err.value) and "ddr_bad" not in repr(err.value)
    assert recorder.requests == []


def test_user_agent(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder)
    assert recorder.requests[0].headers["User-Agent"] == (
        f"doublecrawl-sdk-python/{doublecrawl.__version__}"
    )


def test_base_url_option(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, options={"base_url": "http://localhost:8080/"})
    assert str(recorder.requests[0].url) == "http://localhost:8080/request"


def test_connection_refused(call: Call) -> None:
    with pytest.raises(APIConnectionError) as err:
        call(
            None,
            lambda client: client.fetch("https://example.com/"),
            {"base_url": closed_port_url(), "max_retries": 0},
        )
    assert KEY not in str(err.value)


@pytest.mark.parametrize(
    "error",
    [
        doublecrawl.ServerError(
            "it broke", status=500, code="internal_error", request_id="r", retry_after_ms=10
        ),
        APIConnectionError("no route", 503),
        doublecrawl.APITimeoutError("too slow"),
    ],
    ids=["api", "connection", "timeout"],
)
def test_errors_survive_pickle(error: Exception) -> None:
    copy = pickle.loads(pickle.dumps(error))
    assert type(copy) is type(error)
    assert vars(copy) == vars(error)
    assert str(copy) == str(error)


def test_outcome_errors_survive_pickle(fetch: Fetch) -> None:
    page = fetch(Recorder(target(b"gone", status=404, outcome="absent")))
    with pytest.raises(AbsentError) as err:
        page.raise_for_outcome()
    copy = pickle.loads(pickle.dumps(err.value))
    assert type(copy) is AbsentError
    assert (copy.page.status, copy.page.body, str(copy)) == (404, b"gone", str(err.value))


def test_page_is_hashable(fetch: Fetch) -> None:
    page = fetch(Recorder(target(b"ok")))
    assert {page: 1}[page] == 1


def test_page_repr_leaves_out_headers_and_body(fetch: Fetch) -> None:
    page = fetch(Recorder(target(b"secret body", [("Set-Cookie", "sid=secret")])))
    assert "secret" not in repr(page)


def test_outcome_error_catches_both(fetch: Fetch) -> None:
    for outcome in ("absent", "refused"):
        page = fetch(Recorder(target(status=404, outcome=outcome)))
        with pytest.raises(doublecrawl.OutcomeError):
            page.raise_for_outcome()


def test_api_error_repr() -> None:
    err = AuthenticationError("bad key", status=401, code="unauthorized", request_id="rid")
    assert repr(err) == (
        "AuthenticationError(status=401, code='unauthorized', message='bad key', request_id='rid', "
        "retry_after_ms=None)"
    )
    assert str(err) == "bad key (status 401, code unauthorized, request id rid)"


def test_unknown_answered_by_named(fetch: Fetch) -> None:
    with pytest.raises(APIConnectionError) as err:
        fetch(Recorder(answer(502, [("X-DD-Answered-By", "proxy")])))
    assert "X-DD-Answered-By: proxy" in str(err.value)
    assert "no X-DD-Answered-By" not in str(err.value)


def test_router_error_without_code_keeps_fields(fetch: Fetch) -> None:
    body = b'{"error": "no code here", "requestId": "body-id"}'
    with pytest.raises(doublecrawl.ServerError) as err:
        fetch(Recorder(answer(500, [("X-DD-Answered-By", "double-router")], body)))
    assert (err.value.code, err.value.message, err.value.request_id) == (
        "unknown",
        "no code here",
        "body-id",
    )


@pytest.mark.parametrize("option", ["base_url", "billing_base_url"])
@pytest.mark.parametrize(
    "url",
    [
        "ftp://example.com",
        "/relative",
        "http://",
        "https://:80/",
        "http://[::1",
        "http://exa\x00mple.com",
        "https://example.com/a b",
        "https://example.com\t",
        "https://e.com:abc/",
        "https://e.com:0/",
        "https://e.com:70000/",
        "https://api.example.com/?region=eu",
        "https://api.example.com/v1#top",
    ],
)
def test_base_url_validated(option: str, url: str) -> None:
    options: dict[str, Any] = {option: url}
    for cls in (DoubleCrawl, AsyncDoubleCrawl):
        with pytest.raises(ConfigurationError) as err:
            cls(**options)
        assert option in str(err.value)


def test_base_url_lenient(fetch: Fetch) -> None:
    recorder = Recorder()
    fetch(recorder, options={"base_url": "https://example.com/50%-off"})
    assert recorder.requests[0].url.host == "example.com"
