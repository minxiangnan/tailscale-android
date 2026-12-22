import secrets, threading, yaml, pyotp, httpx
from fastapi import FastAPI, APIRouter, Depends, Request, Response, HTTPException
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, PlainTextResponse
from argon2.exceptions import VerifyMismatchError
from sqlalchemy import select, update, func
from sqlalchemy.orm import Session
from pydantic import BaseModel, Field
from typing import Annotated
from uuid import uuid4
from . import control, device_status as live, security as sec
from .db import Settings, Invite, Device, DeviceLabel, Audit, now, day, session, audit, assign_label, device_code

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
admin = APIRouter(prefix="/api/admin", dependencies=[Depends(sec.admin)])
private = APIRouter(prefix="/internal", dependencies=[Depends(sec.gateway)])
DB = Annotated[Session, Depends(session)]
activation_lock = threading.Lock()
write_lock = threading.Lock()
host = "ts.monite.top"
public_url = f"https://{host}:9443"


@app.exception_handler(RequestValidationError)
async def invalid(req, exc):
    return JSONResponse({"detail": "请求格式错误"}, 422)


class Login(BaseModel):
    password: str = Field(max_length=256)
    code: str = Field(pattern=r"^[0-9]{6}$")


@app.post("/api/admin/login")
def login(body: Login, req: Request, response: Response, db: DB):
    sec.throttle("login", 25)
    sec.throttle("login:" + sec.source(req), 5)
    cfg = db.get(Settings, 1)
    try:
        sec.passwords.verify(cfg.password, body.password)
        tick = now() // 30
        if (
            not pyotp.TOTP(cfg.totp).verify(body.code)
            or not db.execute(
                update(Settings)
                .where(Settings.last_counter < tick)
                .values(last_counter=tick)
            ).rowcount
        ):
            raise VerifyMismatchError
    except VerifyMismatchError:
        audit(db, "登录失败", sec.source(req))
        raise HTTPException(
            401, "密码或动态验证码错误，已使用的验证码请等待更新"
        ) from None
    token = secrets.token_urlsafe(32)
    with sec.lock:
        for key in list(sec.sessions):
            if sec.sessions[key] < now():
                sec.sessions.pop(key, None)
        sec.sessions[token] = now() + 28800
    response.set_cookie(
        "monite",
        token,
        max_age=28800,
        httponly=True,
        secure=True,
        samesite="strict",
        path="/api/admin",
    )
    audit(db, "管理员登录", sec.source(req))
    return {"ok": True}


@admin.post("/logout")
def logout(req: Request, response: Response):
    sec.sessions.pop(req.cookies.get("monite"), None)
    response.delete_cookie("monite", path="/api/admin")


class ChangePassword(BaseModel):
    current: str = Field(max_length=256)
    password: str = Field(min_length=12, max_length=256)


@admin.post("/password")
def password(body: ChangePassword, db: DB):
    sec.throttle("password", 5)
    cfg = db.get(Settings, 1)
    try:
        sec.passwords.verify(cfg.password, body.current)
    except VerifyMismatchError:
        raise HTTPException(403, "原密码错误") from None
    cfg.password = sec.passwords.hash(body.password)
    audit(db, "更新密码")
    sec.sessions.clear()


class Name(BaseModel):
    name: str = Field(pattern=r"^[\p{L}\p{N}_.-]{1,40}$")


class Enrollment(Name):
    code: str = Field(pattern=r"^[0-9A-F]{12}$")


@admin.post("/invites")
def invite(body: Enrollment, db: DB):
    with activation_lock, write_lock:
        if db.scalar(select(DeviceLabel).where(DeviceLabel.number == body.code)):
            raise HTTPException(409, "该设备码已使用，请在设备列表中查看或在手机端解除绑定")
        digest = sec.digest(body.code)
        inv = db.scalar(select(Invite).where(Invite.digest == digest))
        if inv and inv.expires > now() and inv.state in ("pending", "binding"):
            raise HTTPException(409, "该设备已添加，请在手机上点击开始共享")
        if not inv:
            inv = Invite(digest=digest)
            db.add(inv)
        inv.name = body.name
        inv.expires = now() + 300
        inv.state = "pending"
        inv.owner = None
        inv.registration = None
        audit(db, "添加设备码", inv.name)
        return {"id": inv.id, "expires": inv.expires}


@admin.get("/invites")
def invites(db: DB):
    return [
        dict(
            id=i.id,
            name=i.name,
            expires=i.expires,
            state="expired" if i.state in ("pending", "binding") and i.expires <= now() else i.state,
        )
        for i in db.scalars(select(Invite).order_by(Invite.id.desc()).limit(100))
    ]


