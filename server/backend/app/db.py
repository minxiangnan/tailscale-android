import os
import time
from pathlib import Path
from sqlalchemy import create_engine, event, select, ForeignKey, String
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, Session

store = Path(os.getenv("STORE", "/data"))
keys = Path(os.getenv("KEYS", "/run/keys"))
engine = create_engine(
    f"sqlite:///{store}/link.sqlite",
    connect_args={"timeout": 10, "check_same_thread": False},
)


@event.listens_for(engine, "connect")
def configure(connection, _):
    connection.execute("PRAGMA journal_mode=WAL")


class Base(DeclarativeBase):
    pass


def now():
    return int(time.time())


class Settings(Base):
    __tablename__ = "settings"
    id: Mapped[int] = mapped_column(primary_key=True)
    password: Mapped[str]
    totp: Mapped[str]
    subscription: Mapped[str]
    last_counter: Mapped[int] = mapped_column(default=0)


class Invite(Base):
    __tablename__ = "invites"
    id: Mapped[int] = mapped_column(primary_key=True)
    name: Mapped[str]
    digest: Mapped[str] = mapped_column(unique=True)
    expires: Mapped[int]
    state: Mapped[str] = mapped_column(default="pending")
    owner: Mapped[str | None]
    registration: Mapped[str | None]


class Device(Base):
    __tablename__ = "devices"
    id: Mapped[str] = mapped_column(primary_key=True)
    name: Mapped[str]
    node: Mapped[str] = mapped_column(unique=True)
    ip: Mapped[str]
    machine: Mapped[str]
    credential: Mapped[str]
    state: Mapped[str] = mapped_column(default="enabled")
    last_seen: Mapped[int] = mapped_column(default=0)
    shared: Mapped[bool] = mapped_column(default=False)
    network: Mapped[str] = mapped_column(default="")
    today: Mapped[int] = mapped_column(default=0)
    day: Mapped[int] = mapped_column(default=0)
    total: Mapped[int] = mapped_column(default=0)
    epoch: Mapped[str] = mapped_column(default="")
    counter: Mapped[int] = mapped_column(default=0)
    cleaned: Mapped[bool] = mapped_column(default=False)
    network_mode: Mapped[str] = mapped_column(String(8), default="AUTO")

    def active(self):
        return self.state == "enabled" and self.shared and self.last_seen > now() - 30


class DeviceLabel(Base):
    __tablename__ = "device_labels"
    device_id: Mapped[str] = mapped_column(ForeignKey("devices.id"), primary_key=True)
    number: Mapped[str] = mapped_column(String(12), unique=True)
    note: Mapped[str] = mapped_column(String(200), default="")


def device_code(owner: str) -> str:
    return owner[:12].upper()


def assign_label(db: Session, device: Device, number: str | None = None) -> DeviceLabel:
    label = db.get(DeviceLabel, device.id)
    if not label:
        label = DeviceLabel(device_id=device.id, number=number or device_code(device.id))
        db.add(label)
        db.flush()
    return label


class Audit(Base):
    __tablename__ = "audit"
    id: Mapped[int] = mapped_column(primary_key=True)
    at: Mapped[int] = mapped_column(default=now)
    action: Mapped[str]
    target: Mapped[str]


def day():
    return (now() + 8 * 3600) // 86400


def audit(db, action, target=""):
    db.add(Audit(action=action, target=target))
    db.commit()


def session():
    with Session(engine, expire_on_commit=False) as db:
        yield db
