import base64
import hashlib
import os
import tempfile
from pathlib import Path
from unittest.mock import patch

import pyotp
import pytest
import yaml
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import HTTPException
from fastapi.testclient import TestClient

sandbox = tempfile.TemporaryDirectory()
os.environ["STORE"] = os.environ["KEYS"] = sandbox.name
for name in ["server", "gateway", "headscale"]:
    (Path(sandbox.name) / name).write_text("test-only")
from app import main, db

machine = "mkey:" + "b" * 64


@pytest.fixture
def client(monkeypatch):
    db.Base.metadata.drop_all(db.engine)
    db.Base.metadata.create_all(db.engine)
    main.sec.limits.clear()
    main.sec.sessions.clear()
    monkeypatch.setattr(main, "drop", lambda owner: None)
    secret = pyotp.random_base32()
    with db.Session(db.engine) as session:
        session.add(
            db.Settings(
                id=1,
                password=main.sec.passwords.hash("test-password"),
                totp=secret,
                subscription="link",
            )
        )
        session.commit()
    with TestClient(
        main.app, base_url="https://testserver", headers={"X-Monite": "1"}
    ) as c:
        assert c.get("/api/admin/stats").status_code == 401
        credentials = {"password": "test-password", "code": pyotp.TOTP(secret).now()}
        assert c.post("/api/admin/login", json=credentials).status_code == 200
        assert c.post("/api/admin/login", json=credentials).status_code == 401
        yield c


class Phone:
    def __init__(self, c):
        self.c = c
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.der = self.key.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
        )
        self.owner = hashlib.sha256(self.der).hexdigest()
        self.code = self.owner[:12].upper()

    def signed(self, path, *fields, **params):
        nonce = self.c.post("/api/device/challenge").json()["nonce"]
        sig = self.key.sign(
            "\n".join([nonce, path, *fields]).encode(), ec.ECDSA(hashes.SHA256())
        )
        return dict(
            nonce=nonce,
            signature=base64.b64encode(sig).decode(),
            public_key=base64.b64encode(self.der).decode(),
            **params,
        )

    def activation(self, code, machine_key=machine, auth="test-registration-id"):
        return self.signed(
            "activate",
            code,
            auth,
            machine_key,
            code=code,
            auth_id=auth,
            machine=machine_key,
        )

    def beat(self, network):
        proof = self.signed("heartbeat", "1", network, sharing=True, network=network)
        return self.c.post("/api/device/heartbeat", json=proof)


def fake_headscale(monkeypatch, owner, first_machine=machine):
    state = {
        "nodes": [],
        "next": 30,
        "machine": first_machine,
        "accept": True,
        "name": "ml-" + owner[:20],
    }

    def hs(path, body=None, delete=False):
        if delete:
            state["nodes"] = [
                n for n in state["nodes"] if str(n["id"]) != path.split("/")[-1]
            ]
            return {}
        if path == "node":
            return {"nodes": state["nodes"]}
        if path == "auth/register":
            if not state["accept"]:
                raise HTTPException(503, "控制服务暂时不可用")
            node = {
                "id": str(state["next"]),
                "user": {"name": "mobile"},
                "machineKey": state["machine"],
                "name": state["name"],
                "ipAddresses": ["100.110.0." + str(state["next"])],
                "availableRoutes": main.control.routes,
            }
            state["next"] += 1
            state["nodes"].append(node)
            return {"node": node}
        node = next(n for n in state["nodes"] if str(n["id"]) == path.split("/")[1])
        if path.endswith("/approve_routes"):
            node["approvedRoutes"] = list(body["routes"])
        return {"node": node}

    monkeypatch.setattr(main.control, "hs", hs)
    return state