@admin.delete("/invites/{identifier}")
def cancel(identifier: int, db: DB):
    if not db.execute(
        update(Invite)
        .where(Invite.id == identifier, Invite.state == "pending")
        .values(state="cancelled")
    ).rowcount:
        raise HTTPException(409)
    audit(db, "取消设备添加", str(identifier))


app.post("/api/device/challenge")(sec.challenge)


class Activation(sec.Proof):
    code: str = Field(pattern=r"^[0-9A-F]{12}$")
    machine: str = Field(pattern=r"^mkey:[a-f0-9]{64}$")
    auth_id: str = Field(pattern=r"^[a-zA-Z0-9_-]{12,128}$")


def join_node(owner: str, body: Activation, old_node: str | None = None):
    expected = "ml-" + owner[:20]
    for stale in control.hs("node").get("nodes", []):
        if (
            stale["user"]["name"] == "mobile"
            and stale["machineKey"] != body.machine
            and (stale["name"] == expected or str(stale["id"]) == old_node)
        ):
            control.hs("node/" + str(stale["id"]), delete=True)
    try:
        node = control.hs(
            "auth/register", {"user": "mobile", "authId": body.auth_id}
        )["node"]
    except HTTPException:
        matches = [
            n
            for n in control.hs("node").get("nodes", [])
            if n["name"] == expected
            and n["user"]["name"] == "mobile"
            and n["machineKey"] == body.machine
        ]
        if len(matches) != 1:
            raise
        node = matches[0]
    if (
        node["name"] != expected
        or node["machineKey"] != body.machine
        or node["user"]["name"] != "mobile"
        or node.get("tags")
    ):
        raise HTTPException(403)
    return node


@app.post("/api/device/activate")
def activate(body: Activation, req: Request, db: DB):
    sec.throttle("activate", 30, 300)
    sec.throttle("activate:" + sec.source(req), 8, 300)
    owner = body.verify("activate", body.code, body.auth_id, body.machine)
    sec.throttle("key:" + owner, 5, 300)
    with activation_lock:
        label = db.scalar(select(DeviceLabel).where(DeviceLabel.number == body.code))
        device = db.get(Device, label.device_id) if label else db.get(Device, owner)
        if label and device is None:
            db.delete(label)
            db.flush()
            label = None
        if device and device.state == "revoked":
            raise HTTPException(403, "设备已撤销")
        inv = db.scalar(select(Invite).where(Invite.digest == sec.digest(body.code)))
        if inv is None:
            inv = Invite(
                name="手机-" + body.code[-6:],
                digest=sec.digest(body.code),
                expires=now() + 300,
            )
            db.add(inv)
            db.flush()
        old = device
        keep = None
        if old is not None:
            try:
                previous = control.hs(f"node/{old.node}")["node"]
                addresses = previous.get("ipAddresses", [])
                keep = (old.ip, next((a for a in addresses if ":" in a), None))
            except HTTPException:
                keep = (old.ip, None)
        node = join_node(owner, body, old.node if old else None)
        ip = next(ip for ip in node["ipAddresses"] if ":" not in ip)
        node_id = str(node["id"])
        if old is not None and old.node != node_id and keep is not None:
            if control.pin_ip(node_id, keep[0], keep[1]):
                ip = keep[0]
        dropped = []
        if old is None:
            device = Device(
                id=owner,
                name=inv.name,
                node=node_id,
                ip=ip,
                machine=node["machineKey"],
                credential=str(uuid4()),
            )
            db.add(device)
            label = assign_label(db, device, body.code)
        elif old.id != owner:
            number, note = label.number, label.note
            db.delete(label)
            db.flush()
            device = Device(
                id=owner,
                name=old.name,
                node=node_id,
                ip=ip,
                machine=node["machineKey"],
                credential=old.credential,
                state=old.state,
                today=old.today,
                day=old.day,
                total=old.total,
                epoch=old.epoch,
                counter=old.counter,
            )
            db.add(device)
            db.flush()
            db.add(DeviceLabel(device_id=owner, number=number, note=note))
            db.flush()
            dropped.append(old.id)
            db.delete(old)
            db.flush()
            label = db.get(DeviceLabel, owner)
        else:
            device = old
            device.node = node_id
            device.ip = ip
            device.machine = node["machineKey"]
            device.shared = False
            device.last_seen = 0
            label = assign_label(db, device, body.code)
            if label.number != body.code:
                conflict = db.scalar(
                    select(DeviceLabel).where(DeviceLabel.number == body.code)
                )
                if conflict is None:
                    label.number = body.code
            dropped.append(owner)
        inv.state = "used"
        inv.owner = owner
        inv.registration = sec.digest(body.auth_id + body.machine)
        inv.expires = now() + 300
        audit(db, "手机激活", device.name)
        for stale_id in dropped:
            drop(stale_id)
        return {"id": owner, "number": label.number}


