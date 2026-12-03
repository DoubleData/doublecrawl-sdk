"""Billing API answers. Credits are integers; timestamps are timezone-aware datetimes."""

# Optional[...] rather than `X | None`: pydantic evaluates these annotations at runtime on 3.9.
import datetime as dt
from typing import Generic, Optional, TypeVar

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel


class _Model(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, frozen=True)


class Lot(_Model):
    """A batch of credits granted together; spent oldest-expiring first.

    Attributes:
        source: Where the credits came from, such as `signup`, a bonus or a top-up.
        amount: Credits granted.
        remaining: Credits not yet spent.
        expires_at: When the unspent credits expire; None when they never do.
    """

    id: str
    source: str
    amount: int
    remaining: int
    expires_at: Optional[AwareDatetime]
    created_at: AwareDatetime


class Balance(_Model):
    """The account's credits: `total` across every unexpired lot."""

    total: int
    lots: list[Lot]


class UsageItem(_Model):
    """Usage of one key or agent (and, by day, one UTC day).

    Attributes:
        key_id: The key's id, for usage by a key; else None.
        agent_id: The agent's id, for usage by an agent; else None.
        day: The UTC day, when usage is split by day; else None.
    """

    key_id: Optional[str]
    agent_id: Optional[str]
    name: str
    day: Optional[dt.date] = None
    requests: int
    credits: int


class UsageTotals(_Model):
    """Usage summed over every item."""

    requests: int
    credits: int


class Usage(_Model):
    """Usage from `from_date` (inclusive) to `to_date` (exclusive), grouped `by` `key` or `day`."""

    from_date: dt.date = Field(alias="from")
    to_date: dt.date = Field(alias="to")
    by: str
    items: list[UsageItem]
    totals: UsageTotals


class Invoice(_Model):
    """An invoice; `number`, `description` and the URLs are None for one not yet issued.

    Attributes:
        amount_cents: The amount in hundredths of the invoice currency's unit.
        status: `paid`, `partially_refunded`, `refunded`, `open`, `void` or `uncollectible`.
        pdf_url: Where to download the invoice as PDF.
        hosted_url: Where to view the invoice online.
    """

    id: str
    date: AwareDatetime
    number: Optional[str]
    description: Optional[str]
    amount_cents: int
    status: str
    pdf_url: Optional[str]
    hosted_url: Optional[str]


class InvoicePage(_Model):
    """One page of invoices, newest first; pass `next_cursor` to `invoices()` for the next."""

    items: list[Invoice]
    next_cursor: Optional[str]


class Key(_Model):
    """A fetch API key; the key itself is never returned.

    Attributes:
        owner: Who created the key.
        status: `active`, `expired` or `revoked`.
        last_used_at: When the key last made a request; None when never.
    """

    id: str
    name: str
    owner: str
    status: str
    created_at: AwareDatetime
    last_used_at: Optional[AwareDatetime]


class Agent(_Model):
    """A coding agent connected to the account.

    Attributes:
        client: The kind of agent, such as `claude-code` or `codex`.
        owner: Who connected the agent, when known.
        status: `active` or `revoked`.
        last_used_at: When the agent last made a request; None when never.
    """

    id: str
    name: str
    client: str
    owner: Optional[str]
    status: str
    created_at: AwareDatetime
    last_used_at: Optional[AwareDatetime]


T = TypeVar("T")


class Items(BaseModel, Generic[T]):
    """An answer that is a list under `items`."""

    items: list[T]