def test_activation_and_revoke(client, monkeypatch):
    phone = Phone(client)
    other = Phone(client)
    node = {
        "id": "12",
        "user": {"name": "mobile"},
        "machineKey": machine,
        "name": "ml-" + phone.owner[:20],
        "ipAddresses": ["100.110.0.8"],
        "availableRoutes": main.control.routes,
    }

    def hs(path, body=None):
        if path == "node/12/approve_routes":
            assert body == {"routes": main.control.routes}
        return {"node": node}

    monkeypatch.setattr(main.control, "hs", hs)
    code = phone.code
    body = {"name": "WiFi-01", "code": code}
    assert client.post("/api/admin/invites", json=body).is_success
    assert client.post("/api/admin/invites", json=body).status_code == 409
    assert client.post("/api/device/activate", json=other.activation(code)).status_code == 403
    proof = phone.activation(code)
    activate = "/api/device/activate"
    response = client.post(activate, json=proof)
    assert response.status_code == 200
    number = response.json()["number"]
    assert number == code
    assert client.post("/api/admin/invites", json=body).status_code == 409
    assert client.post(activate, json=proof).status_code == 401
    assert client.post(activate, json=phone.activation(code)).json()["number"] == number
    assert client.post(activate, json=other.activation(code)).status_code == 403
    assert phone.beat("Wi-Fi").json()["status"] == "pending"
    sync = {"epoch": "session", "totals": {}, "ready": []}
    assert client.post("/internal/sync", json=sync).status_code == 403

    def poll():
        return client.post(
            "/internal/sync", json=sync, headers={"Authorization": "Bearer test-only"}
        ).json()

    cred = poll()[0]["credential"]
    sync.update(ready=[cred], totals={phone.owner: 2048})
    poll()
    poll()
    assert phone.beat("Cellular MTN").json() == {
        "status": "active", "bytes": 2048, "number": number
    }
    assert client.get("/api/admin/devices").json()[0]["network"] == "Cellular MTN"
    sub = client.get("/sub/link").text
    assert yaml.safe_load(sub)["proxies"][0]["uuid"] == cred
    note_path = f"/api/admin/devices/{phone.owner}/note"
    assert client.put(note_path, json={"note": "  测试机 A  "}).is_success
    device = client.get("/api/admin/devices").json()[0]
    assert device["number"] == number
    assert device["note"] == "测试机 A"
    assert client.get("/sub/link").text == sub
    assert "note" not in phone.beat("Wi-Fi").json()
    assert client.put(note_path, json={"note": "x" * 201}).status_code == 422
    assert client.put(note_path, json={"note": ""}).json() == {"number": number, "note": ""}
    if os.getenv("TEST_YAML"):
        Path(os.environ["TEST_YAML"]).write_text(sub)
    client.post("/api/admin/subscription/reset")
    assert client.get("/sub/link").status_code == 404
    assert poll()[0]["credential"] != cred
    path = "/api/admin/devices/" + phone.owner
    assert client.post(path + "/disable").is_success
    assert poll() == []
    assert client.delete(path).is_success
    assert client.put(note_path, json={"note": "old"}).status_code == 404
    assert phone.beat("Wi-Fi").status_code == 410


def test_self_enrollment(client, monkeypatch):
    phone = Phone(client)
    state = fake_headscale(monkeypatch, phone.owner)
    activate = "/api/device/activate"

    response = client.post(activate, json=phone.activation(phone.code))
    assert response.status_code == 200
    assert response.json()["number"] == phone.code
    device = client.get("/api/admin/devices").json()[0]
    assert device["name"] == "手机-" + phone.code[-6:]
    assert device["ip"] == "100.110.0.30"

    state["machine"] = "mkey:" + "c" * 64
    response = client.post(
        activate,
        json=phone.activation(
            phone.code, machine_key=state["machine"], auth="second-registration-id"
        ),
    )
    assert response.status_code == 200
    assert [n["machineKey"] for n in state["nodes"]] == [state["machine"]]
    devices = client.get("/api/admin/devices").json()
    assert len(devices) == 1
    assert devices[0]["ip"] == "100.110.0.31"
    assert devices[0]["number"] == phone.code

    assert client.delete("/api/admin/devices/" + phone.owner).is_success
    response = client.post(
        activate,
        json=phone.activation(
            phone.code, machine_key=state["machine"], auth="third-registration-id"
        ),
    )
    assert response.status_code == 403


