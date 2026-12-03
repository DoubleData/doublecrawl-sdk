"""The Billing API namespace, `client.billing`, and the parsing it shares across both clients."""

from __future__ import annotations

import datetime as dt
import json
from typing import TYPE_CHECKING, Optional, TypeVar

import httpx
import pydantic

from ._errors import APIConnectionError, api_error
from ._models import Agent, Balance, InvoicePage, Items, Key, Usage
from ._wire import parse_int, seconds_to_ms

if TYPE_CHECKING:
    from ._client import AsyncDoubleCrawl, DoubleCrawl

M = TypeVar("M", bound=pydantic.BaseModel)


def usage_params(
    from_date: Optional[dt.date], to_date: Optional[dt.date], by_day: bool
) -> dict[str, str]:
    """The `/usage` query: only what was asked for, days as UTC YYYY-MM-DD."""
    params = {}
    if from_date is not None:
        params["from"] = _day(from_date)
    if to_date is not None:
        params["to"] = _day(to_date)
    if by_day:
        params["by"] = "day"
    return params


def _day(day: dt.date) -> str:
    if isinstance(day, dt.datetime) and day.tzinfo is not None:
        day = day.astimezone(dt.timezone.utc)
    return f"{day:%Y-%m-%d}"


def retry_wait(status: int, headers: httpx.Headers, attempt: int) -> Optional[float]:
    """Seconds to wait before retrying attempt `attempt` (from 0), or None when not retried.

    An HTTP-date `Retry-After` is not read; it falls back to the 1 s, 2 s, ... backoff."""
    if status not in (429, 503):
        return None
    seconds = parse_int(headers.get("Retry-After"))
    return float(seconds) if seconds is not None else float(2**attempt)


def parse_billing(model: type[M], status: int, headers: httpx.Headers, body: bytes) -> M:
    """Turns a Billing answer into `model`, or raises the error its problem stands for."""
    try:
        data = json.loads(body)
    except ValueError:
        data = None
    if 200 <= status < 300:
        try:
            return model.model_validate(data)
        except pydantic.ValidationError as exc:
            raise APIConnectionError(
                f"Billing answered {status} with a body this SDK cannot read; upgrade doublecrawl",
                status,
            ) from exc
    problem = data if isinstance(data, dict) else {}
    code = problem.get("code")
    code = code if isinstance(code, str) else "unknown"
    title, detail = problem.get("title"), problem.get("detail")
    if isinstance(title, str) and title:
        message = title
    else:
        message = code if code != "unknown" else httpx.codes.get_reason_phrase(status) or code
    if isinstance(detail, str) and detail:
        message += f": {detail}"
    retry_after_ms = seconds_to_ms(parse_int(headers.get("Retry-After")))
    raise api_error(status, code, message, None, retry_after_ms)


class Billing:
    """The account's balance, usage, invoices, keys and agents (`client.billing`).

    Each call may take the client's `billing_timeout` (default 30 s) in all. Every method raises
    `ConfigurationError` when no billing key is set, `APIError` when the Billing API refuses,
    and `APIConnectionError` when it cannot be reached. 429 and 503 are retried up to the
    client's `max_retries`, after the `Retry-After` the API gives (at most 30 s each).
    """

    def __init__(self, client: DoubleCrawl) -> None:
        self._client = client

    def balance(self) -> Balance:
        """The account's credits and the lots they come from."""
        return self._client._billing_get(Balance, "balance", {})

    def usage(
        self,
        *,
        from_date: Optional[dt.date] = None,
        to_date: Optional[dt.date] = None,
        by_day: bool = False,
    ) -> Usage:
        """Requests and credits per key and agent from `from_date` (inclusive, default `to_date`
        minus 30 days) to `to_date` (exclusive, default tomorrow), UTC days: by default the last
        30 days, today included. Split per day when `by_day`."""
        params = usage_params(from_date, to_date, by_day)
        return self._client._billing_get(Usage, "usage", params)

    def invoices(self, cursor: Optional[str] = None) -> InvoicePage:
        """A page of invoices, newest first; `cursor` is a previous page's `next_cursor`."""
        params = {} if cursor is None else {"cursor": cursor}
        return self._client._billing_get(InvoicePage, "invoices", params)

    def keys(self) -> list[Key]:
        """The account's fetch API keys."""
        return self._client._billing_get(Items[Key], "keys", {}).items

    def agents(self) -> list[Agent]:
        """The coding agents connected to the account."""
        return self._client._billing_get(Items[Agent], "agents", {}).items


class AsyncBilling:
    """The async `client.billing`; the same methods as `Billing`."""

    def __init__(self, client: AsyncDoubleCrawl) -> None:
        self._client = client

    async def balance(self) -> Balance:
        """See `Billing.balance`."""
        return await self._client._billing_get(Balance, "balance", {})

    async def usage(
        self,
        *,
        from_date: Optional[dt.date] = None,
        to_date: Optional[dt.date] = None,
        by_day: bool = False,
    ) -> Usage:
        """See `Billing.usage`."""
        params = usage_params(from_date, to_date, by_day)
        return await self._client._billing_get(Usage, "usage", params)

    async def invoices(self, cursor: Optional[str] = None) -> InvoicePage:
        """See `Billing.invoices`."""
        params = {} if cursor is None else {"cursor": cursor}
        return await self._client._billing_get(InvoicePage, "invoices", params)

    async def keys(self) -> list[Key]:
        """See `Billing.keys`."""
        return (await self._client._billing_get(Items[Key], "keys", {})).items

    async def agents(self) -> list[Agent]:
        """See `Billing.agents`."""
        return (await self._client._billing_get(Items[Agent], "agents", {})).items
