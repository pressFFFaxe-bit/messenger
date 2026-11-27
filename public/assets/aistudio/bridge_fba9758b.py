import asyncio
import base64
from contextlib import asynccontextmanager
from datetime import datetime, timezone
import hashlib
import hmac
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import socket
import time
from typing import Any, Optional
import uuid

from fastapi import (
    Depends,
    FastAPI,
    File,
    Form,
    Header,
    HTTPException,
    Query,
    UploadFile,
    WebSocket,
    WebSocketDisconnect,
    status,
)
from fastapi.responses import FileResponse, RedirectResponse, Response
from fastapi.staticfiles import StaticFiles
import httpx
from pydantic import BaseModel, Field


BASE_DIR = Path(__file__).resolve().parent
DB_PATH = BASE_DIR / "db.json"
UPLOADS_DIR = BASE_DIR / "uploads"
ORIGINALS_DIR = UPLOADS_DIR / "originals"
THUMBS_DIR = UPLOADS_DIR / "thumbs"

os.makedirs(ORIGINALS_DIR, exist_ok=True)
os.makedirs(THUMBS_DIR, exist_ok=True)

GOSSIP_INTERVAL_SECONDS = 10
CLEANUP_INTERVAL_SECONDS = 3600
FILE_MAX_AGE_SECONDS = 48 * 3600
HTTP_TIMEOUT_SECONDS = 5.0
MAX_INLINE_THUMB_BYTES = 512 * 1024
PBKDF2_ITERATIONS = 100_000

DEFAULT_DB: dict[str, Any] = {
    "users": [],
    "sessions": {},
    "room": {
        "room_key": None,
        "peers": [],
    },
    "messages": [],
    "tombstones": [],
}

db_lock = asyncio.Lock()
peer_online_status: dict[str, bool] = {}
background_tasks: set[asyncio.Task[Any]] = set()


# ---------------------------------------------------------------------------
# Helpers: Time, IDs, Files, Networking, Auth
# ---------------------------------------------------------------------------

def utc_now_iso() -> str:
    """Return current UTC timestamp in ISO-8601 format."""
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def sanitize_filename(filename: Optional[str], fallback_ext: str = ".bin") -> str:
    """Return a safe single-segment filename."""
    raw = Path(filename or f"file{fallback_ext}").name
    cleaned = re.sub(r"[^A-Za-z0-9._-]", "_", raw).strip("._")
    if not cleaned:
        return f"file{fallback_ext}"
    return cleaned[:120]


def normalize_endpoint(endpoint: str) -> str:
    """Normalize an endpoint string to host:port without trailing slash or scheme."""
    value = endpoint.strip().rstrip("/")
    if value.startswith("http://"):
        value = value[len("http://"):]
    elif value.startswith("https://"):
        value = value[len("https://"):]
    if "/" in value:
        value = value.split("/", 1)[0]
    return value


def endpoint_to_url(endpoint: str, path: str) -> str:
    """Build an HTTP URL from a peer endpoint and request path."""
    clean = endpoint.strip().rstrip("/")
    if not (clean.startswith("http://") or clean.startswith("https://")):
        clean = f"http://{clean}"
    suffix = path if path.startswith("/") else f"/{path}"
    return f"{clean}{suffix}"


def hash_password(password: str, salt_hex: Optional[str] = None) -> tuple[str, str]:
    """Hash password with PBKDF2-HMAC-SHA256 using stdlib hashlib."""
    if salt_hex is None:
        salt_hex = os.urandom(16).hex()
    digest = hashlib.pbkdf2_hmac(
        "sha256",
        password.encode("utf-8"),
        bytes.fromhex(salt_hex),
        PBKDF2_ITERATIONS,
    ).hex()
    return salt_hex, digest


def verify_password(password: str, salt_hex: str, expected_hash: str) -> bool:
    """Verify password against stored salt and PBKDF2-HMAC-SHA256 hash."""
    _, computed = hash_password(password, salt_hex)
    return hmac.compare_digest(computed, expected_hash)


def generate_device_key() -> str:
    """Generate a device key formatted as DEV-XXXXXX."""
    return f"DEV-{secrets.token_hex(3).upper()}"


def generate_room_key() -> str:
    """Generate a room key formatted as ROOM-XXXX-XXXX."""
    return f"ROOM-{secrets.token_hex(2).upper()}-{secrets.token_hex(2).upper()}"


def detect_tailscale_ips() -> dict[str, Any]:
    """Detect local IPv4 addresses inside Tailscale CGNAT range 100.64.0.0/10."""
    cgnat = ipaddress.IPv4Network("100.64.0.0/10")
    tailscale_ips: list[str] = []
    other_ips: list[str] = []

    def record_ip(candidate: str) -> None:
        try:
            addr = ipaddress.IPv4Address(candidate)
        except ipaddress.AddressValueError:
            return
        if addr.is_loopback or addr.is_unspecified:
            return
        ip_str = str(addr)
        if addr in cgnat:
            if ip_str not in tailscale_ips:
                tailscale_ips.append(ip_str)
        elif ip_str not in other_ips:
            other_ips.append(ip_str)

    # Probe routing toward Tailscale MagicDNS and CGNAT gateway via UDP socket
    for probe_target in ("100.100.100.100", "100.64.0.1", "8.8.8.8"):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.connect((probe_target, 80))
            record_ip(sock.getsockname()[0])
        except OSError:
            pass
        finally:
            sock.close()

    # Check hostname resolution addresses
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            record_ip(info[4][0])
    except OSError:
        pass

    primary = tailscale_ips[0] if tailscale_ips else None
    return {
        "tailscale_ip": primary,
        "tailscale_ips": tailscale_ips,
        "local_ips": other_ips,
        "suggested_endpoint": f"{primary}:8000" if primary else (f"{other_ips[0]}:8000" if other_ips else None),
    }


def schedule_background(coro: Any) -> asyncio.Task[Any]:
    """Track fire-and-forget asyncio tasks so exceptions don't vanish silently."""
    task = asyncio.create_task(coro)
    background_tasks.add(task)
    task.add_done_callback(background_tasks.discard)
    return task


# ---------------------------------------------------------------------------
# Persistence: db.json with asyncio.Lock & atomic writes
# ---------------------------------------------------------------------------

def _ensure_db_shape(data: dict[str, Any]) -> dict[str, Any]:
    """Normalize loaded JSON to ensure all required top-level keys exist."""
    shaped = {
        "users": list(data.get("users", [])),
        "sessions": dict(data.get("sessions", {})),
        "room": {
            "room_key": (data.get("room") or {}).get("room_key"),
            "peers": list((data.get("room") or {}).get("peers", [])),
        },
        "messages": list(data.get("messages", [])),
        "tombstones": list(dict.fromkeys(data.get("tombstones", []))),
    }
    return shaped


def _read_db_sync() -> dict[str, Any]:
    if not DB_PATH.exists():
        _write_db_sync(DEFAULT_DB)
        return _ensure_db_shape(DEFAULT_DB)
    try:
        with DB_PATH.open("r", encoding="utf-8") as f:
            raw = json.load(f)
        if not isinstance(raw, dict):
            return _ensure_db_shape(DEFAULT_DB)
        return _ensure_db_shape(raw)
    except (OSError, json.JSONDecodeError):
        return _ensure_db_shape(DEFAULT_DB)