class Beat(sec.Proof):
    sharing: bool
    network: str = Field(max_length=56, pattern=r"^[^\r\n]*$")


@app.post("/api/device/status")
def report_status(body: live.SignedReport, db: DB):
    owner, report = body.read()
    with write_lock:
        device = db.get(Device, owner)
        if device and device.state == "revoked":
            raise HTTPException(410, "设备访问已被撤销")
        if not device or device.state != "enabled":
            live.forget(owner)
            raise HTTPException(403)
        return live.receive(owner, report, device.network_mode)


@admin.post("/devices/{identifier}/network")
def select_network(identifier: str, body: live.RequestMode, db: DB):
    with write_lock:
        device = find(db, identifier)
        if device.state != "enabled":
            raise HTTPException(409, "设备已暂停访问")
        device.network_mode = body.mode
        labels = {"WIFI": "仅 Wi-Fi", "MOBILE": "仅蜂窝", "AUTO": "自动切换"}
        audit(db, "设置网络模式 · " + labels[body.mode], device.name)
        status = live.current(identifier)
        if status:
            status.requested = body.mode if body.mode != status.report.mode else None
            status.expires = now() + live.TTL
        return {"requested": body.mode, "online": status is not None}


@app.post("/api/device/heartbeat")
def heartbeat(body: Beat, db: DB):
    owner = body.verify("heartbeat", "1" if body.sharing else "0", body.network)
    with write_lock:
        device = db.get(Device, owner)
        if device and device.state == "revoked":
            raise HTTPException(410, "设备访问已被撤销")
        if not device:
            raise HTTPException(403)
        if device.state != "enabled":
            return {"status": "disabled"}
        first = not device.active()
        device.shared = body.sharing and (not first or control.approve(device))
        device.network = body.network
        device.last_seen = now()
        db.commit()
        if not body.sharing:
            live.forget(owner)
            drop(owner)
        label = db.get(DeviceLabel, owner)
        return {
            "status": "active" if connected(device) else "pending",
            "bytes": device.total,
            "number": label.number if label else None,
        }


def drop(owner):
    try:
        httpx.post(
            "http://gateway:9000/drop/" + owner,
            headers={"Authorization": "Bearer " + sec.internal},
            timeout=2,
            trust_env=False,
        )
    except httpx.HTTPError:
        pass  # The gateway also expires its lease independently.


@admin.get("/devices")
def devices(db: DB):
    with write_lock:
        live.expire()
        return device_rows(db)


def device_rows(db: DB):
    return [
        dict(
            id=d.id,
            name=d.name,
            number=label.number if label else None,
            note=label.note if label else "",
            state=d.state,
            ip=d.ip,
            network_mode=d.network_mode,
            live=(status.view() if (status := live.current(d.id)) else None),
            network=d.network if d.last_seen > now() - 30 else "",
            online=bool(status) or (d.last_seen > now() - 30 and bool(d.network)),
            sharing=connected(d) and (not status or (not status.report.waiting and status.report.transport is not None)),
            last_seen=d.last_seen,
            today=d.today if d.day == day() else 0,
            total=d.total,
        )
        for d, label in db.execute(
            select(Device, DeviceLabel).outerjoin(DeviceLabel).where(Device.state != "revoked")
        )
    ]


def find(db, identifier):
    d = db.get(Device, identifier)
    if not d or d.state == "revoked":
        raise HTTPException(404)
    return d


@admin.patch("/devices/{identifier}")
def rename(identifier: str, body: Name, db: DB):
    d = find(db, identifier)
    d.name = body.name
    audit(db, "修改名称", body.name)


class Note(BaseModel):
    note: str = Field(max_length=200)


@admin.put("/devices/{identifier}/note")
def edit_note(identifier: str, body: Note, db: DB):
    with write_lock:
        device = find(db, identifier)
        label = assign_label(db, device)
        label.note = body.note.strip()
        audit(db, "更新设备备注", label.number)
        return {"number": label.number, "note": label.note}


def change(db, identifier, state):
    with write_lock:
        d = find(db, identifier)
        live.forget(identifier)
        d.state = state
        d.shared = False
        d.last_seen = 0
        if state != "enabled":
            d.credential = str(uuid4())
        audit(
            db,
            {"revoked": "撤销绑定", "disabled": "暂停访问", "enabled": "允许访问"}[
                state
            ],
            d.name,
        )
    drop(identifier)


@admin.post("/devices/{identifier}/disable")
def disable(identifier: str, db: DB):
    change(db, identifier, "disabled")


