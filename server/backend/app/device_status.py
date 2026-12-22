"""Short-lived, opt-in status for the current phone sharing session."""

from dataclasses import dataclass
from typing import Literal
from uuid import UUID

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .db import now
from .security import Proof

Mode = Literal["AUTO", "WIFI", "MOBILE"]
TTL = 25


class Diagnostics(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    model: str = Field(max_length=100)
    android: str = Field(max_length=40)
    version: str = Field(max_length=100)
    battery: int | None = Field(ge=0, le=100)
    charging: bool | None
    free_bytes: int = Field(ge=0)
    memory_bytes: int = Field(ge=0)
    wifi: bool
    mobile: bool
    request_ms: int | None = Field(ge=0, le=120000)


class Report(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    mode: Mode
    grant: UUID | None
    info: Diagnostics | None
    waiting: bool
    transport: Literal["WIFI", "MOBILE"] | None


class SignedReport(Proof):
    payload: str = Field(max_length=2048)

    def read(self):
        owner = self.verify("status", self.payload)
        try:
            return owner, Report.model_validate_json(self.payload)
        except ValidationError:
            raise HTTPException(422, "设备状态格式错误") from None


class RequestMode(BaseModel):
    mode: Mode
    grant: UUID | None = None


@dataclass
class LiveStatus:
    report: Report
    at: int
    requested: Mode | None = None
    expires: int = 0

    def command(self):
        return self.requested if self.expires > now() else None

    def view(self):
        return dict(**self.report.model_dump(), at=self.at, requested=self.command())


# Like the nonce store this is local to the single API worker. A restart drops
# queued changes. Only the phone can establish a new permission grant.
_live: dict[str, LiveStatus] = {}


def forget(owner):
    _live.pop(owner, None)


def current(owner):
    status = _live.get(owner)
    if status and status.at + TTL > now():
        return status
    forget(owner)
    return None


def expire():
    for owner in list(_live):
        current(owner)


def receive(owner, report, desired: Mode | None = None):
    expire()
    status = LiveStatus(report, now())
    if desired and desired != report.mode:
        status.requested = desired
        status.expires = now() + TTL
    _live[owner] = status
    return {"requested": status.command()}