def test_reinstall_keeps_device(client, monkeypatch):
    phone = Phone(client)
    state = fake_headscale(monkeypatch, phone.owner)
    activate = "/api/device/activate"
    assert client.post(activate, json=phone.activation(phone.code)).status_code == 200
    with db.Session(db.engine) as session:
        original = session.get(db.Device, phone.owner)
        credential, name = original.credential, original.name
    assert (
        client.put(
            "/api/admin/devices/" + phone.owner + "/note", json={"note": "仓库手机"}
        ).is_success
    )

    pinned = []
    monkeypatch.setattr(
        main.control,
        "pin_ip",
        lambda node_id, v4, v6=None: (pinned.append((node_id, v4, v6)) or True),
    )
    fresh = Phone(client)
    state["name"] = "ml-" + fresh.owner[:20]
    response = client.post(activate, json=fresh.activation(phone.code))
    assert response.status_code == 200
    assert response.json()["number"] == phone.code
    devices = client.get("/api/admin/devices").json()
    assert len(devices) == 1
    assert devices[0]["id"] == fresh.owner
    assert devices[0]["name"] == name
    assert devices[0]["note"] == "仓库手机"
    assert devices[0]["ip"] == "100.110.0.30"
    assert pinned == [("31", "100.110.0.30", None)]
    with db.Session(db.engine) as session:
        assert session.get(db.Device, fresh.owner).credential == credential
        assert session.get(db.Device, phone.owner) is None


def test_preregistered_name(client, monkeypatch):
    phone = Phone(client)
    fake_headscale(monkeypatch, phone.owner)
    body = {"name": "demo", "code": phone.code}
    with patch("app.main.now", return_value=100):
        assert client.post("/api/admin/invites", json=body).is_success
    inv = client.post("/api/admin/invites", json=body).json()
    assert client.delete("/api/admin/invites/" + str(inv["id"])).is_success
    response = client.post("/api/device/activate", json=phone.activation(phone.code))
    assert response.status_code == 200
    assert client.get("/api/admin/devices").json()[0]["name"] == "demo"


def test_live_network_control(client):
    import json
    from uuid import uuid4

    phone = Phone(client)
    with db.Session(db.engine) as session:
        session.add(
            db.Device(
                id=phone.owner,
                name="demo",
                node="11",
                ip="100.110.0.10",
                machine=machine,
                credential=str(uuid4()),
            )
        )
        session.commit()
    endpoint = "/api/admin/devices/" + phone.owner + "/network"
    grant = str(uuid4())
    data = dict(mode="AUTO", transport="WIFI", grant=None, waiting=False, info=None)
    command = dict(mode="MOBILE", grant=grant)

    def report():
        payload = json.dumps(data)
        signed = phone.signed("status", payload, payload=payload)
        return client.post("/api/device/status", json=signed)

    def details():
        return client.get("/api/admin/devices").json()[0]["live"]

    assert report().is_success
    assert details()["info"] is None
    assert client.post(endpoint, json=command).status_code == 409
    data.update(
        grant=grant,
        info=dict(
            model="Phone",
            android="14",
            version="1",
            battery=77,
            charging=False,
            free_bytes=100,
            memory_bytes=50,
            wifi=True,
            mobile=False,
            request_ms=100,
        ),
    )
    assert report().is_success
    assert details()["info"]["battery"] == 77
    assert client.post(endpoint, json=command).is_success
    assert report().json()["requested"] == "MOBILE"
    data.update(mode="MOBILE", waiting=True, transport=None)
    assert report().json()["requested"] is None
    assert details()["waiting"]
    assert client.post(endpoint, json=dict(mode="WIFI", grant=grant)).is_success
    data.update(grant=None, info=None)
    assert report().json()["requested"] is None
    assert client.post(endpoint, json=command).status_code == 409
    assert details()["info"] is None
    data.update(grant=str(uuid4()))
    assert report().is_success
    assert client.post(endpoint, json=command).status_code == 409
    assert (
        client.post(endpoint, json=dict(mode="OTHER", grant=data["grant"])).status_code
        == 422
    )
    with patch("app.device_status.now", return_value=db.now() + 26):
        assert details() is None
        assert (
            client.post(
                endpoint, json=dict(mode="AUTO", grant=data["grant"])
            ).status_code
            == 409
        )
    assert report().is_success
    assert client.post("/api/admin/devices/" + phone.owner + "/disable").is_success
    assert report().status_code == 403
    assert details() is None