@admin.post("/devices/{identifier}/enable")
def enable(identifier: str, db: DB):
    change(db, identifier, "enabled")


@admin.delete("/devices/{identifier}")
def revoke(identifier: str, db: DB):
    change(db, identifier, "revoked")


@app.post("/api/device/unpair")
def unpair(body: sec.Proof, db: DB):
    change(db, body.verify("unpair"), "revoked")


@admin.get("/logs")
def logs(db: DB):
    return list(db.scalars(select(Audit).order_by(Audit.id.desc()).limit(150)))


last_sync = 0
ready = set()


def connected(device):
    return device.active() and now() - last_sync < 6 and device.credential in ready


@admin.get("/stats")
def stats(db: DB):
    rows = devices(db)
    try:
        control.hs("user")
        healthy = True
    except HTTPException:
        healthy = False
    return dict(
        count=len(rows),
        online=sum(d["online"] for d in rows),
        sharing=sum(d["sharing"] for d in rows),
        today=sum(d["today"] for d in rows),
        headscale=healthy,
        gateway=now() - last_sync < 10,
    )


def proxy(d):
    return {
        "name": d.name + "-" + d.node,
        "type": "vless",
        "server": host,
        "port": 9444,
        "uuid": d.credential,
        "network": "ws",
        "tls": True,
        "servername": host,
        "udp": False,
        "ws-opts": {"path": "/connect"},
    }


@admin.get("/devices/{identifier}/yaml", response_class=PlainTextResponse)
def fragment(identifier: str, db: DB):
    d = find(db, identifier)
    if d.state != "enabled":
        raise HTTPException(409)
    return yaml.safe_dump([proxy(d)], allow_unicode=True, sort_keys=False)


@admin.get("/subscription")
def link(db: DB):
    return {"url": public_url + "/sub/" + db.get(Settings, 1).subscription}


@admin.post("/subscription/reset")
def reset(db: DB):
    db.get(Settings, 1).subscription = secrets.token_urlsafe(32)
    ids = []
    for d in db.scalars(select(Device).where(Device.state == "enabled")):
        d.credential = str(uuid4())
        ids.append(d.id)
    audit(db, "重置订阅和节点凭据")
    for owner in ids:
        drop(owner)
    return link(db)


@app.get("/sub/{token}", response_class=PlainTextResponse)
def subscription(token: str, db: DB):
    if not secrets.compare_digest(
        token.encode(), db.get(Settings, 1).subscription.encode()
    ):
        raise HTTPException(404)
    proxies = [
        proxy(d) for d in db.scalars(select(Device).where(Device.state == "enabled"))
    ]
    config = {
        "mixed-port": 17890,
        "allow-lan": False,
        "bind-address": "127.0.0.1",
        "mode": "rule",
        "tun": {"enable": False},
        "proxies": proxies,
        "proxy-groups": [
            {
                "name": "手机网络",
                "type": "select",
                "proxies": [p["name"] for p in proxies] or ["REJECT"],
            }
        ],
        "rules": ["MATCH,手机网络"],
    }
    return yaml.safe_dump(config, allow_unicode=True, sort_keys=False)


class Meter(BaseModel):
    epoch: str
    totals: dict[str, int]
    ready: list[str]


@private.post("/sync")
def sync(body: Meter, db: DB):
    global last_sync, ready
    last_sync = now()
    ready = set(body.ready)
    result = []
    for d in db.scalars(
        select(Device).where(
            (Device.last_seen > now() - 30) | Device.id.in_(body.totals.keys())
        )
    ):
        if d.id in body.totals:
            value = body.totals[d.id]
            delta = max(0, value - (d.counter if d.epoch == body.epoch else 0))
            d.total += delta
            d.today = (d.today if d.day == day() else 0) + delta
            d.day = day()
            d.epoch = body.epoch
            d.counter = value
        if d.active():
            result.append(dict(id=d.id, ip=d.ip, credential=d.credential))
    db.commit()
    return result


@private.post("/key/{owner}")
def issue_key(owner: str, db: DB):
    if not find(db, owner).active():
        raise HTTPException(403)
    return {"key": control.gateway_key()}


@private.post("/cleanup")
def cleanup(db: DB):
    with write_lock:
        live.expire()
    for d in db.scalars(
        select(Device).where(Device.state == "revoked", Device.cleaned == False)
    ):
        control.hs(f"node/{d.node}", delete=True)
        for n in control.hs("node").get("nodes", []):
            if n["name"] == "gw-" + d.id[:20] and "tag:gateway" in n.get("tags", []):
                control.hs("node/" + str(n["id"]), delete=True)
        d.cleaned = True
        db.commit()


app.include_router(admin)
app.include_router(private)
