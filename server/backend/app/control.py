import httpx, datetime, os, sqlite3
from .db import keys
from fastapi import HTTPException

client = httpx.Client(
    base_url="http://headscale:8080/api/v1/",
    headers={"Authorization": "Bearer " + (keys / "headscale").read_text().strip()},
    timeout=6,
    trust_env=False,
)


def hs(path, body=None, delete=False):
    try:
        if delete:
            result = client.delete(path)
            if result.status_code == 404:
                return {}
        elif body is not None:
            result = client.post(path, json=body)
        else:
            result = client.get(path)
        result.raise_for_status()
        return result.json()
    except (httpx.HTTPError, ValueError):
        raise HTTPException(503, "控制服务暂时不可用") from None


def gateway_key():
    uid = next(u["id"] for u in hs("user")["users"] if u["name"] == "gateway")
    expiration = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(
        minutes=3
    )
    return hs(
        "preauthkey",
        {"user": uid, "expiration": expiration.isoformat(), "aclTags": ["tag:gateway"]},
    )["preAuthKey"]["key"]


routes = ["0.0.0.0/0", "::/0"]
headscale_db = os.getenv("HEADSCALE_DB", "/var/lib/headscale/db.sqlite")


def pin_ip(node_id: str, ipv4: str, ipv6: str | None = None) -> bool:
    try:
        db = sqlite3.connect(headscale_db, timeout=10)
        try:
            with db:
                changed = db.execute(
                    "UPDATE nodes SET ipv4 = ?, ipv6 = COALESCE(?, ipv6) "
                    "WHERE id = ? AND deleted_at IS NULL AND NOT EXISTS ("
                    "SELECT 1 FROM nodes WHERE id != ? AND deleted_at IS NULL "
                    "AND (ipv4 = ? OR ipv6 = ?))",
                    (ipv4, ipv6, int(node_id), int(node_id), ipv4, ipv6 or ""),
                )
                return changed.rowcount == 1
        finally:
            db.close()
    except (sqlite3.Error, ValueError):
        return False


def approve(device):
    node = hs(f"node/{device.node}")["node"]
    if node["machineKey"] != device.machine or device.ip not in node["ipAddresses"]:
        raise HTTPException(403, "设备身份不匹配")
    if not set(routes) <= set(node.get("availableRoutes", [])):
        return False
    if set(node.get("approvedRoutes", [])) != set(routes):
        hs(f"node/{device.node}/approve_routes", {"routes": routes})
    return True