def _write_db_sync(data: dict[str, Any]) -> None:
    tmp_path = DB_PATH.with_suffix(".json.tmp")
    with tmp_path.open("w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.replace(tmp_path, DB_PATH)


async def read_db() -> dict[str, Any]:
    async with db_lock:
        return _read_db_sync()


async def write_db(data: dict[str, Any]) -> None:
    async with db_lock:
        _write_db_sync(_ensure_db_shape(data))


def find_user_by_device_key(db: dict[str, Any], device_key: str) -> Optional[dict[str, Any]]:
    for user in db["users"]:
        if user.get("device_key") == device_key:
            return user
    return None


def find_user_by_login(db: dict[str, Any], login: str) -> Optional[dict[str, Any]]:
    for user in db["users"]:
        if user.get("login") == login:
            return user
    return None


def build_peer_entry(user: dict[str, Any], last_seen: Optional[float] = None) -> dict[str, Any]:
    return {
        "device_key": user["device_key"],
        "device_name": user["device_name"],
        "endpoint": user["endpoint"],
        "last_seen": last_seen if last_seen is not None else time.time(),
    }


def merge_peer_lists(existing: list[dict[str, Any]], incoming: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Merge peer lists deduplicating by device_key, keeping the newest last_seen."""
    by_key: dict[str, dict[str, Any]] = {}
    for peer in existing + incoming:
        dkey = peer.get("device_key")
        endpoint = normalize_endpoint(str(peer.get("endpoint", "")))
        if not dkey or not endpoint:
            continue
        try:
            seen = float(peer.get("last_seen", 0.0))
        except (TypeError, ValueError):
            seen = 0.0

        candidate = {
            "device_key": dkey,
            "device_name": str(peer.get("device_name") or dkey),
            "endpoint": endpoint,
            "last_seen": seen,
        }
        prev = by_key.get(dkey)
        if prev is None or candidate["last_seen"] >= prev["last_seen"]:
            by_key[dkey] = candidate
    return list(by_key.values())


# ---------------------------------------------------------------------------
# WebSocket Manager
# ---------------------------------------------------------------------------

class ConnectionManager:
    """Manages active local WebSocket connections for real-time UI updates."""

    def __init__(self) -> None:
        self.active: set[WebSocket] = set()
        self._lock = asyncio.Lock()

    async def connect(self, websocket: WebSocket) -> None:
        await websocket.accept()
        async with self._lock:
            self.active.add(websocket)

    async def disconnect(self, websocket: WebSocket) -> None:
        async with self._lock:
            self.active.discard(websocket)

    async def broadcast(self, payload: dict[str, Any]) -> None:
        async with self._lock:
            clients = list(self.active)
        if not clients:
            return
        dead: list[WebSocket] = []
        for ws in clients:
            try:
                await ws.send_json(payload)
            except Exception:
                dead.append(ws)
        if dead:
            async with self._lock:
                for ws in dead:
                    self.active.discard(ws)


ws_manager = ConnectionManager()


# ---------------------------------------------------------------------------
# Auth Dependency
# ---------------------------------------------------------------------------

def _extract_token(
    authorization: Optional[str],
    x_auth_token: Optional[str],
    token_query: Optional[str],
) -> Optional[str]:
    if authorization and authorization.lower().startswith("bearer "):
        return authorization[7:].strip()
    if x_auth_token:
        return x_auth_token.strip()
    if token_query:
        return token_query.strip()
    return None


async def get_current_user(
    authorization: Optional[str] = Header(default=None),
    x_auth_token: Optional[str] = Header(default=None),
    token: Optional[str] = Query(default=None),
) -> dict[str, Any]:
    raw_token = _extract_token(authorization, x_auth_token, token)
    if not raw_token:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Missing authentication token",
        )
    db = await read_db()
    device_key = db["sessions"].get(raw_token)
    if not device_key:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or expired token",
        )
    user = find_user_by_device_key(db, device_key)
    if not user:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="User not found",
        )
    return user


async def get_optional_or_local_user(
    authorization: Optional[str] = Header(default=None),
    x_auth_token: Optional[str] = Header(default=None),
    token: Optional[str] = Query(default=None),
) -> dict[str, Any]:
    """Authenticate via token or fall back to the local device user (for SW share-target)."""
    raw_token = _extract_token(authorization, x_auth_token, token)
    db = await read_db()
    if raw_token:
        device_key = db["sessions"].get(raw_token)
        if device_key:
            user = find_user_by_device_key(db, device_key)
            if user:
                return user
    if db["users"]:
        return db["users"][-1]
    raise HTTPException(
        status_code=status.HTTP_401_UNAUTHORIZED,
        detail="No registered local user found",
    )


# ---------------------------------------------------------------------------
# Pydantic Schemas
# ---------------------------------------------------------------------------

class RegisterRequest(BaseModel):
    login: str = Field(min_length=1, max_length=64)
    password: str = Field(min_length=1, max_length=256)
    device_name: str = Field(min_length=1, max_length=64)
    endpoint: str = Field(min_length=3, max_length=128)


class LoginRequest(BaseModel):
    login: str = Field(min_length=1, max_length=64)
    password: str = Field(min_length=1, max_length=256)
    device_name: Optional[str] = Field(default=None, max_length=64)
    endpoint: Optional[str] = Field(default=None, max_length=128)


class RoomJoinRequest(BaseModel):
    room_key: str = Field(min_length=4, max_length=64)
    peer_endpoint: str = Field(min_length=3, max_length=128)


class GossipRequest(BaseModel):
    room_key: str
    peers: list[dict[str, Any]] = Field(default_factory=list)
    sender_device_key: Optional[str] = None


class PushRequest(BaseModel):
    room_key: Optional[str] = None
    action: Optional[str] = None
    message: Optional[dict[str, Any]] = None
    thumb_b64: Optional[str] = None
    tombstones: list[str] = Field(default_factory=list)


class SendTextRequest(BaseModel):
    content: str = Field(min_length=1, max_length=10000)


class ShareTargetTextRequest(BaseModel):
    title: str = ""
    text: str = ""
    url: str = ""
    hasFiles: bool = False


# ---------------------------------------------------------------------------
# Sync, Push & Message Persistence Helpers
# ---------------------------------------------------------------------------

def _sort_messages(messages: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return sorted(messages, key=lambda m: (m.get("timestamp_utc", ""), m.get("uuid", "")))


def _delete_message_files(msg: dict[str, Any]) -> None:
    thumb_file = msg.get("thumb_file")
    original_file = msg.get("original_file")
    if thumb_file:
        path = THUMBS_DIR / Path(thumb_file).name
        if path.is_file():
            path.unlink(missing_ok=True)
    if original_file:
        path = ORIGINALS_DIR / Path(original_file).name
        if path.is_file():
            path.unlink(missing_ok=True)


async def apply_tombstones(uuids: list[str]) -> list[str]:
    """Add UUIDs to tombstones, remove matching messages, and return newly added tombstones."""
    if not uuids:
        return []
    added: list[str] = []
    removed_msgs: list[dict[str, Any]] = []
    async with db_lock:
        db = _read_db_sync()
        existing_tombs = set(db["tombstones"])
        for u in uuids:
            if u and u not in existing_tombs:
                existing_tombs.add(u)
                db["tombstones"].append(u)
                added.append(u)
        if existing_tombs:
            kept: list[dict[str, Any]] = []
            for msg in db["messages"]:
                if msg.get("uuid") in existing_tombs:
                    removed_msgs.append(msg)
                else:
                    kept.append(msg)
            if len(kept) != len(db["messages"]):
                db["messages"] = kept
                _write_db_sync(db)
            elif added:
                _write_db_sync(db)

    for msg in removed_msgs:
        _delete_message_files(msg)

    if added or removed_msgs:
        await ws_manager.broadcast({
            "event": "chat_cleared",
            "tombstones": added or uuids,
        })
    return added


async def download_thumb_if_missing(
    thumb_file: str,
    candidate_endpoints: list[str],
    client: Optional[httpx.AsyncClient] = None,
) -> bool:
    """Download a thumbnail from peer endpoints if it does not yet exist locally."""
    safe_name = Path(thumb_file).name
    target_path = THUMBS_DIR / safe_name
    if target_path.is_file():
        return True

    endpoints = [normalize_endpoint(ep) for ep in candidate_endpoints if ep]
    if not endpoints:
        return False

    owns_client = client is None
    if owns_client:
        client = httpx.AsyncClient(timeout=HTTP_TIMEOUT_SECONDS)

    try:
        for ep in dict.fromkeys(endpoints):
            url = endpoint_to_url(ep, f"/uploads/thumbs/{safe_name}")
            try:
                resp = await client.get(url)
                if resp.status_code == 200 and resp.content:
                    tmp = target_path.with_suffix(".tmp")
                    tmp.write_bytes(resp.content)
                    os.replace(tmp, target_path)
                    return True
            except httpx.HTTPError:
                continue
    finally:
        if owns_client and client is not None:
            await client.aclose()
    return False


async def save_incoming_message(
    msg: dict[str, Any],
    thumb_b64: Optional[str] = None,
    fallback_endpoints: Optional[list[str]] = None,
    client: Optional[httpx.AsyncClient] = None,
) -> bool:
    """Persist an incoming message if not tombstoned or duplicate; returns True if inserted."""
    msg_uuid = msg.get("uuid")
    if not msg_uuid:
        return False

    normalized_msg = {
        "uuid": str(msg_uuid),
        "timestamp_utc": str(msg.get("timestamp_utc") or utc_now_iso()),
        "sender_name": str(msg.get("sender_name") or "Unknown"),
        "sender_endpoint": normalize_endpoint(str(msg.get("sender_endpoint") or "")),
        "type": "image" if msg.get("type") == "image" else "text",
        "content": str(msg.get("content") or ""),
        "thumb_file": Path(msg["thumb_file"]).name if msg.get("thumb_file") else None,
        "original_file": Path(msg["original_file"]).name if msg.get("original_file") else None,
    }

    async with db_lock:
        db = _read_db_sync()
        if normalized_msg["uuid"] in db["tombstones"]:
            return False
        if any(m.get("uuid") == normalized_msg["uuid"] for m in db["messages"]):
            return False
        db["messages"].append(normalized_msg)
        db["messages"] = _sort_messages(db["messages"])
        _write_db_sync(db)

    if normalized_msg["type"] == "image" and normalized_msg["thumb_file"]:
        thumb_path = THUMBS_DIR / normalized_msg["thumb_file"]
        if thumb_b64 and not thumb_path.is_file():
            try:
                raw_bytes = base64.b64decode(thumb_b64)
                tmp = thumb_path.with_suffix(".tmp")
                tmp.write_bytes(raw_bytes)
                os.replace(tmp, thumb_path)
            except Exception:
                pass
        if not thumb_path.is_file():
            candidates = [normalized_msg["sender_endpoint"]] + (fallback_endpoints or [])
            await download_thumb_if_missing(normalized_msg["thumb_file"], candidates, client=client)

    await ws_manager.broadcast({
        "event": "new_message",
        "message": normalized_msg,
    })
    return True


def _get_other_peers(db: dict[str, Any], exclude_device_key: Optional[str] = None) -> list[dict[str, Any]]:
    my_keys = {u.get("device_key") for u in db["users"]}
    if exclude_device_key:
        my_keys.add(exclude_device_key)
    return [p for p in db["room"]["peers"] if p.get("device_key") not in my_keys]


async def push_payload_to_peers(payload: dict[str, Any], exclude_device_key: Optional[str] = None) -> None:
    """Push a new message or tombstone batch to all known room peers."""
    db = await read_db()
    room_key = db["room"].get("room_key")
    if not room_key:
        return
    peers = _get_other_peers(db, exclude_device_key)
    if not peers:
        return

    body = {**payload, "room_key": room_key}
    async with httpx.AsyncClient(timeout=HTTP_TIMEOUT_SECONDS) as client:
        async def _send(peer: dict[str, Any]) -> None:
            ep = peer.get("endpoint", "")
            dkey = peer.get("device_key", "")
            if not ep:
                return
            try:
                resp = await client.post(endpoint_to_url(ep, "/api/push"), json=body)
                if resp.status_code < 400 and dkey:
                    await _update_peer_online(dkey, True)
            except httpx.HTTPError:
                if dkey:
                    await _update_peer_online(dkey, False)

        await asyncio.gather(*(_send(p) for p in peers), return_exceptions=True)


async def _update_peer_online(device_key: str, is_online: bool) -> None:
    prev = peer_online_status.get(device_key)
    peer_online_status[device_key] = is_online
    if prev is not is_online:
        await ws_manager.broadcast({
            "event": "peer_status",
            "device_key": device_key,
            "online": is_online,
        })


async def create_and_broadcast_message(
    user: dict[str, Any],
    msg_type: str,
    content: str,
    thumb_file: Optional[str] = None,
    original_file: Optional[str] = None,
    thumb_bytes: Optional[bytes] = None,
) -> dict[str, Any]:
    """Create a local message, store in db.json, emit WS event, and push to peers."""
    msg = {
        "uuid": str(uuid.uuid4()),
        "timestamp_utc": utc_now_iso(),
        "sender_name": user["device_name"],
        "sender_endpoint": user["endpoint"],
        "type": msg_type,
        "content": content,
        "thumb_file": thumb_file,
        "original_file": original_file,
    }
    async with db_lock:
        db = _read_db_sync()
        if msg["uuid"] not in db["tombstones"]:
            db["messages"].append(msg)
            db["messages"] = _sort_messages(db["messages"])
            _write_db_sync(db)

    await ws_manager.broadcast({"event": "new_message", "message": msg})

    push_body: dict[str, Any] = {"action": "message", "message": msg}
    if thumb_bytes and len(thumb_bytes) <= MAX_INLINE_THUMB_BYTES:
        push_body["thumb_b64"] = base64.b64encode(thumb_bytes).decode("ascii")

    schedule_background(push_payload_to_peers(push_body, exclude_device_key=user.get("device_key")))
    return msg


# ---------------------------------------------------------------------------
# Gossip & Anti-Entropy Sync Engine (Every 10 Seconds)
# ---------------------------------------------------------------------------

async def run_gossip_and_sync_once() -> None:
    """Perform one round of peer gossip and anti-entropy manifest sync."""
    async with db_lock:
        db = _read_db_sync()
        room_key = db["room"].get("room_key")
        if not room_key:
            return
        now = time.time()
        my_keys = {u.get("device_key") for u in db["users"]}
        for user in db["users"]:
            db["room"]["peers"] = merge_peer_lists(
                db["room"]["peers"],
                [build_peer_entry(user, last_seen=now)],
            )
        _write_db_sync(db)
        peers_snapshot = list(db["room"]["peers"])

    other_peers = [p for p in peers_snapshot if p.get("device_key") not in my_keys]
    if not other_peers:
        return

    my_device_key = next(iter(my_keys), None)

    async with httpx.AsyncClient(timeout=HTTP_TIMEOUT_SECONDS) as client:
        # 1. Gossip with all known peers
        for peer in other_peers:
            ep = peer.get("endpoint", "")
            dkey = peer.get("device_key", "")
            if not ep:
                continue
            try:
                resp = await client.post(
                    endpoint_to_url(ep, "/api/gossip"),
                    json={
                        "room_key": room_key,
                        "peers": peers_snapshot,
                        "sender_device_key": my_device_key,
                    },
                )
                if resp.status_code == 200:
                    if dkey:
                        await _update_peer_online(dkey, True)
                    data = resp.json()
                    remote_peers = data.get("peers", [])
                    if isinstance(remote_peers, list):
                        async with db_lock:
                            db_cur = _read_db_sync()
                            db_cur["room"]["peers"] = merge_peer_lists(
                                db_cur["room"]["peers"], remote_peers
                            )
                            _write_db_sync(db_cur)
                else:
                    if dkey:
                        await _update_peer_online(dkey, False)
            except httpx.HTTPError:
                if dkey:
                    await _update_peer_online(dkey, False)

        # 2. Anti-entropy manifest check against online peers
        db_after_gossip = await read_db()
        active_peers = [
            p for p in _get_other_peers(db_after_gossip)
            if peer_online_status.get(p.get("device_key", ""), False)
        ]

        for peer in active_peers:
            ep = peer.get("endpoint", "")
            if not ep:
                continue
            try:
                manifest_resp = await client.get(
                    endpoint_to_url(ep, "/api/sync/manifest"),
                    params={"room_key": room_key},
                )
                if manifest_resp.status_code != 200:
                    continue
                manifest = manifest_resp.json()
            except (httpx.HTTPError, ValueError):
                continue

            remote_tombs = manifest.get("tombstones", [])
            if isinstance(remote_tombs, list) and remote_tombs:
                await apply_tombstones([str(t) for t in remote_tombs])

            db_local = await read_db()
            local_uuids = {m.get("uuid") for m in db_local["messages"]}
            local_tombs = set(db_local["tombstones"])

            remote_msgs = manifest.get("messages", [])
            if not isinstance(remote_msgs, list):
                continue

            for item in remote_msgs:
                muuid = item.get("uuid") if isinstance(item, dict) else None
                if not muuid or muuid in local_uuids or muuid in local_tombs:
                    continue
                try:
                    msg_resp = await client.get(
                        endpoint_to_url(ep, f"/api/sync/message/{muuid}")
                    )
                    if msg_resp.status_code == 200:
                        msg_data = msg_resp.json()
                        inserted = await save_incoming_message(
                            msg_data,
                            fallback_endpoints=[ep],
                            client=client,
                        )
                        if inserted:
                            local_uuids.add(muuid)
                except (httpx.HTTPError, ValueError):
                    continue

        # 3. Repair any missing local thumbnails for existing image messages
        db_cur = await read_db()
        peer_eps = [p.get("endpoint", "") for p in _get_other_peers(db_cur) if p.get("endpoint")]
        for msg in db_cur["messages"]:
            if msg.get("type") == "image" and msg.get("thumb_file"):
                thumb_path = THUMBS_DIR / Path(msg["thumb_file"]).name
                if not thumb_path.is_file():
                    candidates = [msg.get("sender_endpoint", "")] + peer_eps
                    await download_thumb_if_missing(msg["thumb_file"], candidates, client=client)


async def gossip_and_sync_loop() -> None:
    while True:
        try:
            await run_gossip_and_sync_once()
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            print(f"[SYNC] Error in gossip loop: {exc}")
        await asyncio.sleep(GOSSIP_INTERVAL_SECONDS)


# ---------------------------------------------------------------------------
# Background File Cleanup (Every Hour, > 48 Hours)
# ---------------------------------------------------------------------------

def cleanup_old_files_once(max_age_seconds: int = FILE_MAX_AGE_SECONDS) -> int:
    """Remove uploaded files older than max_age_seconds from originals and thumbs."""
    cutoff = time.time() - max_age_seconds
    removed = 0
    for directory in (ORIGINALS_DIR, THUMBS_DIR):
        if not directory.exists():
            continue
        for entry in directory.iterdir():
            if not entry.is_file():
                continue
            try:
                if entry.stat().st_mtime < cutoff:
                    entry.unlink(missing_ok=True)
                    removed += 1
            except OSError:
                continue
    return removed


async def cleanup_old_files_loop() -> None:
    while True:
        try:
            cleanup_old_files_once()
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            print(f"[CLEANUP] Error in file cleanup loop: {exc}")
        await asyncio.sleep(CLEANUP_INTERVAL_SECONDS)


# ---------------------------------------------------------------------------
# FastAPI Lifespan & App Initialization
# ---------------------------------------------------------------------------

@asynccontextmanager
async def lifespan(_app: FastAPI):
    os.makedirs(ORIGINALS_DIR, exist_ok=True)
    os.makedirs(THUMBS_DIR, exist_ok=True)
    await read_db()
    sync_task = asyncio.create_task(gossip_and_sync_loop())
    cleanup_task = asyncio.create_task(cleanup_old_files_loop())
    try:
        yield
    finally:
        sync_task.cancel()
        cleanup_task.cancel()
        await asyncio.gather(sync_task, cleanup_task, return_exceptions=True)
        for task in list(background_tasks):
            task.cancel()


app = FastAPI(
    title="P2P Mesh Messenger API",
    version="0.2.0",
    lifespan=lifespan,
)

app.mount("/uploads", StaticFiles(directory=str(UPLOADS_DIR)), name="uploads")


# ---------------------------------------------------------------------------
# Embedded Static PWA Assets
# ---------------------------------------------------------------------------

INDEX_HTML = '<!DOCTYPE html>\n<html lang="ru">\n<head>\n  <meta charset="UTF-8" />\n  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no, viewport-fit=cover" />\n  <meta name="theme-color" content="#121212" />\n  <title>MeshChat — P2P Мессенджер</title>\n  <link rel="manifest" href="/manifest.json" />\n  <link rel="icon" type="image/png" sizes="192x192" href="/icon-192.png" />\n  <link rel="apple-touch-icon" href="/icon-192.png" />\n  <style>\n    :root {\n      --bg: #121212;\n      --surface: #1e1e1e;\n      --surface-2: #262626;\n      --border: #2f2f2f;\n      --text: #f1f3f5;\n      --text-muted: #9aa0a6;\n      --accent: #3390ec;\n      --accent-hover: #2a7fd4;\n      --bubble-self: #2b5278;\n      --bubble-peer: #1e1e1e;\n      --danger: #e5534b;\n      --online: #3fb950;\n      --offline: #6e7681;\n      --radius: 16px;\n    }\n\n    * {\n      box-sizing: border-box;\n      -webkit-tap-highlight-color: transparent;\n    }\n\n    html, body {\n      margin: 0;\n      padding: 0;\n      height: 100%;\n      background: var(--bg);\n      color: var(--text);\n      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif;\n      font-size: 16px;\n      line-height: 1.45;\n      overflow: hidden;\n    }\n\n    .hidden {\n      display: none !important;\n    }\n\n    /* ── Auth & Lobby Screens ── */\n    .center-screen {\n      height: 100%;\n      overflow-y: auto;\n      display: flex;\n      align-items: center;\n      justify-content: center;\n      padding: 20px 16px;\n    }\n\n    .card {\n      width: 100%;\n      max-width: 440px;\n      background: var(--surface);\n      border: 1px solid var(--border);\n      border-radius: 20px;\n      padding: 24px 20px;\n      box-shadow: 0 12px 36px rgba(0, 0, 0, 0.45);\n    }\n\n    .brand {\n      display: flex;\n      align-items: center;\n      gap: 12px;\n      margin-bottom: 20px;\n    }\n\n    .brand img {\n      width: 44px;\n      height: 44px;\n      border-radius: 12px;\n    }\n\n    .brand h1 {\n      margin: 0;\n      font-size: 22px;\n      font-weight: 700;\n    }\n\n    .brand p {\n      margin: 2px 0 0;\n      font-size: 13px;\n      color: var(--text-muted);\n    }\n\n    .tabs {\n      display: grid;\n      grid-template-columns: 1fr 1fr;\n      background: var(--bg);\n      border-radius: 12px;\n      padding: 4px;\n      margin-bottom: 18px;\n      gap: 4px;\n    }\n\n    .tab-btn {\n      border: none;\n      background: transparent;\n      color: var(--text-muted);\n      padding: 12px;\n      border-radius: 10px;\n      font-size: 15px;\n      font-weight: 600;\n      cursor: pointer;\n      transition: background 0.15s, color 0.15s;\n    }\n\n    .tab-btn.active {\n      background: var(--accent);\n      color: #fff;\n    }\n\n    .field {\n      margin-bottom: 14px;\n    }\n\n    .field label {\n      display: block;\n      font-size: 13px;\n      font-weight: 600;\n      color: var(--text-muted);\n      margin-bottom: 6px;\n    }\n\n    .field input {\n      width: 100%;\n      padding: 14px;\n      border-radius: 12px;\n      border: 1px solid var(--border);\n      background: var(--bg);\n      color: var(--text);\n      font-size: 16px;\n      outline: none;\n      transition: border-color 0.15s;\n    }\n\n    .field input:focus {\n      border-color: var(--accent);\n    }\n\n    .hint {\n      font-size: 12px;\n      color: var(--text-muted);\n      margin-top: 5px;\n    }\n\n    .btn {\n      width: 100%;\n      min-height: 50px;\n      padding: 13px 16px;\n      border: none;\n      border-radius: 12px;\n      font-size: 16px;\n      font-weight: 600;\n      cursor: pointer;\n      display: inline-flex;\n      align-items: center;\n      justify-content: center;\n      gap: 8px;\n      transition: opacity 0.15s, background 0.15s;\n    }\n\n    .btn:active {\n      opacity: 0.85;\n    }\n\n    .btn-primary {\n      background: var(--accent);\n      color: #fff;\n    }\n\n    .btn-primary:hover {\n      background: var(--accent-hover);\n    }\n\n    .btn-secondary {\n      background: var(--surface-2);\n      color: var(--text);\n      border: 1px solid var(--border);\n    }\n\n    .btn-danger {\n      background: rgba(229, 83, 75, 0.15);\n      color: var(--danger);\n      border: 1px solid rgba(229, 83, 75, 0.35);\n    }\n\n    .btn-sm {\n      width: auto;\n      min-height: 36px;\n      padding: 6px 12px;\n      font-size: 13px;\n      border-radius: 9px;\n    }\n\n    .error-box {\n      background: rgba(229, 83, 75, 0.14);\n      border: 1px solid rgba(229, 83, 75, 0.45);\n      color: #ff9c96;\n      border-radius: 10px;\n      padding: 10px 12px;\n      font-size: 14px;\n      margin-bottom: 14px;\n    }\n\n    .divider {\n      display: flex;\n      align-items: center;\n      gap: 10px;\n      margin: 20px 0;\n      color: var(--text-muted);\n      font-size: 13px;\n    }\n\n    .divider::before,\n    .divider::after {\n      content: "";\n      flex: 1;\n      height: 1px;\n      background: var(--border);\n    }\n\n    .key-box {\n      display: flex;\n      align-items: center;\n      justify-content: space-between;\n      gap: 10px;\n      background: var(--bg);\n      border: 1px solid var(--border);\n      border-radius: 12px;\n      padding: 12px 14px;\n      margin-bottom: 18px;\n    }\n\n    .key-value {\n      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;\n      font-size: 17px;\n      font-weight: 700;\n      letter-spacing: 0.5px;\n      color: var(--accent);\n      word-break: break-all;\n    }\n\n    /* ── Chat Screen ── */\n    .chat-layout {\n      display: flex;\n      flex-direction: column;\n      height: 100%;\n      width: 100%;\n      max-width: 900px;\n      margin: 0 auto;\n      background: var(--bg);\n    }\n\n    .chat-header {\n      flex-shrink: 0;\n      background: var(--surface);\n      border-bottom: 1px solid var(--border);\n      padding: 10px 14px;\n      display: flex;\n      flex-direction: column;\n      gap: 8px;\n    }\n\n    .header-top {\n      display: flex;\n      align-items: center;\n      justify-content: space-between;\n      gap: 8px;\n      flex-wrap: wrap;\n    }\n\n    .room-pill {\n      display: inline-flex;\n      align-items: center;\n      gap: 8px;\n      background: var(--bg);\n      border: 1px solid var(--border);\n      border-radius: 10px;\n      padding: 6px 10px;\n      font-size: 14px;\n      font-weight: 700;\n      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;\n      cursor: pointer;\n    }\n\n    .header-actions {\n      display: flex;\n      align-items: center;\n      gap: 8px;\n    }\n\n    .peers-strip {\n      display: flex;\n      align-items: center;\n      gap: 8px;\n      overflow-x: auto;\n      padding-bottom: 2px;\n      scrollbar-width: none;\n    }\n\n    .peers-strip::-webkit-scrollbar {\n      display: none;\n    }\n\n    .peer-chip {\n      display: inline-flex;\n      align-items: center;\n      gap: 6px;\n      background: var(--surface-2);\n      border: 1px solid var(--border);\n      border-radius: 999px;\n      padding: 4px 10px;\n      font-size: 13px;\n      white-space: nowrap;\n      flex-shrink: 0;\n    }\n\n    .dot {\n      width: 9px;\n      height: 9px;\n      border-radius: 50%;\n      background: var(--offline);\n      flex-shrink: 0;\n    }\n\n    .dot.online {\n      background: var(--online);\n      box-shadow: 0 0 6px rgba(63, 185, 80, 0.7);\n    }\n\n    .messages-feed {\n      flex: 1;\n      overflow-y: auto;\n      padding: 14px 12px;\n      display: flex;\n      flex-direction: column;\n      gap: 10px;\n    }\n\n    .empty-state {\n      margin: auto;\n      text-align: center;\n      color: var(--text-muted);\n      font-size: 15px;\n      padding: 20px;\n    }\n\n    .msg-row {\n      display: flex;\n      flex-direction: column;\n      max-width: 84%;\n      align-self: flex-start;\n    }\n\n    .msg-row.self {\n      align-self: flex-end;\n    }\n\n    .msg-bubble {\n      background: var(--bubble-peer);\n      border: 1px solid var(--border);\n      border-radius: var(--radius);\n      border-bottom-left-radius: 4px;\n      padding: 10px 13px;\n      word-wrap: break-word;\n      overflow-wrap: anywhere;\n    }\n\n    .msg-row.self .msg-bubble {\n      background: var(--bubble-self);\n      border-color: #366593;\n      border-bottom-left-radius: var(--radius);\n      border-bottom-right-radius: 4px;\n    }\n\n    .msg-meta {\n      display: flex;\n      align-items: center;\n      justify-content: space-between;\n      gap: 12px;\n      font-size: 12px;\n      color: var(--text-muted);\n      margin-bottom: 4px;\n    }\n\n    .msg-row.self .msg-meta {\n      color: #b7d3ef;\n    }\n\n    .msg-sender {\n      font-weight: 700;\n      color: var(--accent);\n    }\n\n    .msg-row.self .msg-sender {\n      color: #8cc4ff;\n    }\n\n    .msg-text {\n      font-size: 16px;\n      white-space: pre-wrap;\n      margin: 0;\n    }\n\n    .msg-image-wrap {\n      display: flex;\n      flex-direction: column;\n      gap: 8px;\n      margin-top: 4px;\n    }\n\n    .msg-thumb {\n      max-width: 100%;\n      max-height: 280px;\n      border-radius: 12px;\n      object-fit: cover;\n      cursor: pointer;\n      background: #0d0d0d;\n      display: block;\n    }\n\n    .msg-footer {\n      display: flex;\n      align-items: center;\n      justify-content: flex-end;\n      gap: 8px;\n      margin-top: 8px;\n    }\n\n    .copy-btn, .download-btn {\n      border: 1px solid rgba(255, 255, 255, 0.16);\n      background: rgba(0, 0, 0, 0.25);\n      color: var(--text);\n      border-radius: 8px;\n      padding: 6px 11px;\n      font-size: 13px;\n      font-weight: 600;\n      cursor: pointer;\n      text-decoration: none;\n      display: inline-flex;\n      align-items: center;\n      gap: 5px;\n    }\n\n    .download-btn {\n      background: rgba(51, 144, 236, 0.22);\n      border-color: rgba(51, 144, 236, 0.5);\n      color: #9ed0ff;\n    }\n\n    /* ── Attachment Preview Bar & Composer ── */\n    .attach-preview {\n      flex-shrink: 0;\n      background: var(--surface-2);\n      border-top: 1px solid var(--border);\n      padding: 8px 12px;\n      display: flex;\n      align-items: center;\n      justify-content: space-between;\n      gap: 10px;\n    }\n\n    .attach-info {\n      display: flex;\n      align-items: center;\n      gap: 10px;\n      min-width: 0;\n    }\n\n    .attach-info img {\n      width: 48px;\n      height: 48px;\n      border-radius: 8px;\n      object-fit: cover;\n      flex-shrink: 0;\n    }\n\n    .attach-name {\n      font-size: 13px;\n      color: var(--text);\n      overflow: hidden;\n      text-overflow: ellipsis;\n      white-space: nowrap;\n    }\n\n    .composer {\n      flex-shrink: 0;\n      background: var(--surface);\n      border-top: 1px solid var(--border);\n      padding: 10px 12px calc(10px + env(safe-area-inset-bottom));\n      display: flex;\n      align-items: flex-end;\n      gap: 8px;\n    }\n\n    .icon-btn {\n      width: 48px;\n      height: 48px;\n      border-radius: 14px;\n      border: 1px solid var(--border);\n      background: var(--surface-2);\n      color: var(--text);\n      font-size: 22px;\n      cursor: pointer;\n      display: inline-flex;\n      align-items: center;\n      justify-content: center;\n      flex-shrink: 0;\n    }\n\n    .send-btn {\n      background: var(--accent);\n      border-color: var(--accent);\n      color: #fff;\n    }\n\n    .send-btn:disabled {\n      opacity: 0.5;\n      cursor: not-allowed;\n    }\n\n    .composer textarea {\n      flex: 1;\n      min-height: 48px;\n      max-height: 130px;\n      padding: 12px 14px;\n      border-radius: 14px;\n      border: 1px solid var(--border);\n      background: var(--bg);\n      color: var(--text);\n      font-family: inherit;\n      font-size: 16px;\n      resize: none;\n      outline: none;\n    }\n\n    .composer textarea:focus {\n      border-color: var(--accent);\n    }\n\n    /* ── Lightbox Modal ── */\n    .lightbox {\n      position: fixed;\n      inset: 0;\n      background: rgba(0, 0, 0, 0.92);\n      display: flex;\n      flex-direction: column;\n      align-items: center;\n      justify-content: center;\n      z-index: 1000;\n      padding: 16px;\n      gap: 14px;\n    }\n\n    .lightbox img {\n      max-width: 100%;\n      max-height: 78vh;\n      border-radius: 10px;\n      object-fit: contain;\n    }\n\n    .lightbox-bar {\n      display: flex;\n      gap: 12px;\n    }\n\n    /* ── Toast ── */\n    .toast {\n      position: fixed;\n      top: 16px;\n      left: 50%;\n      transform: translateX(-50%);\n      background: #2b2b2b;\n      color: #fff;\n      border: 1px solid var(--border);\n      padding: 10px 16px;\n      border-radius: 999px;\n      font-size: 14px;\n      font-weight: 600;\n      z-index: 2000;\n      box-shadow: 0 8px 24px rgba(0, 0, 0, 0.5);\n    }\n  </style>\n</head>\n<body>\n\n  <!-- Toast notification -->\n  <div id="toast" class="toast hidden"></div>\n\n  <!-- SCREEN 1: AUTH -->\n  <section id="screen-auth" class="center-screen">\n    <div class="card">\n      <div class="brand">\n        <img src="/icon-192.png" alt="MeshChat" />\n        <div>\n          <h1>MeshChat</h1>\n          <p>Децентрализованный P2P мессенджер</p>\n        </div>\n      </div>\n\n      <div class="tabs">\n        <button id="tab-login" class="tab-btn active" type="button">Вход</button>\n        <button id="tab-register" class="tab-btn" type="button">Регистрация</button>\n      </div>\n\n      <div id="auth-error" class="error-box hidden"></div>\n\n      <form id="auth-form">\n        <div class="field">\n          <label for="auth-login">Логин</label>\n          <input id="auth-login" type="text" autocomplete="username" placeholder="например, alex" required />\n        </div>\n\n        <div class="field">\n          <label for="auth-password">Пароль</label>\n          <input id="auth-password" type="password" autocomplete="current-password" placeholder="••••••••" required />\n        </div>\n\n        <div id="auth-device-group" class="field hidden">\n          <label for="auth-device-name">Имя устройства</label>\n          <input id="auth-device-name" type="text" placeholder="например, S22 или ПК" />\n        </div>\n\n        <div id="auth-endpoint-group" class="field hidden">\n          <label for="auth-endpoint">Ваш Endpoint (IP:Port)</label>\n          <input id="auth-endpoint" type="text" placeholder="100.x.y.z:8000" />\n          <div id="ip-hint" class="hint">Определяем Tailscale IP...</div>\n        </div>\n\n        <button id="auth-submit" class="btn btn-primary" type="submit">Войти</button>\n      </form>\n    </div>\n  </section>\n\n  <!-- SCREEN 2: LOBBY -->\n  <section id="screen-lobby" class="center-screen hidden">\n    <div class="card">\n      <div class="brand">\n        <img src="/icon-192.png" alt="MeshChat" />\n        <div>\n          <h1>Лобби сети</h1>\n          <p id="lobby-user-label"></p>\n        </div>\n      </div>\n\n      <div id="lobby-error" class="error-box hidden"></div>\n\n      <div class="field">\n        <label>Ваш Device Key</label>\n        <div class="key-box">\n          <span id="lobby-device-key" class="key-value">DEV-XXXXXX</span>\n          <button id="btn-copy-devkey" class="btn btn-secondary btn-sm" type="button">Копировать</button>\n        </div>\n      </div>\n\n      <button id="btn-create-room" class="btn btn-primary" type="button">Создать новую комнату</button>\n\n      <div class="divider">или подключитесь к существующей</div>\n\n      <form id="join-form">\n        <div class="field">\n          <label for="join-room-key">Room Key</label>\n          <input id="join-room-key" type="text" placeholder="ROOM-XXXX-XXXX" required />\n        </div>\n        <div class="field">\n          <label for="join-peer-endpoint">IP:Port активного пира</label>\n          <input id="join-peer-endpoint" type="text" placeholder="100.x.y.z:8000" required />\n        </div>\n        <button class="btn btn-secondary" type="submit">Подключиться к комнате</button>\n      </form>\n\n      <div style="margin-top: 16px; text-align: center;">\n        <button id="btn-lobby-logout" class="btn btn-danger btn-sm" type="button">Выйти из аккаунта</button>\n      </div>\n    </div>\n  </section>\n\n  <!-- SCREEN 3: CHAT -->\n  <section id="screen-chat" class="chat-layout hidden">\n    <header class="chat-header">\n      <div class="header-top">\n        <button id="btn-copy-roomkey" class="room-pill" type="button" title="Нажмите, чтобы скопировать Room Key">\n          <span id="chat-room-key">ROOM-XXXX-XXXX</span>\n          <span style="font-size:12px; color:var(--text-muted);">📋</span>\n        </button>\n        <div class="header-actions">\n          <button id="btn-clear-chat" class="btn btn-danger btn-sm" type="button">Очистить чат</button>\n          <button id="btn-chat-logout" class="btn btn-secondary btn-sm" type="button">Выйти</button>\n        </div>\n      </div>\n      <div id="peers-strip" class="peers-strip"></div>\n    </header>\n\n    <main id="messages-feed" class="messages-feed">\n      <div class="empty-state">Сообщений пока нет. Напишите что-нибудь или отправьте фото!</div>\n    </main>\n\n    <div id="attach-preview" class="attach-preview hidden">\n      <div class="attach-info">\n        <img id="attach-preview-img" src="" alt="Предпросмотр" />\n        <span id="attach-preview-name" class="attach-name"></span>\n      </div>\n      <button id="btn-cancel-attach" class="btn btn-secondary btn-sm" type="button">Убрать</button>\n    </div>\n\n    <form id="composer-form" class="composer">\n      <input id="file-input" type="file" accept="image/*" class="hidden" />\n      <button id="btn-pick-photo" class="icon-btn" type="button" title="Выбрать фото">📷</button>\n      <textarea id="msg-input" rows="1" placeholder="Сообщение..."></textarea>\n      <button id="btn-send" class="icon-btn send-btn" type="submit" title="Отправить">➤</button>\n    </form>\n  </section>\n\n  <!-- LIGHTBOX FOR FULLSCREEN THUMB VIEW -->\n  <div id="lightbox" class="lightbox hidden">\n    <img id="lightbox-img" src="" alt="Просмотр фото" />\n    <div class="lightbox-bar">\n      <a id="lightbox-download" class="btn btn-primary btn-sm" href="#" target="_blank" rel="noopener">Скачать оригинал</a>\n      <button id="lightbox-close" class="btn btn-secondary btn-sm" type="button">Закрыть</button>\n    </div>\n  </div>\n\n  <script>\n    (() => {\n      const STORAGE_KEY = "meshchat_session_v1";\n\n      const state = {\n        mode: "login",\n        token: null,\n        user: null,\n        roomKey: null,\n        peers: [],\n        messages: [],\n        seenUuids: new Set(),\n        ws: null,\n        wsReconnectTimer: null,\n        pendingImage: null, // { originalFile, thumbBlob, previewUrl }\n        suggestedEndpoint: "",\n      };\n\n      // Elements\n      const el = {\n        toast: document.getElementById("toast"),\n        screenAuth: document.getElementById("screen-auth"),\n        screenLobby: document.getElementById("screen-lobby"),\n        screenChat: document.getElementById("screen-chat"),\n\n        tabLogin: document.getElementById("tab-login"),\n        tabRegister: document.getElementById("tab-register"),\n        authForm: document.getElementById("auth-form"),\n        authError: document.getElementById("auth-error"),\n        authLogin: document.getElementById("auth-login"),\n        authPassword: document.getElementById("auth-password"),\n        authDeviceGroup: document.getElementById("auth-device-group"),\n        authDeviceName: document.getElementById("auth-device-name"),\n        authEndpointGroup: document.getElementById("auth-endpoint-group"),\n        authEndpoint: document.getElementById("auth-endpoint"),\n        ipHint: document.getElementById("ip-hint"),\n        authSubmit: document.getElementById("auth-submit"),\n\n        lobbyError: document.getElementById("lobby-error"),\n        lobbyUserLabel: document.getElementById("lobby-user-label"),\n        lobbyDeviceKey: document.getElementById("lobby-device-key"),\n        btnCopyDevKey: document.getElementById("btn-copy-devkey"),\n        btnCreateRoom: document.getElementById("btn-create-room"),\n        joinForm: document.getElementById("join-form"),\n        joinRoomKey: document.getElementById("join-room-key"),\n        joinPeerEndpoint: document.getElementById("join-peer-endpoint"),\n        btnLobbyLogout: document.getElementById("btn-lobby-logout"),\n\n        chatRoomKey: document.getElementById("chat-room-key"),\n        btnCopyRoomKey: document.getElementById("btn-copy-roomkey"),\n        btnClearChat: document.getElementById("btn-clear-chat"),\n        btnChatLogout: document.getElementById("btn-chat-logout"),\n        peersStrip: document.getElementById("peers-strip"),\n        messagesFeed: document.getElementById("messages-feed"),\n\n        attachPreview: document.getElementById("attach-preview"),\n        attachPreviewImg: document.getElementById("attach-preview-img"),\n        attachPreviewName: document.getElementById("attach-preview-name"),\n        btnCancelAttach: document.getElementById("btn-cancel-attach"),\n\n        composerForm: document.getElementById("composer-form"),\n        fileInput: document.getElementById("file-input"),\n        btnPickPhoto: document.getElementById("btn-pick-photo"),\n        msgInput: document.getElementById("msg-input"),\n        btnSend: document.getElementById("btn-send"),\n\n        lightbox: document.getElementById("lightbox"),\n        lightboxImg: document.getElementById("lightbox-img"),\n        lightboxDownload: document.getElementById("lightbox-download"),\n        lightboxClose: document.getElementById("lightbox-close"),\n      };\n\n      // ── Utilities ──\n      let toastTimer = null;\n      function showToast(text) {\n        el.toast.textContent = text;\n        el.toast.classList.remove("hidden");\n        clearTimeout(toastTimer);\n        toastTimer = setTimeout(() => el.toast.classList.add("hidden"), 2400);\n      }\n\n      async function copyText(text) {\n        try {\n          await navigator.clipboard.writeText(text);\n          return true;\n        } catch {\n          const tmp = document.createElement("textarea");\n          tmp.value = text;\n          tmp.style.position = "fixed";\n          tmp.style.opacity = "0";\n          document.body.appendChild(tmp);\n          tmp.select();\n          let ok = false;\n          try {\n            ok = document.execCommand("copy");\n          } catch {}\n          tmp.remove();\n          return ok;\n        }\n      }\n\n      function saveSession() {\n        if (!state.token || !state.user) return;\n        localStorage.setItem(STORAGE_KEY, JSON.stringify({\n          token: state.token,\n          user: state.user,\n        }));\n      }\n\n      function loadSession() {\n        try {\n          const raw = localStorage.getItem(STORAGE_KEY);\n          if (!raw) return null;\n          return JSON.parse(raw);\n        } catch {\n          return null;\n        }\n      }\n\n      function clearSession() {\n        localStorage.removeItem(STORAGE_KEY);\n        state.token = null;\n        state.user = null;\n        state.roomKey = null;\n        state.peers = [];\n        state.messages = [];\n        state.seenUuids.clear();\n        disconnectWs();\n      }\n\n      async function apiFetch(url, options = {}) {\n        const headers = new Headers(options.headers || {});\n        if (state.token) {\n          headers.set("Authorization", `Bearer ${state.token}`);\n        }\n        const resp = await fetch(url, { ...options, headers });\n        if (resp.status === 401) {\n          clearSession();\n          showScreen("auth");\n          throw new Error("Сессия истекла, выполните вход заново");\n        }\n        let data = null;\n        const ct = resp.headers.get("content-type") || "";\n        if (ct.includes("application/json")) {\n          data = await resp.json();\n        }\n        if (!resp.ok) {\n          const detail = data && data.detail ? data.detail : `Ошибка ${resp.status}`;\n          throw new Error(detail);\n        }\n        return data;\n      }\n\n      function showScreen(name) {\n        el.screenAuth.classList.toggle("hidden", name !== "auth");\n        el.screenLobby.classList.toggle("hidden", name !== "lobby");\n        el.screenChat.classList.toggle("hidden", name !== "chat");\n      }\n\n      function formatLocalTime(isoUtc) {\n        if (!isoUtc) return "";\n        const d = new Date(isoUtc);\n        if (Number.isNaN(d.getTime())) return "";\n        return d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });\n      }\n\n      function normalizeHttpEndpoint(ep) {\n        const clean = String(ep || "").trim().replace(/\\/+$/, "");\n        if (!clean) return "";\n        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean;\n        return `http://${clean}`;\n      }\n\n      // ── Auth Screen ──\n      function setAuthMode(mode) {\n        state.mode = mode;\n        const isReg = mode === "register";\n        el.tabLogin.classList.toggle("active", !isReg);\n        el.tabRegister.classList.toggle("active", isReg);\n        el.authDeviceGroup.classList.toggle("hidden", !isReg);\n        el.authEndpointGroup.classList.toggle("hidden", !isReg);\n        el.authDeviceName.required = isReg;\n        el.authEndpoint.required = isReg;\n        el.authSubmit.textContent = isReg ? "Создать аккаунт" : "Войти";\n        el.authError.classList.add("hidden");\n      }\n\n      async function loadTailscaleHint() {\n        try {\n          const data = await fetch("/api/system/tailscale-ip").then(r => r.json());\n          if (data.tailscale_ip) {\n            state.suggestedEndpoint = `${data.tailscale_ip}:8000`;\n            el.ipHint.textContent = `Обнаружен Tailscale IP: ${data.tailscale_ip}`;\n          } else if (data.suggested_endpoint) {\n            state.suggestedEndpoint = data.suggested_endpoint;\n            el.ipHint.textContent = `Tailscale IP не найден, предложен локальный: ${data.suggested_endpoint}`;\n          } else {\n            el.ipHint.textContent = "Введите IP:8000 вашего устройства в Tailscale или локальной сети";\n          }\n          if (state.suggestedEndpoint && !el.authEndpoint.value) {\n            el.authEndpoint.value = state.suggestedEndpoint;\n          }\n        } catch {\n          el.ipHint.textContent = "Введите ваш IP:8000 вручную";\n        }\n      }\n\n      el.tabLogin.addEventListener("click", () => setAuthMode("login"));\n      el.tabRegister.addEventListener("click", () => setAuthMode("register"));\n\n      el.authForm.addEventListener("submit", async (e) => {\n        e.preventDefault();\n        el.authError.classList.add("hidden");\n        const login = el.authLogin.value.trim();\n        const password = el.authPassword.value;\n        if (!login || !password) return;\n\n        el.authSubmit.disabled = true;\n        try {\n          const url = state.mode === "register" ? "/api/auth/register" : "/api/auth/login";\n          const payload = state.mode === "register"\n            ? {\n                login,\n                password,\n                device_name: el.authDeviceName.value.trim(),\n                endpoint: el.authEndpoint.value.trim(),\n              }\n            : { login, password };\n\n          const data = await fetch(url, {\n            method: "POST",\n            headers: { "Content-Type": "application/json" },\n            body: JSON.stringify(payload),\n          }).then(async (r) => {\n            const json = await r.json().catch(() => ({}));\n            if (!r.ok) throw new Error(json.detail || `Ошибка ${r.status}`);\n            return json;\n          });\n\n          state.token = data.token;\n          state.user = data.user;\n          saveSession();\n          await routeAfterAuth();\n        } catch (err) {\n          el.authError.textContent = err.message;\n          el.authError.classList.remove("hidden");\n        } finally {\n          el.authSubmit.disabled = false;\n        }\n      });\n\n      // ── Lobby Screen ──\n      async function routeAfterAuth() {\n        try {\n          const status = await apiFetch("/api/room/status");\n          if (status.room_key) {\n            state.roomKey = status.room_key;\n            state.peers = status.peers || [];\n            await enterChat();\n          } else {\n            enterLobby();\n          }\n        } catch {\n          enterLobby();\n        }\n      }\n\n      function enterLobby() {\n        disconnectWs();\n        el.lobbyError.classList.add("hidden");\n        el.lobbyUserLabel.textContent = `${state.user.device_name} • ${state.user.endpoint}`;\n        el.lobbyDeviceKey.textContent = state.user.device_key;\n        showScreen("lobby");\n      }\n\n      el.btnCopyDevKey.addEventListener("click", async () => {\n        if (await copyText(state.user.device_key)) {\n          showToast("Device Key скопирован");\n        }\n      });\n\n      el.btnCreateRoom.addEventListener("click", async () => {\n        el.lobbyError.classList.add("hidden");\n        el.btnCreateRoom.disabled = true;\n        try {\n          const data = await apiFetch("/api/room/create", { method: "POST" });\n          state.roomKey = data.room_key;\n          state.peers = (data.peers || []).map(p => ({\n            ...p,\n            is_self: p.device_key === state.user.device_key,\n            online: true,\n          }));\n          await enterChat();\n        } catch (err) {\n          el.lobbyError.textContent = err.message;\n          el.lobbyError.classList.remove("hidden");\n        } finally {\n          el.btnCreateRoom.disabled = false;\n        }\n      });\n\n      el.joinForm.addEventListener("submit", async (e) => {\n        e.preventDefault();\n        el.lobbyError.classList.add("hidden");\n        const room_key = el.joinRoomKey.value.trim();\n        const peer_endpoint = el.joinPeerEndpoint.value.trim();\n        if (!room_key || !peer_endpoint) return;\n\n        try {\n          const data = await apiFetch("/api/room/join", {\n            method: "POST",\n            headers: { "Content-Type": "application/json" },\n            body: JSON.stringify({ room_key, peer_endpoint }),\n          });\n          state.roomKey = data.room_key;\n          state.peers = data.peers || [];\n          await enterChat();\n        } catch (err) {\n          el.lobbyError.textContent = err.message;\n          el.lobbyError.classList.remove("hidden");\n        }\n      });\n\n      function handleLogout() {\n        clearSession();\n        showScreen("auth");\n      }\n\n      el.btnLobbyLogout.addEventListener("click", handleLogout);\n      el.btnChatLogout.addEventListener("click", handleLogout);\n\n      // ── Chat Screen ──\n      async function enterChat() {\n        showScreen("chat");\n        el.chatRoomKey.textContent = state.roomKey || "—";\n        renderPeers();\n        await loadRoomStatus();\n        await loadMessages();\n        connectWs();\n        handleSharedRedirectFlag();\n      }\n\n      async function loadRoomStatus() {\n        try {\n          const data = await apiFetch("/api/room/status");\n          state.roomKey = data.room_key;\n          state.peers = data.peers || [];\n          el.chatRoomKey.textContent = state.roomKey || "—";\n          renderPeers();\n        } catch {}\n      }\n\n      function renderPeers() {\n        el.peersStrip.innerHTML = "";\n        for (const peer of state.peers) {\n          const chip = document.createElement("div");\n          chip.className = "peer-chip";\n\n          const dot = document.createElement("span");\n          const isSelf = peer.is_self || (state.user && peer.device_key === state.user.device_key);\n          dot.className = "dot" + (isSelf || peer.online ? " online" : "");\n\n          const label = document.createElement("span");\n          label.textContent = isSelf ? `${peer.device_name} (Вы)` : peer.device_name;\n\n          chip.append(dot, label);\n          el.peersStrip.appendChild(chip);\n        }\n      }\n\n      async function loadMessages() {\n        try {\n          const data = await apiFetch("/api/messages");\n          state.messages = [];\n          state.seenUuids.clear();\n          el.messagesFeed.innerHTML = "";\n          for (const msg of data.messages || []) {\n            appendMessageToFeed(msg, false);\n          }\n          if (state.messages.length === 0) {\n            showEmptyFeed();\n          } else {\n            scrollToBottom();\n          }\n        } catch (err) {\n          showToast(err.message);\n        }\n      }\n\n      function showEmptyFeed() {\n        el.messagesFeed.innerHTML = "";\n        const empty = document.createElement("div");\n        empty.className = "empty-state";\n        empty.textContent = "Сообщений пока нет. Напишите что-нибудь или отправьте фото!";\n        el.messagesFeed.appendChild(empty);\n      }\n\n      function scrollToBottom() {\n        el.messagesFeed.scrollTop = el.messagesFeed.scrollHeight;\n      }\n\n      function appendMessageToFeed(msg, autoScroll = true) {\n        if (!msg || !msg.uuid || state.seenUuids.has(msg.uuid)) return;\n        state.seenUuids.add(msg.uuid);\n        state.messages.push(msg);\n\n        const emptyEl = el.messagesFeed.querySelector(".empty-state");\n        if (emptyEl) emptyEl.remove();\n\n        const isSelf = state.user && msg.sender_endpoint === state.user.endpoint;\n\n        const row = document.createElement("div");\n        row.className = "msg-row" + (isSelf ? " self" : "");\n        row.dataset.uuid = msg.uuid;\n\n        const bubble = document.createElement("div");\n        bubble.className = "msg-bubble";\n\n        const meta = document.createElement("div");\n        meta.className = "msg-meta";\n\n        const sender = document.createElement("span");\n        sender.className = "msg-sender";\n        sender.textContent = msg.sender_name || "Устройство";\n\n        const timeEl = document.createElement("span");\n        timeEl.textContent = formatLocalTime(msg.timestamp_utc);\n\n        meta.append(sender, timeEl);\n        bubble.appendChild(meta);\n\n        if (msg.type === "image") {\n          const wrap = document.createElement("div");\n          wrap.className = "msg-image-wrap";\n\n          const thumbUrl = msg.thumb_file ? `/uploads/thumbs/${encodeURIComponent(msg.thumb_file)}` : "";\n          const senderBase = normalizeHttpEndpoint(msg.sender_endpoint);\n          const originalUrl = (senderBase && msg.original_file)\n            ? `${senderBase}/api/original/${encodeURIComponent(msg.original_file)}`\n            : (msg.original_file ? `/api/original/${encodeURIComponent(msg.original_file)}` : "#");\n\n          if (thumbUrl) {\n            const img = document.createElement("img");\n            img.className = "msg-thumb";\n            img.src = thumbUrl;\n            img.alt = msg.content || "Фото";\n            img.loading = "lazy";\n            img.addEventListener("click", () => openLightbox(thumbUrl, originalUrl, msg.original_file));\n            wrap.appendChild(img);\n          }\n\n          if (msg.content) {\n            const caption = document.createElement("p");\n            caption.className = "msg-text";\n            caption.textContent = msg.content;\n            wrap.appendChild(caption);\n          }\n\n          bubble.appendChild(wrap);\n\n          const footer = document.createElement("div");\n          footer.className = "msg-footer";\n\n          if (msg.original_file) {\n            const dlBtn = document.createElement("a");\n            dlBtn.className = "download-btn";\n            dlBtn.href = originalUrl;\n            dlBtn.download = msg.original_file;\n            dlBtn.target = "_blank";\n            dlBtn.rel = "noopener";\n            dlBtn.textContent = "⬇ Скачать оригинал";\n            footer.appendChild(dlBtn);\n          }\n          bubble.appendChild(footer);\n        } else {\n          const textP = document.createElement("p");\n          textP.className = "msg-text";\n          textP.textContent = msg.content || "";\n          bubble.appendChild(textP);\n\n          const footer = document.createElement("div");\n          footer.className = "msg-footer";\n\n          const copyBtn = document.createElement("button");\n          copyBtn.type = "button";\n          copyBtn.className = "copy-btn";\n          copyBtn.textContent = "Копировать";\n          copyBtn.addEventListener("click", async () => {\n            if (await copyText(msg.content || "")) {\n              copyBtn.textContent = "Скопировано ✓";\n              setTimeout(() => {\n                copyBtn.textContent = "Копировать";\n              }, 1500);\n            }\n          });\n          footer.appendChild(copyBtn);\n          bubble.appendChild(footer);\n        }\n\n        row.appendChild(bubble);\n        el.messagesFeed.appendChild(row);\n        if (autoScroll) scrollToBottom();\n      }\n\n      // ── Lightbox ──\n      function openLightbox(thumbUrl, originalUrl, filename) {\n        el.lightboxImg.src = thumbUrl;\n        el.lightboxDownload.href = originalUrl;\n        if (filename) el.lightboxDownload.download = filename;\n        el.lightbox.classList.remove("hidden");\n      }\n\n      el.lightboxClose.addEventListener("click", () => el.lightbox.classList.add("hidden"));\n      el.lightbox.addEventListener("click", (e) => {\n        if (e.target === el.lightbox) el.lightbox.classList.add("hidden");\n      });\n\n      // ── Room Controls ──\n      el.btnCopyRoomKey.addEventListener("click", async () => {\n        if (state.roomKey && await copyText(state.roomKey)) {\n          showToast("Room Key скопирован");\n        }\n      });\n\n      el.btnClearChat.addEventListener("click", async () => {\n        if (!confirm("Очистить всю историю чата на всех устройствах?")) return;\n        try {\n          await apiFetch("/api/chat/clear", { method: "POST" });\n          state.messages = [];\n          state.seenUuids.clear();\n          showEmptyFeed();\n          showToast("Чат очищен");\n        } catch (err) {\n          showToast(err.message);\n        }\n      });\n\n      // ── WebSocket ──\n      function connectWs() {\n        disconnectWs();\n        const proto = location.protocol === "https:" ? "wss:" : "ws:";\n        const ws = new WebSocket(`${proto}//${location.host}/ws`);\n        state.ws = ws;\n\n        let pingTimer = null;\n        ws.onopen = () => {\n          pingTimer = setInterval(() => {\n            if (ws.readyState === WebSocket.OPEN) ws.send("ping");\n          }, 25000);\n        };\n\n        ws.onmessage = (event) => {\n          if (event.data === "pong") return;\n          let payload;\n          try {\n            payload = JSON.parse(event.data);\n          } catch {\n            return;\n          }\n\n          if (payload.event === "new_message" && payload.message) {\n            appendMessageToFeed(payload.message, true);\n          } else if (payload.event === "chat_cleared") {\n            const tombs = new Set(payload.tombstones || []);\n            state.messages = state.messages.filter(m => !tombs.has(m.uuid));\n            state.seenUuids = new Set(state.messages.map(m => m.uuid));\n            el.messagesFeed.querySelectorAll(".msg-row").forEach(node => {\n              if (tombs.has(node.dataset.uuid)) node.remove();\n            });\n            if (state.messages.length === 0) showEmptyFeed();\n          } else if (payload.event === "peer_status") {\n            let found = false;\n            state.peers = state.peers.map(p => {\n              if (p.device_key === payload.device_key) {\n                found = true;\n                return { ...p, online: Boolean(payload.online) };\n              }\n              return p;\n            });\n            if (found) renderPeers();\n            else loadRoomStatus();\n          } else if (payload.event === "room_updated") {\n            state.roomKey = payload.room_key;\n            el.chatRoomKey.textContent = state.roomKey || "—";\n            loadRoomStatus();\n          } else if (payload.event === "connected" && payload.peer_status) {\n            state.peers = state.peers.map(p => ({\n              ...p,\n              online: p.is_self || Boolean(payload.peer_status[p.device_key]),\n            }));\n            renderPeers();\n          }\n        };\n\n        ws.onclose = () => {\n          clearInterval(pingTimer);\n          if (state.token && state.roomKey) {\n            state.wsReconnectTimer = setTimeout(connectWs, 3000);\n          }\n        };\n      }\n\n      function disconnectWs() {\n        clearTimeout(state.wsReconnectTimer);\n        if (state.ws) {\n          state.ws.onclose = null;\n          state.ws.close();\n          state.ws = null;\n        }\n      }\n\n      // ── HTML5 Canvas Image Compression & Sending ──\n      async function compressThumbnail(file, maxSide = 400, quality = 0.6) {\n        const imgUrl = URL.createObjectURL(file);\n        try {\n          const img = await new Promise((resolve, reject) => {\n            const image = new Image();\n            image.onload = () => resolve(image);\n            image.onerror = reject;\n            image.src = imgUrl;\n          });\n          const scale = Math.min(1, maxSide / Math.max(img.width, img.height));\n          const targetW = Math.max(1, Math.round(img.width * scale));\n          const targetH = Math.max(1, Math.round(img.height * scale));\n\n          const canvas = document.createElement("canvas");\n          canvas.width = targetW;\n          canvas.height = targetH;\n          const ctx = canvas.getContext("2d");\n          ctx.drawImage(img, 0, 0, targetW, targetH);\n\n          const blob = await new Promise((resolve) =>\n            canvas.toBlob(resolve, "image/jpeg", quality)\n          );\n          return blob || file;\n        } finally {\n          URL.revokeObjectURL(imgUrl);\n        }\n      }\n\n      function clearPendingImage() {\n        if (state.pendingImage && state.pendingImage.previewUrl) {\n          URL.revokeObjectURL(state.pendingImage.previewUrl);\n        }\n        state.pendingImage = null;\n        el.fileInput.value = "";\n        el.attachPreview.classList.add("hidden");\n      }\n\n      el.btnPickPhoto.addEventListener("click", () => el.fileInput.click());\n\n      el.fileInput.addEventListener("change", async () => {\n        const file = el.fileInput.files && el.fileInput.files[0];\n        if (!file) return;\n        try {\n          const thumbBlob = await compressThumbnail(file, 400, 0.6);\n          const previewUrl = URL.createObjectURL(thumbBlob);\n          clearPendingImage();\n          state.pendingImage = { originalFile: file, thumbBlob, previewUrl };\n          el.attachPreviewImg.src = previewUrl;\n          el.attachPreviewName.textContent = `${file.name} (превью ${Math.round(thumbBlob.size / 1024)} КБ)`;\n          el.attachPreview.classList.remove("hidden");\n          el.msgInput.focus();\n        } catch {\n          showToast("Не удалось обработать изображение");\n        }\n      });\n\n      el.btnCancelAttach.addEventListener("click", clearPendingImage);\n\n      el.msgInput.addEventListener("keydown", (e) => {\n        if (e.key === "Enter" && !e.shiftKey) {\n          e.preventDefault();\n          el.composerForm.requestSubmit();\n        }\n      });\n\n      el.composerForm.addEventListener("submit", async (e) => {\n        e.preventDefault();\n        const text = el.msgInput.value.trim();\n        if (!text && !state.pendingImage) return;\n\n        el.btnSend.disabled = true;\n        try {\n          if (state.pendingImage) {\n            const form = new FormData();\n            form.append("original", state.pendingImage.originalFile, state.pendingImage.originalFile.name);\n            form.append("thumb", state.pendingImage.thumbBlob, "thumb.jpg");\n            form.append("content", text);\n            const res = await apiFetch("/api/send/image", {\n              method: "POST",\n              body: form,\n            });\n            if (res && res.message) appendMessageToFeed(res.message, true);\n            clearPendingImage();\n            el.msgInput.value = "";\n          } else {\n            const res = await apiFetch("/api/send/text", {\n              method: "POST",\n              headers: { "Content-Type": "application/json" },\n              body: JSON.stringify({ content: text }),\n            });\n            if (res && res.message) appendMessageToFeed(res.message, true);\n            el.msgInput.value = "";\n          }\n        } catch (err) {\n          showToast(err.message);\n        } finally {\n          el.btnSend.disabled = false;\n        }\n      });\n\n      // ── Share Target Redirect Handling (?shared=1) ──\n      function handleSharedRedirectFlag() {\n        const params = new URLSearchParams(location.search);\n        if (params.get("shared") === "1") {\n          showToast("Получено через «Поделиться» ✓");\n          history.replaceState(null, "", "/");\n          setTimeout(loadMessages, 500);\n        }\n      }\n\n      // ── PWA Service Worker Registration & Boot ──\n      if ("serviceWorker" in navigator) {\n        navigator.serviceWorker.register("/sw.js").catch(() => {});\n      }\n\n      async function boot() {\n        loadTailscaleHint();\n        const saved = loadSession();\n        if (saved && saved.token && saved.user) {\n          state.token = saved.token;\n          state.user = saved.user;\n          try {\n            const me = await apiFetch("/api/auth/me");\n            state.user = {\n              login: me.login,\n              device_name: me.device_name,\n              device_key: me.device_key,\n              endpoint: me.endpoint,\n            };\n            saveSession();\n            await routeAfterAuth();\n            return;\n          } catch {\n            clearSession();\n          }\n        }\n        showScreen("auth");\n      }\n\n      boot();\n    })();\n  </script>\n</body>\n</html>\n'

MANIFEST_JSON = '{\n  "name": "P2P Mesh Messenger",\n  "short_name": "MeshChat",\n  "description": "Decentralized P2P messenger for Tailscale / LAN mesh networks",\n  "start_url": "/",\n  "display": "standalone",\n  "orientation": "portrait",\n  "background_color": "#121212",\n  "theme_color": "#121212",\n  "icons": [\n    {\n      "src": "/icon-192.png",\n      "sizes": "192x192",\n      "type": "image/png",\n      "purpose": "any maskable"\n    },\n    {\n      "src": "/icon-512.png",\n      "sizes": "512x512",\n      "type": "image/png",\n      "purpose": "any maskable"\n    }\n  ],\n  "share_target": {\n    "action": "/api/share-target",\n    "method": "POST",\n    "enctype": "multipart/form-data",\n    "params": {\n      "title": "title",\n      "text": "text",\n      "url": "url",\n      "files": [\n        {\n          "name": "images",\n          "accept": ["image/*"]\n        }\n      ]\n    }\n  }\n}\n'

SW_JS = "// Service Worker — P2P Mesh Messenger\nconst CACHE_NAME = 'meshchat-v1';\nconst SHELL_URLS = [\n  '/',\n  '/manifest.json',\n  '/icon-192.png',\n  '/icon-512.png'\n];\n\n// ── Install: pre-cache app shell ──\nself.addEventListener('install', event => {\n  event.waitUntil(\n    caches.open(CACHE_NAME).then(cache => cache.addAll(SHELL_URLS))\n  );\n  self.skipWaiting();\n});\n\n// ── Activate: clean old caches ──\nself.addEventListener('activate', event => {\n  event.waitUntil(\n    caches.keys().then(keys =>\n      Promise.all(keys.filter(k => k !== CACHE_NAME).map(k => caches.delete(k)))\n    )\n  );\n  self.clients.claim();\n});\n\n// ── Fetch: intercept share-target POST + cache-first for shell ──\nself.addEventListener('fetch', event => {\n  const url = new URL(event.request.url);\n\n  // Handle Android Share Target POST\n  if (event.request.method === 'POST' && url.pathname === '/api/share-target') {\n    event.respondWith(\n      (async () => {\n        const formData = await event.request.formData();\n\n        // Store shared data so the page can pick it up\n        const sharedPayload = {\n          title: formData.get('title') || '',\n          text: formData.get('text') || '',\n          url: formData.get('url') || '',\n          hasFiles: formData.has('images')\n        };\n\n        // If files were shared, forward them to the backend\n        if (formData.has('images')) {\n          try {\n            const backendForm = new FormData();\n            for (const file of formData.getAll('images')) {\n              backendForm.append('images', file);\n            }\n            backendForm.append('text', sharedPayload.text || sharedPayload.title || '');\n            await fetch('/api/share-target-upload', {\n              method: 'POST',\n              body: backendForm\n            });\n          } catch (e) {\n            console.warn('[SW] share-target upload failed, will retry from page', e);\n          }\n        } else if (sharedPayload.text || sharedPayload.url) {\n          // Text-only share: post to backend\n          try {\n            await fetch('/api/share-target-text', {\n              method: 'POST',\n              headers: { 'Content-Type': 'application/json' },\n              body: JSON.stringify(sharedPayload)\n            });\n          } catch (e) {\n            console.warn('[SW] share-target text post failed', e);\n          }\n        }\n\n        // Redirect user to the chat page\n        return Response.redirect('/?shared=1', 303);\n      })()\n    );\n    return;\n  }\n\n  // GET requests: cache-first for shell, network-first for API\n  if (event.request.method === 'GET') {\n    if (url.pathname.startsWith('/api/') || url.pathname === '/ws') {\n      // API & WebSocket — always network\n      return;\n    }\n\n    event.respondWith(\n      caches.match(event.request).then(cached => {\n        if (cached) return cached;\n        return fetch(event.request).then(response => {\n          // Cache successful navigational / static responses\n          if (response.ok && response.type === 'basic') {\n            const clone = response.clone();\n            caches.open(CACHE_NAME).then(cache => cache.put(event.request, clone));\n          }\n          return response;\n        });\n      })\n    );\n  }\n});\n"

ICON_192_BYTES = base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAMAAAADACAYAAABS3GwHAAACeklEQVR42u3bwW0CQRBFwY5hUiNpsoII4NYSw6vDu65X7V/ywTDnnJdUbRxBAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASABIAEgASAAIAEcQABIAEgASABIAEgASABIAEgD/e4jnIxkAhq4wjDF8lSGM4asMYYxfZQRj/CojGONXGcEYv8oIxvhVRjDGrzICAASA8auKAAABYPyqIgBAAAAgAAAQAAAIAAAEgPGrgAAAAQCAAABAAAAgAAD48guuPhOAKICNn3/LMwEIA9h4j1ueCUAcwMa73PJMAAAAAIAugI33ueWZAAAAAAAAAABAEsDGO93yTAAA8BcAAAAAAAAAAADwfwD/BwAAAAAA8FkgnwUCwKdBfRoUAN8H8H0AAHwjTAAAIAAAEAAACAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAgfEDAAAAAAAAAAAAAAAAAAAAAAAAAEBg/AAAAAAAEBg/AAAAAAAExg8ABMYPAATGDwAExg8ABMYPAATGDwAIhg8ACIYPABiGDsBvQXBDALIA3A+ALAC3AyALwN0AyAJwMwCyANwLAAAEQBGAWwGQBeBOAGQBuBEAWQDuA0AWgNsAkAXgLgAAIACKANwEgCwA9wAgC8AtAMgCcAcAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkACQAJAAkAKRPvQEVt2nLuZB82QAAAABJRU5ErkJggg==')

ICON_512_BYTES = base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAgAAAAIACAYAAAD0eNT6AAAKiUlEQVR42u3dsZHCQBBFQcWg1EiarMDGpYpC+q+NDmBWtzsP647zPF8AQMvhEABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAABICDAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAEAAOAQAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAHgIABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAPj+D/f5gEtxLxEAYLGDUEAAgIUPggABAB59EAMIACx+QAggALD0ATGAAMDiB4QAAgDLH0QACAAsfhACIACw/EEEgADA4gchAAIAyx9EAAgALH8QAQgAB4HFD0IAAQCWP4gABABY/iACEABY/oAIQABg+QMiAAGAAAAEAAIAyx8QAQgALH9ABCAAsPwBEYAAQAAAAgABgOUPiAAEAJY/IAIQAAgAQAAgALD8ARGAAMDyB0QAAgABAAgABACWPyACvP8OQQAAAgABgAAABAACAMsfEAEIAAQAIAAQAFj+gAhAACAAAAGAAEAAAAIAAYDlD4gABAACABAACAAEACAAEAAIAEAAIACw/AERgABAAAACAAGAAAAEAAIAAQAIAAQAAgAQAAgAAeCBAwQAAkAAAAgAAYAAAAQAAgABAAgABAACABAACAAsf0AEIAAQAIAAQAAgAAABgABAAAACAAGAAAAEAAIAAQAIAAQAAgAQAAgABAAgABAACABAACAAEACAAEAAIAAAAYAAQAAAAgABIAAABAACQAAACAABgADg4wE0pzkFAAIAAeChu/U5mtO9EAAIAAHgcYucqTndEQGAAMDj9uNHzZzmdFcQAAiA6INmTnO6LwgABED0MTOnOd0ZBAACIPyImdOc7g4CAAEQfcDMaU73BwGAB0wAmNOc7g8CAA9Y5fEypzndIQQAHq/ow2VOc7pHCAA8XNFHy5zmdJcQAHi0BIA5zekuIQDwaFUeLHOa031CAODBEgDmNKf7hADAg2VhmFMAuE8IADxYs4+VOc3pTiEA8FgJAHMKAHcKAYDHysIwpwBwpxAAeKwsDHO6U+4UAgCPlYVhTnfKnUIA4LGyGM3pTrlTCAC6j1XlO5jTvXKvEAB4qPwyNqc75U4hAPBYWYzmdKcEAAIAj5XFaE53SgAgAPBYWYzmdKcEAAJAAHisLEZzulMCAAEgADxWFqM53SkBIAAQAB4s/yXPnO6TABAACAAPlsVoTvcJAYAA8GBZjOZ0nxAACACP1r/O3pzukgBAAODRshjN6S4JAAQA7Ufrqg+XOc3pHiEA8HDFHi9zmtMdQgDg8Yo9YOY0p/uDAMADJgDMaU73BwGAB2z9ETOnOd0dBAACIPSYmdOc7gwCAAEQe9DMaU73BQGAAIg9auY0p7uCAEAAhB43c5rTHUEAIAAiD505zeleIAAQAMMPoDnNKQAQAAgAQAAgABAAgABAACAAAAGAAEAAAAIAAYAAAAQAAgABAAgABAACABAACAAEACAAEAAIAEAAIAAQAIAAQAAgAAABgABAAAACAAGAAAAEAAIAAQAIAASAAAAQAAIAAQAgAAQAAgAQAAgABAAgABAACABAACAAEACAAEAAIAAAAYAAQAAAAgABgAAABAACAAEACAAEACIAsPwRAAgAQAAgABAAgABAACAAAAGAAEAAAAIAAYAAAAQAAgABAAgABIAAABAAAsAhCAAAASAAEACAAEAAIAIAyx8BgAAABAACAAEACAAEAAIAEAAIAEQAYPkjABAAgABAACAAAAGAAEAEAJY/AgABAAgABAAiALD8EQAIAEAAIAAQAIAAQAAgAgDLHwGAAAAEAAIAEQB49xAAiACw/BEACABAACAAEAGA5Y8AQAQAlj8CAAEACAAEACIAsPwRAIgAwPJHACACAMsfAYAAAAQAAgARAFj+CABEAGD5IwAQAYDljwBABACWPwIAIQB4lxAAiACw/EEAIALA8gcBgBAAix8EACIALH8EAAgBsPgRACACwPJHAIAQAIsfAQBiACx9BAAIAbD4EQAgBsDSRwCAIAALHwEAQgGLHQQAiAMLBBAAEAwA3w0QABALAN8MEAAQCwDfCxAAEAsA3woQABALAN8JEAAgAAAEAKwHgG8ECACIBYDvAwgAiAWAbwMIAIgFgO8CCACIBYBvAggAiAWA7wEIABAAAAIA1gPAtwAEAMQCwHcABADEAsA3AAQAxALA+QMCAGIB4OwBAQCxAHDugAAAAQAgAGA9AJw5IAAgFgDOGxAAEAsAZw0IAIgFgHMGBADEAsAZAwIAYgHgfAEBAAIAQADAegA4W0AAQCwAnCsgACAWAM4UEAAQCwDnCQgAiAWAswQEAMQCwDkCAgAEAIAAgPUAcIaAAIBYADg/QABALACcHSAAIBYAzg0QABALAGcGCACIBYDzAgQACAAAAQDrAeCsAAEAsQBwToAAcAjEAsAZAQgAYgHgfAAEALEAcDYAAoBYADgXAAGAAADwVjoE1gPAmQAIAGIB4DwABACxAHAWAAKAWAA4BwABAAAIAABAAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAAEAAAgAAAAAQAACAAAAABAAAIAABAAAAAAgAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAACACHAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAQAACAAAAABAAAIAAAAAEAAAgAAEAAAAACAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAgAAAAAQAACAAAQAAAAAIAABAAAIAAAAAEAAAIAABAAAAAAgAAEAAAwH29ASJO15/PYqo1AAAAAElFTkSuQmCC')


@app.get("/")
async def get_index() -> Response:
    return Response(content=INDEX_HTML, media_type="text/html; charset=utf-8")


@app.get("/manifest.json")
async def get_manifest() -> Response:
    return Response(content=MANIFEST_JSON, media_type="application/manifest+json")


@app.get("/sw.js")
async def get_service_worker() -> Response:
    return Response(
        content=SW_JS,
        media_type="application/javascript",
        headers={"Service-Worker-Allowed": "/"},
    )


@app.get("/icon-192.png")
async def get_icon_192() -> Response:
    return Response(content=ICON_192_BYTES, media_type="image/png")


@app.get("/icon-512.png")
async def get_icon_512() -> Response:
    return Response(content=ICON_512_BYTES, media_type="image/png")


# ---------------------------------------------------------------------------
# System & Auth Endpoints
# ---------------------------------------------------------------------------

@app.get("/api/system/tailscale-ip")
async def get_tailscale_ip() -> dict[str, Any]:
    return detect_tailscale_ips()


@app.post("/api/auth/register")
async def register_user(req: RegisterRequest) -> dict[str, Any]:
    login = req.login.strip()
    endpoint = normalize_endpoint(req.endpoint)
    if not login or not endpoint:
        raise HTTPException(status_code=400, detail="Login and endpoint are required")

    salt_hex, pw_hash = hash_password(req.password)
    device_key = generate_device_key()
    token = secrets.token_urlsafe(32)

    user_record = {
        "login": login,
        "salt": salt_hex,
        "password_hash": pw_hash,
        "device_name": req.device_name.strip(),
        "device_key": device_key,
        "endpoint": endpoint,
    }

    async with db_lock:
        db = _read_db_sync()
        if find_user_by_login(db, login):
            raise HTTPException(status_code=409, detail="User with this login already exists")
        while find_user_by_device_key(db, device_key):
            device_key = generate_device_key()
            user_record["device_key"] = device_key

        db["users"].append(user_record)
        db["sessions"][token] = device_key
        if db["room"]["room_key"]:
            db["room"]["peers"] = merge_peer_lists(
                db["room"]["peers"], [build_peer_entry(user_record)]
            )
        _write_db_sync(db)

    return {
        "token": token,
        "device_key": device_key,
        "user": {
            "login": user_record["login"],
            "device_name": user_record["device_name"],
            "device_key": device_key,
            "endpoint": endpoint,
        },
    }


@app.post("/api/auth/login")
async def login_user(req: LoginRequest) -> dict[str, Any]:
    login = req.login.strip()
    token = secrets.token_urlsafe(32)

    async with db_lock:
        db = _read_db_sync()
        user = find_user_by_login(db, login)
        if not user or not verify_password(req.password, user["salt"], user["password_hash"]):
            raise HTTPException(status_code=401, detail="Invalid login or password")

        if req.device_name:
            user["device_name"] = req.device_name.strip()
        if req.endpoint:
            user["endpoint"] = normalize_endpoint(req.endpoint)

        db["sessions"][token] = user["device_key"]
        if db["room"]["room_key"]:
            db["room"]["peers"] = merge_peer_lists(
                db["room"]["peers"], [build_peer_entry(user)]
            )
        _write_db_sync(db)

        room_snapshot = dict(db["room"])

    return {
        "token": token,
        "device_key": user["device_key"],
        "user": {
            "login": user["login"],
            "device_name": user["device_name"],
            "device_key": user["device_key"],
            "endpoint": user["endpoint"],
        },
        "room": room_snapshot,
    }


@app.get("/api/auth/me")
async def auth_me(user: dict[str, Any] = Depends(get_current_user)) -> dict[str, Any]:
    db = await read_db()
    return {
        "login": user["login"],
        "device_name": user["device_name"],
        "device_key": user["device_key"],
        "endpoint": user["endpoint"],
        "room_key": db["room"].get("room_key"),
    }


# ---------------------------------------------------------------------------
# Room Management Endpoints
# ---------------------------------------------------------------------------

@app.post("/api/room/create")
async def create_room(user: dict[str, Any] = Depends(get_current_user)) -> dict[str, Any]:
    room_key = generate_room_key()
    self_peer = build_peer_entry(user)

    async with db_lock:
        db = _read_db_sync()
        db["room"]["room_key"] = room_key
        db["room"]["peers"] = [self_peer]
        _write_db_sync(db)

    peer_online_status.clear()
    await ws_manager.broadcast({
        "event": "room_updated",
        "room_key": room_key,
        "peers": [self_peer],
    })
    return {"room_key": room_key, "peers": [self_peer]}


@app.post("/api/room/join")
async def join_room(
    req: RoomJoinRequest,
    user: dict[str, Any] = Depends(get_current_user),
) -> dict[str, Any]:
    room_key = req.room_key.strip()
    target_endpoint = normalize_endpoint(req.peer_endpoint)
    self_peer = build_peer_entry(user)

    # 1. Contact the seed peer via /api/gossip
    async with httpx.AsyncClient(timeout=HTTP_TIMEOUT_SECONDS) as client:
        try:
            resp = await client.post(
                endpoint_to_url(target_endpoint, "/api/gossip"),
                json={
                    "room_key": room_key,
                    "peers": [self_peer],
                    "sender_device_key": user["device_key"],
                },
            )
        except httpx.HTTPError as exc:
            raise HTTPException(
                status_code=502,
                detail=f"Failed to reach peer {target_endpoint}: {exc}",
            )

        if resp.status_code != 200:
            raise HTTPException(
                status_code=resp.status_code,
                detail=f"Peer rejected room join: {resp.text}",
            )

        remote_data = resp.json()
        merged_peers = merge_peer_lists([self_peer], remote_data.get("peers", []))

        async with db_lock:
            db = _read_db_sync()
            db["room"]["room_key"] = room_key
            db["room"]["peers"] = merged_peers
            _write_db_sync(db)

        # 2. Announce ourselves to all other peers returned by the seed node
        other_peers = [
            p for p in merged_peers
            if p.get("device_key") != user["device_key"]
            and normalize_endpoint(p.get("endpoint", "")) != target_endpoint
        ]
        for peer in other_peers:
            ep = peer.get("endpoint", "")
            dkey = peer.get("device_key", "")
            if not ep:
                continue
            try:
                g_resp = await client.post(
                    endpoint_to_url(ep, "/api/gossip"),
                    json={
                        "room_key": room_key,
                        "peers": merged_peers,
                        "sender_device_key": user["device_key"],
                    },
                )
                if g_resp.status_code == 200 and dkey:
                    peer_online_status[dkey] = True
                    extra = g_resp.json().get("peers", [])
                    if isinstance(extra, list):
                        merged_peers = merge_peer_lists(merged_peers, extra)
            except httpx.HTTPError:
                if dkey:
                    peer_online_status[dkey] = False

        async with db_lock:
            db = _read_db_sync()
            db["room"]["peers"] = merged_peers
            _write_db_sync(db)

    await ws_manager.broadcast({
        "event": "room_updated",
        "room_key": room_key,
        "peers": merged_peers,
    })
    schedule_background(run_gossip_and_sync_once())
    return {"room_key": room_key, "peers": merged_peers}


@app.get("/api/room/status")
async def get_room_status(user: dict[str, Any] = Depends(get_current_user)) -> dict[str, Any]:
    db = await read_db()
    peers_with_status = []
    for peer in db["room"]["peers"]:
        dkey = peer.get("device_key")
        is_self = dkey == user["device_key"]
        peers_with_status.append({
            **peer,
            "is_self": is_self,
            "online": True if is_self else peer_online_status.get(dkey, False),
        })
    return {
        "room_key": db["room"].get("room_key"),
        "peers": peers_with_status,
    }


# ---------------------------------------------------------------------------
# Gossip, Push & Anti-Entropy Sync Endpoints
# ---------------------------------------------------------------------------

@app.post("/api/gossip")
async def gossip_peers(req: GossipRequest) -> dict[str, Any]:
    async with db_lock:
        db = _read_db_sync()
        local_room_key = db["room"].get("room_key")
        if not local_room_key or local_room_key != req.room_key.strip():
            raise HTTPException(status_code=403, detail="Room key mismatch")

        now = time.time()
        self_updates = [build_peer_entry(u, last_seen=now) for u in db["users"]]
        merged = merge_peer_lists(db["room"]["peers"], req.peers + self_updates)
        db["room"]["peers"] = merged
        _write_db_sync(db)

    if req.sender_device_key:
        await _update_peer_online(req.sender_device_key, True)

    return {"room_key": local_room_key, "peers": merged}


@app.post("/api/push")
async def push_event(req: PushRequest) -> dict[str, Any]:
    db = await read_db()
    local_room_key = db["room"].get("room_key")
    if local_room_key and req.room_key and req.room_key != local_room_key:
        raise HTTPException(status_code=403, detail="Room key mismatch")

    if req.tombstones:
        added = await apply_tombstones(req.tombstones)
        return {"status": "ok", "tombstones_added": len(added)}

    if req.message:
        peer_eps = [p.get("endpoint", "") for p in _get_other_peers(db)]
        inserted = await save_incoming_message(
            req.message,
            thumb_b64=req.thumb_b64,
            fallback_endpoints=peer_eps,
        )
        return {"status": "ok", "inserted": inserted}

    return {"status": "ignored"}


@app.get("/api/sync/manifest")
async def sync_manifest(room_key: Optional[str] = Query(default=None)) -> dict[str, Any]:
    db = await read_db()
    local_room_key = db["room"].get("room_key")
    if room_key and local_room_key and room_key != local_room_key:
        raise HTTPException(status_code=403, detail="Room key mismatch")

    manifest_items = [
        {
            "uuid": m.get("uuid"),
            "timestamp_utc": m.get("timestamp_utc"),
            "type": m.get("type"),
            "thumb_file": m.get("thumb_file"),
        }
        for m in db["messages"]
    ]
    return {
        "room_key": local_room_key,
        "messages": manifest_items,
        "tombstones": db["tombstones"],
    }


@app.get("/api/sync/message/{msg_uuid}")
async def sync_single_message(msg_uuid: str) -> dict[str, Any]:
    db = await read_db()
    if msg_uuid in db["tombstones"]:
        raise HTTPException(status_code=404, detail="Message deleted")
    for msg in db["messages"]:
        if msg.get("uuid") == msg_uuid:
            return msg
    raise HTTPException(status_code=404, detail="Message not found")


# ---------------------------------------------------------------------------
# Messaging, Media, Share Target & WebSocket Endpoints
# ---------------------------------------------------------------------------

@app.get("/api/messages")
async def list_messages(_user: dict[str, Any] = Depends(get_current_user)) -> dict[str, Any]:
    db = await read_db()
    return {"messages": db["messages"]}


@app.post("/api/send/text")
async def send_text(
    req: SendTextRequest,
    user: dict[str, Any] = Depends(get_current_user),
) -> dict[str, Any]:
    text = req.content.strip()
    if not text:
        raise HTTPException(status_code=400, detail="Message content cannot be empty")
    msg = await create_and_broadcast_message(user=user, msg_type="text", content=text)
    return {"status": "ok", "message": msg}


async def _store_uploaded_image(
    original: UploadFile,
    thumb: Optional[UploadFile],
    content: str,
    user: dict[str, Any],
) -> dict[str, Any]:
    file_id = uuid.uuid4().hex[:12]
    orig_safe = sanitize_filename(original.filename, ".jpg")
    orig_name = f"{file_id}_{orig_safe}"
    orig_path = ORIGINALS_DIR / orig_name

    orig_bytes = await original.read()
    if not orig_bytes:
        raise HTTPException(status_code=400, detail="Empty image file")
    orig_path.write_bytes(orig_bytes)

    if thumb is not None:
        thumb_safe = sanitize_filename(thumb.filename, ".jpg")
        thumb_name = f"{file_id}_thumb_{thumb_safe}"
        thumb_bytes = await thumb.read()
        if not thumb_bytes:
            thumb_bytes = orig_bytes
    else:
        thumb_name = f"{file_id}_thumb_{orig_safe}"
        thumb_bytes = orig_bytes

    thumb_path = THUMBS_DIR / thumb_name
    thumb_path.write_bytes(thumb_bytes)

    return await create_and_broadcast_message(
        user=user,
        msg_type="image",
        content=content.strip(),
        thumb_file=thumb_name,
        original_file=orig_name,
        thumb_bytes=thumb_bytes,
    )


@app.post("/api/send/image")
async def send_image(
    original: UploadFile = File(...),
    thumb: Optional[UploadFile] = File(default=None),
    content: str = Form(default=""),
    user: dict[str, Any] = Depends(get_current_user),
) -> dict[str, Any]:
    msg = await _store_uploaded_image(original, thumb, content, user)
    return {"status": "ok", "message": msg}


@app.post("/api/share-target")
async def share_target_direct(
    title: str = Form(default=""),
    text: str = Form(default=""),
    url: str = Form(default=""),
    images: list[UploadFile] = File(default=[]),
    user: dict[str, Any] = Depends(get_optional_or_local_user),
) -> RedirectResponse:
    """Fallback direct handler if POST /api/share-target bypasses sw.js."""
    caption = " ".join(part.strip() for part in (title, text, url) if part and part.strip())
    if images:
        for idx, img in enumerate(images):
            await _store_uploaded_image(img, None, caption if idx == 0 else "", user)
    elif caption:
        await create_and_broadcast_message(user=user, msg_type="text", content=caption)
    return RedirectResponse(url="/?shared=1", status_code=303)


@app.post("/api/share-target-upload")
async def share_target_upload(
    images: list[UploadFile] = File(...),
    text: str = Form(default=""),
    user: dict[str, Any] = Depends(get_optional_or_local_user),
) -> dict[str, Any]:
    """Receive shared image files forwarded by sw.js."""
    created: list[dict[str, Any]] = []
    for idx, img in enumerate(images):
        msg = await _store_uploaded_image(img, None, text if idx == 0 else "", user)
        created.append(msg)
    return {"status": "ok", "messages": created}


@app.post("/api/share-target-text")
async def share_target_text(
    req: ShareTargetTextRequest,
    user: dict[str, Any] = Depends(get_optional_or_local_user),
) -> dict[str, Any]:
    """Receive shared text/URL forwarded by sw.js."""
    combined = " ".join(part.strip() for part in (req.title, req.text, req.url) if part and part.strip())
    if not combined:
        return {"status": "ignored"}
    msg = await create_and_broadcast_message(user=user, msg_type="text", content=combined)
    return {"status": "ok", "message": msg}


@app.get("/api/original/{filename}")
async def download_original(filename: str) -> FileResponse:
    safe_name = Path(filename).name
    if safe_name != filename or not safe_name:
        raise HTTPException(status_code=400, detail="Invalid filename")
    file_path = ORIGINALS_DIR / safe_name
    if not file_path.is_file():
        raise HTTPException(status_code=404, detail="Original file not found")
    return FileResponse(
        path=file_path,
        filename=safe_name,
        media_type="application/octet-stream",
        content_disposition_type="attachment",
    )


@app.post("/api/chat/clear")
async def clear_chat(user: dict[str, Any] = Depends(get_current_user)) -> dict[str, Any]:
    removed_uuids: list[str] = []
    async with db_lock:
        db = _read_db_sync()
        existing_tombs = set(db["tombstones"])
        for msg in db["messages"]:
            muuid = msg.get("uuid")
            if muuid and muuid not in existing_tombs:
                existing_tombs.add(muuid)
                db["tombstones"].append(muuid)
                removed_uuids.append(muuid)
        db["messages"] = []
        _write_db_sync(db)

    # Clear local media folders cleanly
    for directory in (ORIGINALS_DIR, THUMBS_DIR):
        for entry in directory.iterdir():
            if entry.is_file():
                entry.unlink(missing_ok=True)

    await ws_manager.broadcast({
        "event": "chat_cleared",
        "tombstones": removed_uuids,
    })

    if removed_uuids:
        schedule_background(
            push_payload_to_peers(
                {"action": "clear", "tombstones": removed_uuids},
                exclude_device_key=user.get("device_key"),
            )
        )

    return {"status": "ok", "cleared_count": len(removed_uuids)}


@app.websocket("/ws")
async def websocket_endpoint(websocket: WebSocket) -> None:
    await ws_manager.connect(websocket)
    try:
        db = await read_db()
        await websocket.send_json({
            "event": "connected",
            "room_key": db["room"].get("room_key"),
            "peer_status": peer_online_status,
        })
        while True:
            raw = await websocket.receive_text()
            if raw == "ping":
                await websocket.send_text("pong")
    except WebSocketDisconnect:
        await ws_manager.disconnect(websocket)
    except Exception:
        await ws_manager.disconnect(websocket)


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="0.0.0.0", port=8000)
