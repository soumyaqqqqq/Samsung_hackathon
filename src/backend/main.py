"""
FRIDAY - main.py
FastAPI app, WebSocket handlers, local-only data/admin controls, and voice relay.
"""

import asyncio
from collections import OrderedDict, defaultdict
import hashlib
import hmac
import json
import threading
import logging
import re
import sys
import time
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional
from urllib.parse import urlparse

import httpx
import uvicorn
from fastapi import (
    FastAPI,
    File,
    HTTPException,
    Query,
    Request as FastAPIRequest,
    UploadFile,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles

backend_dir = str(Path(__file__).resolve().parent)
if backend_dir not in sys.path:
    sys.path.insert(0, backend_dir)

import state as shared_state
from ml import store as ml_store, train as ml_train
from ml.spec import load_spec
from config import as_float, as_int, settings
from crisis import HELPLINE_MESSAGE, detect_crisis
from database.chroma_store import ChromaStore
from database.sqlite_store import SQLiteStore
from discovery import start_discovery_service
from validation.orchestrator import Orchestrator

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s | %(levelname)s | %(name)s | %(message)s",
)
logger = logging.getLogger("friday.main")

_LOCAL_HOSTS = {"127.0.0.1", "::1", "::ffff:127.0.0.1", "localhost", "testclient"}
_LOCAL_HOST_HEADERS = {"localhost", "127.0.0.1", "::1"}
_PROXY_HEADERS = (
    "x-forwarded-for",
    "forwarded",
    "x-real-ip",
    "x-forwarded-host",
    "x-original-host",
)


def _extract_host_without_port(raw_host: str) -> str:
    host = raw_host.strip().lower()
    if host.startswith("["):
        end = host.find("]")
        return host[1:end] if end != -1 else host
    if ":" in host:
        return host.split(":", 1)[0]
    return host


def _is_local_connection(conn) -> bool:
    """Allow direct loopback connections only; reject tunnels, proxies, and DNS-rebound Host headers."""
    headers = {k.lower(): v for k, v in conn.headers.items()}
    if any(h in headers for h in _PROXY_HEADERS):
        return False
    client_host = conn.client.host if conn.client else None
    if client_host not in _LOCAL_HOSTS:
        return False

    raw_host = headers.get("host", "")
    if not raw_host:
        return client_host == "testclient"
    hostname = _extract_host_without_port(raw_host)
    if client_host == "testclient" and hostname == "testserver":
        return True
    return hostname in _LOCAL_HOST_HEADERS


def _require_local_http(request: FastAPIRequest) -> None:
    if not _is_local_connection(request):
        raise HTTPException(
            status_code=403,
            detail="Endpoint is restricted to the local hub machine.",
        )


def _is_allowed_ws_origin(origin: Optional[str]) -> bool:
    """Require an explicit local/extension Origin header for browser/extension sockets."""
    if not origin or not isinstance(origin, str):
        return False
    return bool(re.match(settings.allowed_origin_regex, origin.strip()))


def _verify_auth_headers(conn) -> bool:
    """Verify signed X-Friday-Timestamp + X-Friday-Signature auth (with optional X-Friday-Nonce replay defense)."""
    headers = {k.lower(): v for k, v in conn.headers.items()}
    query = getattr(conn, "query_params", {}) or {}
    ts_str = headers.get("x-friday-timestamp") or query.get("ts")
    sig = headers.get("x-friday-signature") or query.get("sig")
    nonce = headers.get("x-friday-nonce") or query.get("nonce")
    if not ts_str or not sig:
        return False
    try:
        ts_val = int(ts_str)
    except (TypeError, ValueError):
        return False
    if abs(int(time.time()) - ts_val) > 300:
        return False
    if settings.hmac_secret_is_default and not _is_local_connection(conn):
        # The default secret ships in the repo and the APK, so a signature made with it proves nothing.
        return False
    if nonce:
        if not (isinstance(nonce, str) and len(nonce) <= 128):
            return False
        ok = verify_hmac(f"friday-auth:{ts_val}:{nonce}".encode("utf-8"), str(sig))
        return ok and _remember_signature(f"hdr:{sig}")
    return verify_hmac(f"friday-auth:{ts_val}".encode("utf-8"), str(sig))


def _is_authorized_voice_conn(conn) -> bool:
    """Allow voice/transcribe access from direct loopback or HMAC-authenticated Android LAN clients."""
    return _is_local_connection(conn) or _verify_auth_headers(conn)


# ──────────────────────────────────────────────────────────────────────────────
# Connection Manager (thread-safe singleton)
# ──────────────────────────────────────────────────────────────────────────────


class ConnectionManager:
    """Singleton wrapping active WebSockets and hydrated session caches."""

    _instance: Optional["ConnectionManager"] = None

    def __new__(cls):
        if cls._instance is None:
            cls._instance = super().__new__(cls)
            cls._instance._initialized = False
        return cls._instance

    def __init__(self):
        if self._initialized:
            return
        self._initialized = True

        self.android_connections: dict[str, WebSocket] = {}
        self.laptop_connections: dict[str, WebSocket] = {}
        self._conn_lock = asyncio.Lock()

        self.latest_contexts: dict[str, dict] = {}
        self.recent_apps_history: list[dict] = []
        self.recent_tabs_history: list[dict] = []

        self.last_notified_laptop_url: Optional[str] = None
        self.last_notified_laptop_by_device: dict[str, str] = {}
        self.last_notified_laptop_timestamp: float = 0

    def hydrate_from_db(self, db_store: SQLiteStore):
        """Load decrypted persisted state from SQLite on startup."""
        apps = db_store.get_recent_apps(limit=4)
        tabs = db_store.get_recent_tabs(limit=3)
        with _recent_lock:
            self.recent_apps_history[:] = apps
            self.recent_tabs_history[:] = tabs
        self.latest_contexts.clear()
        for session_id, ctx_dict in db_store.get_context_snapshots(limit=10):
            self.latest_contexts[session_id] = ctx_dict
        logger.info(
            "ConnectionManager hydrated: %d apps, %d tabs, %d contexts",
            len(self.recent_apps_history),
            len(self.recent_tabs_history),
            len(self.latest_contexts),
        )

    async def add_android(self, device_id: str, ws: WebSocket):
        async with self._conn_lock:
            self.android_connections[device_id] = ws

    async def remove_android(self, device_id: str, expected_ws: Optional[WebSocket] = None) -> bool:
        async with self._conn_lock:
            if expected_ws is None or self.android_connections.get(device_id) is expected_ws:
                return self.android_connections.pop(device_id, None) is not None
        return False

    async def add_laptop(self, session_id: str, ws: WebSocket):
        async with self._conn_lock:
            self.laptop_connections[session_id] = ws

    async def remove_laptop(self, session_id: str, expected_ws: Optional[WebSocket] = None):
        async with self._conn_lock:
            if expected_ws is None or self.laptop_connections.get(session_id) is expected_ws:
                self.laptop_connections.pop(session_id, None)


conn_mgr = ConnectionManager()

android_connections = conn_mgr.android_connections
laptop_connections = conn_mgr.laptop_connections
latest_contexts = conn_mgr.latest_contexts
recent_apps_history = conn_mgr.recent_apps_history
recent_tabs_history = conn_mgr.recent_tabs_history


# Both histories are updated from worker threads (asyncio.to_thread) and read from the event loop.
_recent_lock = threading.Lock()


def _recent_tabs_snapshot(limit: Optional[int] = None) -> list[dict]:
    with _recent_lock:
        items = recent_tabs_history if limit is None else recent_tabs_history[:limit]
        return [
            {"title": tab["title"], "url": tab["url"], "link": tab["link"]}
            for tab in items
        ]


def _recent_apps_snapshot() -> list[dict]:
    with _recent_lock:
        return [dict(app) for app in recent_apps_history]


def _laptop_status_payload(include_tabs: bool = True) -> dict:
    return _sign_outgoing(
        {
            "type": "LAPTOP_STATUS",
            "laptop_active": len(laptop_connections) > 0,
            "recent_tabs": _recent_tabs_snapshot(limit=3) if include_tabs else [],
            "timestamp": int(time.time() * 1000),
        }
    )


async def broadcast_laptop_status():
    status_payload = _laptop_status_payload()
    for _, android_ws in list(android_connections.items()):
        try:
            await android_ws.send_json(status_payload)
        except Exception:
            pass


def get_app_details(package_name: str) -> dict:
    mapping = {
        "com.android.chrome": {"name": "Chrome", "icon": "language", "color": "#4285F4"},
        "com.sec.android.app.sbrowser": {
            "name": "Samsung Internet",
            "icon": "language",
            "color": "#0c32cf",
        },
        "org.mozilla.firefox": {"name": "Firefox", "icon": "language", "color": "#FF7139"},
        "com.google.android.youtube": {
            "name": "YouTube",
            "icon": "play_circle",
            "color": "#FF0000",
        },
        "com.google.android.gm": {"name": "Gmail", "icon": "drafts", "color": "#EA4335"},
        "com.whatsapp": {"name": "WhatsApp", "icon": "messages", "color": "#25D366"},
        "com.slack": {"name": "Slack", "icon": "category", "color": "#4A154B"},
        "com.android.settings": {"name": "Settings", "icon": "settings", "color": "#757575"},
        "com.friday.node": {"name": "FRIDAY", "icon": "category", "color": "#00E676"},
    }
    if package_name in mapping:
        return mapping[package_name].copy()

    name = package_name.split(".")[-1].capitalize()
    return {"name": name, "icon": "category", "color": "#757575"}


def update_recent_apps(package_name: str):
    if not package_name:
        return
    details = get_app_details(package_name)
    details["timestamp"] = time.time()
    with _recent_lock:
        conn_mgr.recent_apps_history[:] = [
            app for app in conn_mgr.recent_apps_history if app["name"] != details["name"]
        ][:3]
        conn_mgr.recent_apps_history.insert(0, details)
    if db:
        db.upsert_recent_app(
            name=details["name"],
            icon=details["icon"],
            color=details["color"],
            timestamp=details["timestamp"],
        )


def update_recent_tabs(title: str, url: str):
    if not url or not title:
        return
    try:
        parsed = urlparse(url)
        display_url = parsed.netloc + parsed.path
        if len(display_url) > 40:
            display_url = display_url[:37] + "..."
    except Exception:
        display_url = url

    details = {
        "title": title,
        "url": display_url,
        "link": url,
        "timestamp": time.time(),
    }
    with _recent_lock:
        conn_mgr.recent_tabs_history[:] = [
            tab for tab in conn_mgr.recent_tabs_history if tab["link"] != url
        ][:2]
        conn_mgr.recent_tabs_history.insert(0, details)
    if db:
        db.upsert_recent_tab(
            title=title,
            url=display_url,
            link=url,
            timestamp=details["timestamp"],
        )


async def push_laptop_leftover_notification(device_id: str, android_ws: WebSocket, force: bool = False):
    lm = getattr(orchestrator, "last_laptop_media", None) if orchestrator else None
    lp = getattr(orchestrator, "last_laptop_page", None) if orchestrator else None

    tasks = []
    if lm:
        vid = lm.get("video_id", "")
        m_url = f"https://www.youtube.com/watch?v={vid}" if vid else ""
        tasks.append((lm.get("timestamp", 0), "media", lm, m_url))
    if lp:
        tasks.append((lp.get("timestamp", 0), "page", lp, lp.get("url", "")))

    if not tasks:
        return

    tasks.sort(key=lambda x: x[0], reverse=True)
    ts, task_type, task_data, target_url = tasks[0]

    if not force and target_url == conn_mgr.last_notified_laptop_by_device.get(device_id):
        return

    conn_mgr.last_notified_laptop_url = target_url
    conn_mgr.last_notified_laptop_by_device[device_id] = target_url
    conn_mgr.last_notified_laptop_timestamp = ts

    title = task_data.get(
        "title", "YouTube Video" if task_type == "media" else "Webpage"
    )
    update_recent_tabs(title, target_url)
    await broadcast_laptop_status()

    if task_type == "media":
        try:
            payload = {
                "type": "MEDIA_HANDOFF",
                "action_id": f"act_media_handoff_{int(time.time())}",
                "message": f"Resume watching: {title}",
                "agent": "Continuity",
                "score": 95.0,
                "provider": "youtube",
                "video_id": task_data.get("video_id", ""),
                "playback_timestamp_seconds": task_data.get(
                    "playback_timestamp_seconds", 0
                ),
                "timestamp": int(time.time() * 1000),
            }
            await android_ws.send_json(payload)
        except Exception as exc:
            logger.warning("Failed to push media handoff on device switch: %s", exc)
    else:
        try:
            payload = {
                "type": "PAGE_HANDOFF",
                "action_id": f"act_page_handoff_{int(time.time())}",
                "message": f"Resume reading: {title}",
                "agent": "Continuity",
                "score": 95.0,
                "url": target_url,
                "timestamp": int(time.time() * 1000),
            }
            await android_ws.send_json(payload)
        except Exception as exc:
            logger.warning("Failed to push page handoff on device switch: %s", exc)


def get_dynamic_pending_states(ctx: Optional[dict]) -> list[dict]:
    pending = []

    last_phone_page = (
        getattr(orchestrator, "last_phone_page", None) if orchestrator else None
    )
    if last_phone_page:
        pending.append(
            {
                "type": "drafts",
                "name": last_phone_page.get("title", "Active Webpage"),
                "status": "Left off on Phone",
                "link": last_phone_page.get("url", ""),
            }
        )

    last_phone_media = (
        getattr(orchestrator, "last_phone_media", None) if orchestrator else None
    )
    if last_phone_media:
        vid = last_phone_media.get("video_id")
        t = last_phone_media.get("playback_timestamp_seconds", 0)
        link = f"https://www.youtube.com/watch?v={vid}&t={t}s" if vid else ""
        time_str = f"Paused at {t // 60}:{t % 60:02d}" if t > 0 else "Ready to play"
        pending.append(
            {
                "type": "play_circle",
                "name": last_phone_media.get("title", "YouTube video"),
                "status": f"Left off on Phone • {time_str}",
                "link": link,
            }
        )

    last_laptop_page = (
        getattr(orchestrator, "last_laptop_page", None) if orchestrator else None
    )
    if last_laptop_page:
        url = last_laptop_page.get("url")
        if url and not any(p["link"] == url for p in pending):
            pending.append(
                {
                    "type": "language",
                    "name": last_laptop_page.get("title", "Laptop Webpage"),
                    "status": "Left off on Laptop",
                    "link": url,
                }
            )

    last_laptop_media = (
        getattr(orchestrator, "last_laptop_media", None) if orchestrator else None
    )
    if last_laptop_media:
        vid = last_laptop_media.get("video_id")
        t = last_laptop_media.get("playback_timestamp_seconds", 0)
        link = f"https://www.youtube.com/watch?v={vid}&t={t}s" if vid else ""
        if link and not any(p["link"] == link for p in pending):
            time_str = f"Paused at {t // 60}:{t % 60:02d}" if t > 0 else "Ready to play"
            pending.append(
                {
                    "type": "play_circle",
                    "name": last_laptop_media.get("title", "YouTube Video"),
                    "status": f"Left off on Laptop • {time_str}",
                    "link": link,
                }
            )

    active_task = ctx.get("active_task") if ctx else None
    if isinstance(active_task, dict):
        desc = active_task.get("description") or active_task.get("name") or "Active Task"
        task_link = active_task.get("url", "")
        pending.append(
            {
                "type": "terminal",
                "name": desc,
                "status": "In progress",
                "link": task_link,
            }
        )

    return pending


ML_SPEC = load_spec()
db: Optional[SQLiteStore] = None
chroma: Optional[ChromaStore] = None
orchestrator: Optional[Orchestrator] = None
voice_agent = None
zeroconf_instance = None
zeroconf_info = None


@asynccontextmanager
async def lifespan(app: FastAPI):
    global db, chroma, orchestrator, voice_agent, zeroconf_instance, zeroconf_info

    logger.info("FRIDAY backend starting up …")
    if settings.hmac_secret_is_default:
        logger.warning(
            "FRIDAY_HMAC_SECRET is the public default: only loopback clients will be accepted. "
            "Set FRIDAY_HMAC_SECRET in src/backend/.env to allow the Android app over Wi-Fi."
        )
    if not settings.ENFORCE_HMAC:
        logger.warning("ENFORCE_HMAC=false: Android frames are accepted without signatures.")
    with _seen_lock:
        _seen_signatures.clear()
    db = SQLiteStore(settings.SQLITE_PATH)
    chroma = ChromaStore(settings.CHROMA_PATH)
    orchestrator = Orchestrator(
        db=db, chroma=chroma, laptop_connections=laptop_connections
    )
    orchestrator.last_laptop_media = None
    orchestrator.last_laptop_page = None
    orchestrator.last_phone_media = None
    orchestrator.last_phone_page = None

    conn_mgr.hydrate_from_db(db)

    try:
        from agents.voice import VoiceAgent

        voice_agent = VoiceAgent()
        logger.info("VoiceAgent initialized successfully.")
    except Exception as exc:
        logger.warning("VoiceAgent unavailable (whisper.cpp not built?): %s", exc)
        voice_agent = None

    logger.info("All stores and orchestrator initialised.")

    try:
        zeroconf_instance, zeroconf_info = await start_discovery_service(settings.PORT)
    except Exception as exc:
        logger.warning("Failed to start Zeroconf discovery: %s", exc)

    yield

    logger.info("FRIDAY backend shutting down …")
    if orchestrator:
        await orchestrator.drain_background_tasks()
    if zeroconf_instance and zeroconf_info:
        try:
            await zeroconf_instance.zeroconf.async_unregister_service(zeroconf_info)
            await zeroconf_instance.async_close()
        except Exception as exc:
            logger.warning("Failed to clean up Zeroconf: %s", exc)

    if db:
        db.close()


app = FastAPI(
    title="FRIDAY Backend",
    version="1.0.0",
    description="Empathetic AI backend for the FRIDAY cross-device system.",
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=[],
    allow_origin_regex=settings.allowed_origin_regex,
    allow_methods=["GET", "POST", "DELETE", "OPTIONS"],
    allow_headers=["Content-Type", "Authorization"],
)

_static_dir = Path(__file__).resolve().parent / "static"
if _static_dir.is_dir():
    app.mount(
        "/static", StaticFiles(directory=str(_static_dir), html=True), name="static"
    )


# ──────────────────────────────────────────────────────────────────────────────
# Helpers
# ──────────────────────────────────────────────────────────────────────────────


def verify_hmac(payload_bytes: bytes, signature: str) -> bool:
    """Verify HMAC-SHA256 signature on incoming Android payloads."""
    expected = hmac.new(
        settings.HMAC_SECRET.encode("utf-8"),
        payload_bytes,
        hashlib.sha256,
    ).hexdigest()
    return hmac.compare_digest(expected, signature)


SIG_MAX_AGE_S = 300
SIG_MAX_FUTURE_S = 30  # the phone corrects its clock from signed LAPTOP_STATUS.timestamp
_SEEN_SIG_MAX = 10_000
_seen_signatures: OrderedDict[str, float] = OrderedDict()
_seen_lock = threading.Lock()
_ml_device_locks: defaultdict[str, threading.Lock] = defaultdict(threading.Lock)
_ml_locks_guard = threading.Lock()


def _get_ml_device_lock(device_id: str) -> threading.Lock:
    with _ml_locks_guard:
        return _ml_device_locks[device_id]


def _remember_signature(sig: str) -> bool:
    """False if this exact signed frame was already accepted inside the validity window (replay)."""
    now = time.time()
    cutoff = now - (SIG_MAX_AGE_S + SIG_MAX_FUTURE_S)
    with _seen_lock:
        while _seen_signatures:
            _, oldest_seen = next(iter(_seen_signatures.items()))
            if oldest_seen < cutoff or len(_seen_signatures) >= _SEEN_SIG_MAX:
                _seen_signatures.popitem(last=False)
            else:
                break
        if sig in _seen_signatures:
            return False
        _seen_signatures[sig] = now
        return True


def _sign_outgoing(msg: dict) -> dict:
    """Sign hub→phone ML messages so the phone can reject injected models (same canonical form as the phone:
    raw UTF-8, which is what Kotlin canonicalJson writes)."""
    canonical = json.dumps(msg, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    sig = hmac.new(settings.HMAC_SECRET.encode("utf-8"), canonical, hashlib.sha256).hexdigest()
    return {**msg, "hmac_signature": sig}


def _handle_ml_sync(data: dict) -> dict:
    """Store a phone's labelled samples (idempotent by id) and its current model; reply with the ids kept."""
    samples = data.get("samples")
    device_id = data.get("device_id")
    if not isinstance(samples, list) or not isinstance(device_id, str) or not device_id or len(device_id) > 128:
        return {"error": "invalid_ml_sync"}
    if len(samples) > ml_store.MAX_BATCH:
        return {"error": "batch_too_large"}
    if data.get("spec_version") != ML_SPEC["spec_version"] or not db:
        return {"type": "ML_SAMPLES_ACK", "ids": []}
    n = len(ML_SPEC["features"])
    adapter_n = ml_store.adapter_param_count(ML_SPEC)
    spec_ver = int(ML_SPEC["spec_version"])
    good = [s for s in samples if isinstance(s, dict) and ml_store.valid_sample(s, n)]
    with _get_ml_device_lock(device_id):
        ids = ml_store.upsert_samples(db, device_id, good, spec_version=spec_ver)
        model = data.get("current_model")
        if isinstance(model, dict) and isinstance(model.get("version"), str) and 0 < len(model["version"]) <= 64 \
                and ml_store.finite_numbers(model.get("weights"), adapter_n) and ml_store.finite_numbers([model.get("bias")], 1):
            ml_store.save_model(
                db, device_id, model["version"], "device", model["weights"], model["bias"], spec_version=spec_ver
            )
    return {"type": "ML_SAMPLES_ACK", "ids": ids}


def _maybe_retrain(device_id) -> Optional[dict]:
    """Retrain on this device's labels when enough new ones arrived; returns a MODEL_UPDATE or None."""
    if not db or not isinstance(device_id, str) or not device_id:
        return None
    spec_ver = int(ML_SPEC["spec_version"])
    try:
        with _get_ml_device_lock(device_id):
            samples = ml_store.labelled_samples(db, device_id, spec_version=spec_ver)
            since = ml_store.last_training_ts(db, device_id)
            n_new = sum(1 for s in samples if since is None or s["ts"] > since)
            if not ml_train.should_retrain(len(samples), n_new, ML_SPEC):
                return None
            w, b, _ = ml_store.latest_weights(db, device_id, ML_SPEC)
            r = ml_train.train(samples, w, b, ML_SPEC)
            version = f"hub-{device_id}-{int(time.time())}"
            ml_store.save_model(
                db,
                device_id,
                version,
                "hub",
                r["weights"],
                r["bias"],
                max(s["ts"] for s in samples),
                spec_version=spec_ver,
            )
            return {"type": "MODEL_UPDATE", "version": version, "spec_version": spec_ver, **r}
    except Exception as exc:
        logger.warning("ML retrain failed for device %s: %s", device_id, exc)
        return None


def validate_context_object(data: dict) -> tuple[bool, str]:
    """Validate required fields in a ContextObject."""
    if not isinstance(data, dict):
        return False, "Payload must be a JSON object"
    required_top = {"metadata", "user_state", "sensor_data"}
    missing = required_top - data.keys()
    if missing:
        return False, f"Missing top-level keys: {missing}"

    meta = data.get("metadata")
    if not isinstance(meta, dict) or not isinstance(data.get("user_state"), dict) or not isinstance(data.get("sensor_data"), dict):
        return False, "Top-level fields must be JSON objects"

    meta_required = {"timestamp", "device_id", "session_id", "message_id"}
    missing_meta = meta_required - meta.keys()
    if missing_meta:
        return False, f"Missing metadata keys: {missing_meta}"

    return True, "ok"


# ──────────────────────────────────────────────────────────────────────────────
# REST Endpoints
# ──────────────────────────────────────────────────────────────────────────────


@app.get("/health", tags=["system"])
async def health_check():
    """Server liveness check."""
    return {
        "status": "ok",
        "version": "1.0.0",
        "android_connections": len(android_connections),
        "laptop_connections": len(laptop_connections),
    }


@app.get("/api/status", tags=["system"])
async def agent_status(request: FastAPIRequest):
    """Return agent availability and memory store sizes (hub machine only)."""
    _require_local_http(request)
    mem_count = await asyncio.to_thread(chroma.count) if chroma else 0
    log_count = await asyncio.to_thread(db.count_logs) if db else 0
    return {
        "agents": orchestrator.agent_status() if orchestrator else {},
        "memory_count": mem_count,
        "kpi_log_count": log_count,
    }


@app.get("/api/logs", tags=["kpi"])
async def export_logs(
    request: FastAPIRequest,
    start_date: Optional[str] = Query(
        None, description="ISO date filter e.g. 2026-01-01"
    ),
    limit: int = Query(1000, ge=1, le=10000),
):
    """Export KPI logs as JSON (hub machine only)."""
    _require_local_http(request)
    if db is None:
        raise HTTPException(status_code=503, detail="Database not ready")
    rows = await asyncio.to_thread(db.export_logs, start_date=start_date, limit=limit)
    return {"count": len(rows), "logs": rows}


@app.get("/api/my-data", tags=["privacy"])
async def get_my_data(request: FastAPIRequest):
    """Return all locally persisted user data (hub machine only)."""
    _require_local_http(request)
    if db is None:
        raise HTTPException(status_code=503, detail="Database not ready")
    data = await asyncio.to_thread(db.get_my_data)
    data["memory_count"] = await asyncio.to_thread(chroma.count) if chroma else 0
    return data


@app.delete("/api/my-data", tags=["privacy"])
async def delete_my_data(request: FastAPIRequest):
    """Erase all stored user data on the hub (hub machine only)."""
    _require_local_http(request)
    if db is None:
        raise HTTPException(status_code=503, detail="Database not ready")
    if orchestrator:
        await orchestrator.drain_background_tasks()
        orchestrator.last_laptop_media = None
        orchestrator.last_laptop_page = None
        orchestrator.last_phone_media = None
        orchestrator.last_phone_page = None
    deleted_tables = await asyncio.to_thread(db.delete_my_data)
    deleted_memories = await asyncio.to_thread(chroma.clear_all) if chroma else 0
    conn_mgr.latest_contexts.clear()
    with _recent_lock:
        conn_mgr.recent_apps_history.clear()
        conn_mgr.recent_tabs_history.clear()
    conn_mgr.last_notified_laptop_url = None
    conn_mgr.last_notified_laptop_by_device.clear()
    conn_mgr.last_notified_laptop_timestamp = 0
    return {
        "status": "deleted",
        "deleted_tables": deleted_tables,
        "deleted_memories": deleted_memories,
    }


_ONNX_MODEL_DIR = Path(__file__).resolve().parent / "models" / "onnx"
_ONNX_MODEL_PATH = _ONNX_MODEL_DIR / "friday_burnout_roberta_lora.onnx"
_ONNX_META_PATH = _ONNX_MODEL_DIR / "friday_burnout_roberta_lora.meta.json"


def _read_onnx_meta_sync() -> dict:
    """Fail-closed ONNX metadata reader: requires both .onnx binary and valid 64-hex sha256."""
    if not (_ONNX_MODEL_PATH.is_file() and _ONNX_META_PATH.is_file()):
        return _sign_outgoing({"available": False})
    try:
        meta = json.loads(_ONNX_META_PATH.read_text(encoding="utf-8"))
        sha = meta.get("sha256")
        if not (isinstance(sha, str) and len(sha) == 64 and all(c in "0123456789abcdefABCDEF" for c in sha)):
            return _sign_outgoing({"available": False})
        return _sign_outgoing(
            {
                "available": True,
                "version": str(meta.get("version") or "roberta-burnout-lora-int8-v1"),
                "sha256": sha.lower(),
                "size_bytes": _ONNX_MODEL_PATH.stat().st_size,
            }
        )
    except Exception:
        return _sign_outgoing({"available": False})


@app.get("/api/models/roberta-burnout-lora.meta", tags=["ml"])
async def roberta_lora_model_meta(request: FastAPIRequest):
    """Return signed metadata and SHA-256 checksum for the quantized RoBERTa-Burnout-LoRA ONNX bundle."""
    if settings.ENFORCE_HMAC and not (_is_local_connection(request) or _verify_auth_headers(request)):
        raise HTTPException(status_code=403, detail="Authentication required")
    return await asyncio.to_thread(_read_onnx_meta_sync)


@app.get("/api/models/roberta-burnout-lora.onnx", tags=["ml"])
async def roberta_lora_model_download(request: FastAPIRequest):
    """Stream the quantized RoBERTa-Burnout-LoRA INT8 ONNX model to authenticated Android clients."""
    if settings.ENFORCE_HMAC and not (_is_local_connection(request) or _verify_auth_headers(request)):
        raise HTTPException(status_code=403, detail="Authentication required")
    meta = await asyncio.to_thread(_read_onnx_meta_sync)
    if not meta.get("available"):
        raise HTTPException(status_code=404, detail="RoBERTa LoRA ONNX model not exported on hub")
    return FileResponse(
        path=str(_ONNX_MODEL_PATH),
        media_type="application/octet-stream",
        filename=_ONNX_MODEL_PATH.name,
    )


@app.post("/api/onboarding/complete", tags=["onboarding"])
async def onboarding_complete(request: FastAPIRequest):
    """Receive onboarding completion notification from local or authenticated Android client."""
    if settings.ENFORCE_HMAC and not (_is_local_connection(request) or _verify_auth_headers(request)):
        raise HTTPException(status_code=403, detail="Authentication required")
    try:
        body = await request.json()
    except Exception:
        raise HTTPException(status_code=400, detail="Invalid JSON body")
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="Body must be a JSON object")

    device_id = str(body.get("device_id") or "unknown")[:128]
    modules_count = as_int(body.get("modules_enabled"), 0)

    logger.info(
        "Onboarding complete: device=%s, modules_enabled=%s",
        device_id,
        modules_count,
    )

    if db:
        await asyncio.to_thread(
            db.log_session_event,
            session_id=f"onboarding_{device_id}",
            device_id=device_id,
            event_type="onboarding_complete",
            is_offline=False,
            latency_ms=0,
        )

    return {
        "status": "ok",
        "device_id": device_id,
        "modules_acknowledged": modules_count,
        "message": "Onboarding configuration received. FRIDAY backend ready.",
    }


# ──────────────────────────────────────────────────────────────────────────────
# Cross-Device Handoff
# ──────────────────────────────────────────────────────────────────────────────

BROWSER_PACKAGES = {
    "com.android.chrome",
    "com.sec.android.app.sbrowser",
    "org.mozilla.firefox",
    "com.google.android.youtube",
}


async def handle_device_disconnect(device_id: str):
    """Flag PENDING_HANDOFF on Android disconnect if a browser/media session was active."""
    if not db:
        return

    last_ctx = await asyncio.to_thread(db.get_latest_context, device_id)
    active_app = last_ctx.get("active_app", "")
    active_page = last_ctx.get("active_page")
    raw_data = last_ctx.get("raw", {})
    items = (raw_data.get("sensor_data") or {}).get("items", [])

    if active_app in BROWSER_PACKAGES or active_page or items:
        context_summary = json.dumps(
            {
                "active_app": active_app,
                "active_page": active_page,
                "active_media": last_ctx.get("active_media"),
                "items": items,
                "device_id": device_id,
                "disconnect_ts": int(time.time() * 1000),
            }
        )
        await asyncio.to_thread(
            db.set_handoff_state,
            device_id,
            status="PENDING_HANDOFF",
            context_json=context_summary,
        )
        logger.info("PENDING_HANDOFF flagged for %s (items_count=%d)", device_id, len(items))

        handoff_payload = {
            "type": "PENDING_HANDOFF",
            "user_id": device_id,
            "active_app": active_app,
            "active_page": active_page,
            "items": items,
            "timestamp": int(time.time() * 1000),
        }
        for _, l_ws in list(laptop_connections.items()):
            try:
                await l_ws.send_json(handoff_payload)
            except Exception:
                pass


@app.post("/api/handoff/simulate_disconnect", tags=["continuity"])
async def simulate_disconnect(request: FastAPIRequest):
    """Demo-only endpoint (hub machine + DEBUG mode only)."""
    _require_local_http(request)
    if not settings.DEBUG:
        raise HTTPException(status_code=404, detail="Simulation endpoint disabled in production mode.")
    demo_id = "demo_samsung_phone"
    mock_ctx = {
        "metadata": {
            "session_id": demo_id,
            "device_id": demo_id,
            "message_id": f"msg_sim_{int(time.time())}",
            "timestamp": int(time.time() * 1000),
        },
        "sensor_data": {
            "focused_app": "com.android.chrome",
            "active_page": {
                "title": "DBMS Assignment Submission",
                "url": f"http://localhost:{settings.PORT}/static/assignment_submit.html",
            },
            "items": [
                {
                    "title": "DBMS Assignment Submission",
                    "url": f"http://localhost:{settings.PORT}/static/assignment_submit.html",
                    "app": "com.android.chrome",
                    "type": "Assignment Submission",
                },
                {
                    "title": "WhatsApp Web",
                    "url": "https://web.whatsapp.com",
                    "app": "com.whatsapp",
                    "type": "Messaging",
                },
                {
                    "title": "Gmail Inbox",
                    "url": "https://mail.google.com",
                    "app": "com.google.android.gm",
                    "type": "Email",
                },
                {
                    "title": "Samsung InnovaeX Portal",
                    "url": "https://innovaeX.samsung.com",
                    "app": "com.sec.android.app.sbrowser",
                    "type": "InnovaeX Portal",
                },
            ],
        },
        "user_state": {"stress_score": 0},
    }
    if db:
        await asyncio.to_thread(db.save_context_snapshot, demo_id, json.dumps(mock_ctx), time.time())

    await handle_device_disconnect(demo_id)
    return {
        "status": "simulated",
        "message": "PENDING_HANDOFF with mock sites flagged and broadcast.",
    }


@app.get("/api/telemetry", tags=["telemetry"])
async def get_telemetry(
    request: FastAPIRequest,
    session_id: Optional[str] = Query(None),
):
    """Get real-time telemetry data (hub machine only)."""
    _require_local_http(request)
    ctx = None
    if session_id and session_id in latest_contexts:
        ctx = latest_contexts[session_id]
    elif latest_contexts:
        ctx = list(latest_contexts.values())[-1]

    if ctx:
        sensor = ctx.get("sensor_data") or {}
        user_state = ctx.get("user_state") or {}
        active_task = ctx.get("active_task")

        app_switches = as_int(sensor.get("app_switches"), 0)
        notif_count = as_int(sensor.get("notification_count"), 0)
        focus_efficiency = 100 - min(
            int((app_switches / 15 * 50) + (notif_count / 10 * 40)), 90
        )

        active_task_payload = None
        if isinstance(active_task, dict):
            deadline_str = active_task.get("deadline")
            time_left = ""
            if deadline_str:
                try:
                    deadline = datetime.fromisoformat(
                        str(deadline_str).replace("Z", "+00:00")
                    )
                    if deadline.tzinfo is None:
                        deadline = deadline.replace(tzinfo=timezone.utc)
                    now = datetime.now(timezone.utc)
                    diff = deadline - now
                    if diff.total_seconds() < 0:
                        time_left = "Overdue"
                    else:
                        hours = int(diff.total_seconds() // 3600)
                        mins = int((diff.total_seconds() % 3600) // 60)
                        time_left = f"{hours}h {mins}m left" if hours > 0 else f"{mins}m left"
                except Exception:
                    time_left = "Approaching deadline"
            progress = max(0.0, min(as_float(active_task.get("progress"), 0.0), 1.0))
            active_task_payload = {
                "title": active_task.get("description") or active_task.get("name") or "Active Task",
                "timeLeft": time_left,
                "completionPct": int(progress * 100),
                "totalSegments": 5,
                "activeSegments": int(progress * 5),
                "checklist": active_task.get("checklist") or [],
            }

        media_handoff_payload = None
        last_phone_media = (
            getattr(orchestrator, "last_phone_media", None) if orchestrator else None
        )
        if last_phone_media:
            media_handoff_payload = {
                "provider": last_phone_media.get("provider", "youtube"),
                "video_id": last_phone_media.get("video_id", ""),
                "title": last_phone_media.get("title", "YouTube Video"),
                "playback_timestamp_seconds": as_int(
                    last_phone_media.get("playback_timestamp_seconds"), 0
                ),
            }

        active_reading_payload = None
        last_phone_page = (
            getattr(orchestrator, "last_phone_page", None) if orchestrator else None
        )
        if last_phone_page:
            active_reading_payload = {
                "title": last_phone_page.get("title", "Active Webpage"),
                "timeLabel": "Resume reading",
                "completionPct": last_phone_page.get("completionPct"),
                "url": last_phone_page.get("url", ""),
            }

        recent_apps = []
        for recent_app in _recent_apps_snapshot():
            elapsed = int(time.time() - recent_app["timestamp"])
            if elapsed < 60:
                time_str = "Just now"
            elif elapsed < 3600:
                time_str = f"{elapsed // 60}m ago"
            else:
                time_str = f"{elapsed // 3600}h ago"
            recent_apps.append(
                {
                    "name": recent_app["name"],
                    "icon": recent_app["icon"],
                    "time": time_str,
                    "color": recent_app["color"],
                }
            )

        recent_tabs = _recent_tabs_snapshot()

        return {
            "stressScore": int(user_state["stress_score"])
            if "stress_score" in user_state and user_state["stress_score"] is not None
            else None,
            "focusEfficiency": focus_efficiency,
            "activeTask": active_task_payload,
            "mediaHandoff": media_handoff_payload,
            "activeReading": active_reading_payload,
            "pendingStates": get_dynamic_pending_states(ctx),
            "recentApps": recent_apps,
            "recentTabs": recent_tabs,
        }

    return {
        "stressScore": None,
        "focusEfficiency": None,
        "activeTask": None,
        "mediaHandoff": None,
        "activeReading": None,
        "pendingStates": [],
        "recentApps": [],
        "recentTabs": [],
    }


# ──────────────────────────────────────────────────────────────────────────────
# Inactivity summary helper
# ──────────────────────────────────────────────────────────────────────────────


async def execute_hub_context_summary_generation(raw_payload: str) -> str:
    """Summarize missed notifications, checking crisis language before any LLM call."""
    if detect_crisis(raw_payload):
        return HELPLINE_MESSAGE

    system_prompt = (
        "You are FRIDAY, an empathetic AI assistant. "
        "The user has been away from their device. Below is a batch of notifications they missed. "
        "Summarize these notifications in a single concise, friendly, and structured sentence or two. "
        "Highlight any critical action items or key updates."
    )
    user_prompt = f"Missed notifications:\n{raw_payload}"

    try:
        async with shared_state.get_ollama_lock():
            async with httpx.AsyncClient(timeout=settings.LLM_TIMEOUT) as client:
                resp = await client.post(
                    f"{settings.OLLAMA_BASE_URL}/api/generate",
                    json={
                        "model": settings.PRIMARY_LLM_MODEL,
                        "prompt": f"<system>{system_prompt}</system>\n{user_prompt}",
                        "stream": False,
                        "options": {"temperature": 0.5, "num_predict": 120},
                    },
                )
                resp.raise_for_status()
                summary = resp.json().get("response", "").strip()
                if summary:
                    return summary
    except Exception as exc:
        logger.warning("Ollama digest generation failed: %s. Using rule-based fallback.", exc)

    lines = [line.strip() for line in raw_payload.split("\n") if line.strip()]
    if not lines:
        return "You had no notifications during this period of inactivity."

    app_counts: dict[str, int] = {}
    for line in lines:
        if line.startswith("[App: ") and "]" in line:
            app_name = line.split("]")[0].replace("[App: ", "").split(".")[-1]
            app_counts[app_name] = app_counts.get(app_name, 0) + 1

    if not app_counts:
        return f"While you were away, you missed {len(lines)} updates."

    summary_parts = [f"{count} from {app}" for app, count in app_counts.items()]
    return (
        f"While you were away, you missed {len(lines)} updates: "
        + ", ".join(summary_parts)
        + "."
    )


# ──────────────────────────────────────────────────────────────────────────────
# WebSocket — Android
# ──────────────────────────────────────────────────────────────────────────────


@app.websocket("/ws/android")
async def android_ws(websocket: WebSocket):
    """Persistent WebSocket for Android sensor stream."""
    await websocket.accept()
    if settings.hmac_secret_is_default and not _is_local_connection(websocket):
        logger.warning(
            "Rejected LAN Android connection: FRIDAY_HMAC_SECRET is still the public default. "
            "Set a random secret on the hub and enter it in the Android app (Settings > Hub secret)."
        )
        try:
            await websocket.send_json({"error": "hub_secret_not_configured"})
        finally:
            await websocket.close(code=1008)
        return
    device_id = None
    msg_counter = 0
    ws_authenticated = not settings.ENFORCE_HMAC or _verify_auth_headers(websocket)

    logger.info("Android WebSocket connected (preauth=%s)", ws_authenticated)

    try:
        await websocket.send_json(_laptop_status_payload(include_tabs=ws_authenticated))
    except Exception:
        pass

    if ws_authenticated:
        lm = getattr(orchestrator, "last_laptop_media", None) if orchestrator else None
        lp = getattr(orchestrator, "last_laptop_page", None) if orchestrator else None
        if lm or lp:
            try:
                await push_laptop_leftover_notification("connecting_device", websocket)
            except Exception as exc:
                logger.warning("Failed to push leftover on connect: %s", exc)

    try:
        while True:
            raw = await asyncio.wait_for(websocket.receive_text(), timeout=60.0)

            try:
                data = json.loads(raw)
            except json.JSONDecodeError:
                await websocket.send_json({"error": "invalid JSON"})
                continue

            if not isinstance(data, dict):
                await websocket.send_json({"error": "JSON payload must be an object"})
                continue

            # Authenticate incoming frames before inspecting/acting on any message type.
            sig = data.pop("hmac_signature", None)
            if settings.ENFORCE_HMAC:
                # Every frame must be signed; sig_ts (inside the signed body) bounds replay to a 300 s window.
                if not (isinstance(sig, str) and sig):
                    await websocket.send_json({"error": "HMAC signature required"})
                    continue
                canonical_ascii = json.dumps(
                    data, sort_keys=True, separators=(",", ":")
                ).encode("utf-8")
                canonical_utf8 = json.dumps(
                    data, sort_keys=True, separators=(",", ":"), ensure_ascii=False
                ).encode("utf-8")
                if not (verify_hmac(canonical_ascii, sig) or verify_hmac(canonical_utf8, sig)):
                    await websocket.send_json({"error": "HMAC verification failed"})
                    continue
                sig_ts = data.get("sig_ts")
                age = time.time() - sig_ts if isinstance(sig_ts, int) and not isinstance(sig_ts, bool) else None
                if age is None or age > SIG_MAX_AGE_S or age < -SIG_MAX_FUTURE_S:
                    await websocket.send_json({"error": "HMAC signature expired"})
                    continue
                if not _remember_signature(sig):
                    await websocket.send_json({"error": "HMAC signature replayed"})
                    continue
                if not ws_authenticated:
                    ws_authenticated = True
                    try:
                        await websocket.send_json(_laptop_status_payload())
                    except Exception:
                        pass
            data.pop("sig_ts", None)
            data.pop("sig_nonce", None)

            msg_type = data.get("type", "")
            if msg_type == "feedback":
                action_id = data.get("action_id")
                user_reaction = data.get("user_reaction")
                if isinstance(action_id, str) and action_id and isinstance(user_reaction, str) and user_reaction and orchestrator:
                    await orchestrator.record_feedback(
                        action_id=action_id, reaction=user_reaction
                    )
                    logger.info("Android RLHF feedback: %s → %s", action_id, user_reaction)

                    if action_id.startswith("act_media_handoff"):
                        for _, ctx in list(latest_contexts.items()):
                            (ctx.get("sensor_data") or {})["active_media"] = None
                        if getattr(orchestrator, "last_laptop_media", None):
                            orchestrator.last_laptop_media = None
                        if db:
                            await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_media")
                    elif action_id.startswith("act_page_handoff"):
                        for _, ctx in list(latest_contexts.items()):
                            (ctx.get("sensor_data") or {})["active_page"] = None
                        if getattr(orchestrator, "last_laptop_page", None):
                            orchestrator.last_laptop_page = None
                        if db:
                            await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_page")
                continue

            if msg_type == "LIVE_TRACKER_SIGNAL":
                logger.info("Live tracker update received for app=%s", data.get("package_id"))
                continue

            if msg_type == "BATCH_SUMMARY_REQUEST":
                raw_payload = data.get("raw_payload")
                safe_payload = raw_payload if isinstance(raw_payload, str) else ""
                logger.info("Batch summary request received (length=%d)", len(safe_payload))
                summary = await execute_hub_context_summary_generation(safe_payload)
                await websocket.send_json(
                    {
                        "type": "INACTIVITY_DIGEST_RESPONSE",
                        "summary": summary,
                    }
                )
                continue

            if msg_type == "sync_request":
                logger.info("Sync request received from Android app")
                lm = getattr(orchestrator, "last_laptop_media", None) if orchestrator else None
                lp = getattr(orchestrator, "last_laptop_page", None) if orchestrator else None

                tasks = []
                if lm:
                    tasks.append((lm.get("timestamp", 0), "media", lm))
                if lp:
                    tasks.append((lp.get("timestamp", 0), "page", lp))

                if tasks:
                    tasks.sort(key=lambda x: x[0], reverse=True)
                    most_recent = tasks[0]
                    if most_recent[1] == "media":
                        lm = most_recent[2]
                        try:
                            await websocket.send_json(
                                {
                                    "type": "MEDIA_HANDOFF",
                                    "action_id": f"act_media_handoff_{int(time.time())}",
                                    "message": f"Resume watching: {lm.get('title')}",
                                    "agent": "Continuity",
                                    "score": 95.0,
                                    "provider": "youtube",
                                    "video_id": lm.get("video_id", ""),
                                    "playback_timestamp_seconds": lm.get(
                                        "playback_timestamp_seconds", 0
                                    ),
                                    "timestamp": int(time.time() * 1000),
                                }
                            )
                        except Exception as exc:
                            logger.warning("Failed to send media handoff during sync: %s", exc)
                    else:
                        lp = most_recent[2]
                        try:
                            await websocket.send_json(
                                {
                                    "type": "PAGE_HANDOFF",
                                    "action_id": f"act_page_handoff_{int(time.time())}",
                                    "message": f"Resume reading: {lp.get('title')}",
                                    "agent": "Continuity",
                                    "score": 95.0,
                                    "url": lp.get("url", ""),
                                    "timestamp": int(time.time() * 1000),
                                }
                            )
                        except Exception as exc:
                            logger.warning("Failed to send page handoff during sync: %s", exc)
                continue

            if msg_type in (
                "app_switch",
                "typing_metrics",
                "notification",
                "biometric_baseline",
            ):
                if msg_type == "app_switch":
                    package_name = data.get("package_name") or data.get("package_id")
                    if package_name:
                        await asyncio.to_thread(update_recent_apps, package_name)
                continue

            if msg_type == "AMBIENT_CONTEXT_UPDATE":
                payload = data.get("payload", {})
                if not isinstance(payload, dict):
                    continue
                active_app = payload.get("active_app", "")
                if active_app:
                    await asyncio.to_thread(update_recent_apps, active_app)
                if db and device_id:
                    ambient_snapshot = {
                        "metadata": {
                            "session_id": device_id,
                            "device_id": device_id,
                            "message_id": f"ambient_{int(time.time())}",
                            "timestamp": int(time.time() * 1000),
                        },
                        "sensor_data": {"focused_app": active_app},
                        "user_state": {"stress_score": 0},
                    }
                    await asyncio.to_thread(
                        db.save_context_snapshot,
                        device_id,
                        json.dumps(ambient_snapshot),
                        time.time(),
                    )
                continue

            if msg_type == "ML_SAMPLES_SYNC":
                ack = await asyncio.to_thread(_handle_ml_sync, data)
                await websocket.send_json(ack)
                if ack.get("ids"):
                    update = await asyncio.to_thread(_maybe_retrain, data.get("device_id"))
                    if update:
                        await websocket.send_json(_sign_outgoing(update))
                continue

            if msg_type == "ML_RESET":
                reset_device = data.get("device_id")
                # ACK only after a real delete under the device's ML lock so concurrent retrains cannot resurrect rows.
                if not (isinstance(reset_device, str) and reset_device and db):
                    await websocket.send_json({"error": "ml_reset_failed"})
                    continue
                def _locked_delete(dev_id: str):
                    with _get_ml_device_lock(dev_id):
                        ml_store.delete_device(db, dev_id)
                await asyncio.to_thread(_locked_delete, reset_device)
                await websocket.send_json({"type": "ML_RESET_ACK"})
                continue

            ok, reason = validate_context_object(data)
            if not ok:
                logger.debug("Non-ContextObject message skipped: %s", reason)
                continue

            device_id = data["metadata"]["device_id"]
            await conn_mgr.add_android(device_id, websocket)
            session_id = data["metadata"]["session_id"]

            prev_context = latest_contexts.get(session_id)
            latest_contexts[session_id] = data

            if db:
                await asyncio.to_thread(
                    db.save_context_snapshot, session_id, json.dumps(data), time.time()
                )

            sensor = data.get("sensor_data") or {}
            focused_app = sensor.get("focused_app")
            if focused_app:
                await asyncio.to_thread(update_recent_apps, focused_app)
            active_page = sensor.get("active_page")
            if isinstance(active_page, dict):
                await asyncio.to_thread(update_recent_tabs, active_page.get("title"), active_page.get("url"))
                if orchestrator:
                    orchestrator.last_phone_page = active_page
            active_media = sensor.get("active_media")
            if isinstance(active_media, dict) and orchestrator:
                orchestrator.last_phone_media = active_media

            for _, l_ws in list(laptop_connections.items()):
                try:
                    await l_ws.send_json(
                        {
                            "type": "TELEMETRY_UPDATE",
                            "timestamp": int(time.time() * 1000),
                        }
                    )
                except Exception:
                    pass

            prev_sensor = (prev_context.get("sensor_data") or {}) if prev_context else {}
            prev_page = prev_sensor.get("active_page")
            if isinstance(prev_page, dict) and not active_page:
                title = prev_page.get("title", "Active Page")
                url = prev_page.get("url", "")
                action_id = f"act_page_handoff_{int(time.time())}"
                logger.info("Phone left page -> pushing handoff to laptops")
                for l_sid, l_ws in list(laptop_connections.items()):
                    try:
                        await l_ws.send_json(
                            {
                                "type": "SHOW_CONTINUITY",
                                "action_id": action_id,
                                "url": url,
                                "content": {
                                    "title": "Leftover Task on Phone",
                                    "message": f"Resume reading: {title}",
                                },
                                "timestamp": int(time.time() * 1000),
                            }
                        )
                    except Exception as exc:
                        logger.warning("Failed to push page handoff to laptop %s: %s", l_sid, exc)

            prev_media = prev_sensor.get("active_media")
            if isinstance(prev_media, dict) and not active_media:
                title = prev_media.get("title", "Active Video")
                vid = prev_media.get("video_id", "")
                playback_time = prev_media.get("playback_timestamp_seconds", 0)
                url = (
                    f"https://www.youtube.com/watch?v={vid}&t={playback_time}s"
                    if vid
                    else "https://www.youtube.com"
                )
                action_id = f"act_media_handoff_{int(time.time())}"
                logger.info("Phone left media -> pushing handoff to laptops")
                for l_sid, l_ws in list(laptop_connections.items()):
                    try:
                        await l_ws.send_json(
                            {
                                "type": "SHOW_CONTINUITY",
                                "action_id": action_id,
                                "url": url,
                                "content": {
                                    "title": "Leftover Video on Phone",
                                    "message": f"Resume watching: {title}",
                                },
                                "timestamp": int(time.time() * 1000),
                            }
                        )
                    except Exception as exc:
                        logger.warning("Failed to push media handoff to laptop %s: %s", l_sid, exc)

            is_offline_replay = bool(data.get("is_offline_replay", False))

            if db:
                await asyncio.to_thread(
                    db.log_session_event,
                    session_id=session_id,
                    device_id=device_id,
                    event_type="context_received",
                    is_offline=is_offline_replay,
                    latency_ms=0,
                )

            t0 = time.time()
            response = await orchestrator.process(data) if orchestrator else None
            latency = int((time.time() - t0) * 1000)

            if db and not is_offline_replay:
                await asyncio.to_thread(
                    db.log_session_event,
                    session_id=session_id,
                    device_id=device_id,
                    event_type="response_sent",
                    is_offline=False,
                    latency_ms=latency,
                )

            if response:
                await websocket.send_json(response)

            msg_counter += 1
            if msg_counter % 100 == 0:
                await websocket.send_json({"type": "ACK", "count": msg_counter})

    except asyncio.TimeoutError:
        logger.warning("Android connection timed out (no heartbeat for 60 s)")
    except WebSocketDisconnect:
        logger.info("Android disconnected: %s", device_id)
    except Exception as exc:
        logger.exception("Android WS error: %s", exc)
    finally:
        if device_id:
            removed = await conn_mgr.remove_android(device_id, expected_ws=websocket)
            if removed:
                conn_mgr.last_notified_laptop_by_device.pop(device_id, None)
                await handle_device_disconnect(device_id)


# ──────────────────────────────────────────────────────────────────────────────
# WebSocket — Laptop
# ──────────────────────────────────────────────────────────────────────────────


@app.websocket("/ws/laptop")
async def laptop_ws(websocket: WebSocket):
    """Persistent WebSocket for Laptop Chrome Extension (local hub only)."""
    if not _is_local_connection(websocket) or not _is_allowed_ws_origin(
        websocket.headers.get("origin")
    ):
        await websocket.close(code=1008, reason="Laptop socket restricted to local extension")
        return

    await websocket.accept()
    session_id = None
    logger.info("Laptop WebSocket connected")

    try:
        raw = await asyncio.wait_for(websocket.receive_text(), timeout=30.0)
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            await websocket.send_json({"error": "invalid JSON"})
            await websocket.close(code=1003, reason="Invalid JSON registration")
            return

        if not isinstance(data, dict):
            await websocket.send_json({"error": "Registration must be a JSON object"})
            await websocket.close(code=1003, reason="Invalid registration")
            return

        session_id = data.get("session_id") or f"laptop_{int(time.time())}"
        await conn_mgr.add_laptop(session_id, websocket)
        logger.info("Laptop registered session: %s", session_id)
        await websocket.send_json({"type": "REGISTERED", "session_id": session_id})
        await broadcast_laptop_status()

        while True:
            raw = await asyncio.wait_for(websocket.receive_text(), timeout=120.0)
            try:
                reaction = json.loads(raw)
            except json.JSONDecodeError:
                await websocket.send_json({"error": "invalid JSON"})
                continue

            if not isinstance(reaction, dict):
                continue

            msg_type = reaction.get("type")
            if msg_type == "PING":
                await websocket.send_json({"type": "PONG", "timestamp": int(time.time() * 1000)})
                continue

            if msg_type == "LAPTOP_MEDIA_UPDATE":
                active_media = reaction.get("active_media")
                if isinstance(active_media, dict) and orchestrator:
                    orchestrator.last_laptop_media = active_media
                    logger.info("Updated last laptop media state")

            elif msg_type == "LAPTOP_PAGE_UPDATE":
                active_page = reaction.get("active_page")
                if isinstance(active_page, dict) and orchestrator:
                    orchestrator.last_laptop_page = active_page
                    logger.info("Updated last laptop page state")

            elif msg_type == "USER_FEEDBACK_LOOP":
                event_name = reaction.get("event")
                metadata = reaction.get("metadata") or {}
                logger.info("User feedback loop: event=%s", event_name)

                if event_name == "MEDIA_HANDOFF_EXECUTED":
                    vid = metadata.get("video_id")
                    for _, ctx in list(latest_contexts.items()):
                        sensor = ctx.get("sensor_data") or {}
                        am = sensor.get("active_media")
                        if am and am.get("video_id") == vid:
                            sensor["active_media"] = None
                    if (
                        orchestrator
                        and getattr(orchestrator, "last_laptop_media", None)
                        and orchestrator.last_laptop_media.get("video_id") == vid
                    ):
                        orchestrator.last_laptop_media = None
                    if (
                        orchestrator
                        and getattr(orchestrator, "last_phone_media", None)
                        and orchestrator.last_phone_media.get("video_id") == vid
                    ):
                        orchestrator.last_phone_media = None
                    if db:
                        await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_media")

                elif event_name == "PAGE_HANDOFF_EXECUTED":
                    url = metadata.get("url")
                    for _, ctx in list(latest_contexts.items()):
                        sensor = ctx.get("sensor_data") or {}
                        ap = sensor.get("active_page")
                        if ap and ap.get("url") == url:
                            sensor["active_page"] = None
                    if (
                        orchestrator
                        and getattr(orchestrator, "last_laptop_page", None)
                        and orchestrator.last_laptop_page.get("url") == url
                    ):
                        orchestrator.last_laptop_page = None
                    if (
                        orchestrator
                        and getattr(orchestrator, "last_phone_page", None)
                        and orchestrator.last_phone_page.get("url") == url
                    ):
                        orchestrator.last_phone_page = None
                    if db:
                        await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_page")

                elif event_name in {
                    "HANDOFF_ITEM_RESTORED",
                    "HANDOFF_ALL_RESTORED",
                    "HANDOFF_DISMISSED",
                    "HANDOFF_IGNORED",
                }:
                    if db:
                        await asyncio.to_thread(db.resolve_pending_handoffs)
                        if event_name in {"HANDOFF_ALL_RESTORED", "HANDOFF_DISMISSED"}:
                            await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_page")
                            await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_media")
                    if orchestrator and event_name in {"HANDOFF_ALL_RESTORED", "HANDOFF_DISMISSED"}:
                        orchestrator.last_phone_page = None
                        orchestrator.last_phone_media = None

            action_id = reaction.get("action_id")
            user_reaction = reaction.get("user_reaction")
            if isinstance(action_id, str) and action_id and isinstance(user_reaction, str) and user_reaction and orchestrator:
                await orchestrator.record_feedback(
                    action_id=action_id, reaction=user_reaction
                )
                if action_id.startswith("act_media_handoff") and getattr(
                    orchestrator, "last_phone_media", None
                ):
                    orchestrator.last_phone_media = None
                    if db:
                        await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_media")
                elif action_id.startswith("act_page_handoff") and getattr(
                    orchestrator, "last_phone_page", None
                ):
                    orchestrator.last_phone_page = None
                    if db:
                        await asyncio.to_thread(db.clear_active_field_in_snapshots, "active_page")

    except asyncio.TimeoutError:
        logger.warning("Laptop connection timed out: %s", session_id)
    except WebSocketDisconnect:
        logger.info("Laptop disconnected: %s", session_id)
    except Exception as exc:
        logger.exception("Laptop WS error: %s", exc)
    finally:
        if session_id:
            await conn_mgr.remove_laptop(session_id, expected_ws=websocket)
            await broadcast_laptop_status()


# ──────────────────────────────────────────────────────────────────────────────
# WebSocket — Voice Transcription
# ──────────────────────────────────────────────────────────────────────────────


@app.websocket("/ws/voice")
async def voice_ws(websocket: WebSocket):
    """WebSocket endpoint for streaming voice audio or text queries from local/authenticated clients."""
    if not _is_authorized_voice_conn(websocket):
        await websocket.close(code=1008, reason="Voice socket requires local or authenticated client")
        return

    await websocket.accept()
    logger.info("Voice WebSocket connected")

    audio_buffer = bytearray()
    source_format = "wav"
    max_bytes = settings.MAX_VOICE_AUDIO_BYTES

    try:
        while True:
            message = await asyncio.wait_for(websocket.receive(), timeout=60.0)

            if message.get("type") == "websocket.disconnect":
                logger.info("Voice WebSocket client disconnected cleanly")
                break

            if "bytes" in message and message["bytes"]:
                chunk = message["bytes"]
                if len(audio_buffer) + len(chunk) > max_bytes:
                    await websocket.send_json(
                        {"type": "VOICE_ERROR", "error": "Audio payload exceeds maximum allowed size"}
                    )
                    await websocket.close(code=1009, reason="Audio payload too large")
                    break
                audio_buffer.extend(chunk)

            elif "text" in message and message["text"]:
                try:
                    data = json.loads(message["text"])
                except json.JSONDecodeError:
                    continue

                if not isinstance(data, dict):
                    continue

                msg_type = data.get("type", "")

                if msg_type == "voice_start":
                    audio_buffer = bytearray()
                    source_format = str(data.get("format", "amr"))
                    logger.info("Voice recording started (format=%s)", source_format)

                elif msg_type == "voice_end":
                    if source_format == "text":
                        text_val = str(data.get("text", ""))
                        result = {"text": text_val, "duration_ms": 0}
                    elif voice_agent is None:
                        await websocket.send_json(
                            {"type": "VOICE_ERROR", "error": "Voice transcription unavailable"}
                        )
                        audio_buffer = bytearray()
                        continue
                    else:
                        if len(audio_buffer) == 0:
                            await websocket.send_json(
                                {
                                    "type": "VOICE_TRANSCRIPTION",
                                    "text": "",
                                    "duration_ms": 0,
                                    "error": "Empty audio buffer",
                                }
                            )
                            continue

                        logger.info(
                            "Voice recording ended (%d bytes). Transcribing...",
                            len(audio_buffer),
                        )
                        result = await voice_agent.transcribe_bytes(
                            bytes(audio_buffer), source_format=source_format
                        )

                    voice_response = ""
                    if result.get("text"):
                        logger.info("Voice query transcribed (%d chars)", len(result["text"]))
                        voice_response = await generate_voice_response(result["text"])

                    response = {
                        "type": "VOICE_TRANSCRIPTION",
                        "text": result.get("text", ""),
                        "response": voice_response,
                        "duration_ms": result.get("duration_ms", 0),
                    }
                    if result.get("error"):
                        response["error"] = result["error"]

                    await websocket.send_json(response)
                    audio_buffer = bytearray()

    except asyncio.TimeoutError:
        logger.warning("Voice WebSocket timed out")
    except WebSocketDisconnect:
        logger.info("Voice WebSocket disconnected")
    except Exception as exc:
        logger.exception("Voice WS error: %s", exc)


async def generate_voice_response(text: str) -> str:
    """Generate a response for a spoken/typed query, enforcing crisis checks first."""
    if detect_crisis(text):
        return HELPLINE_MESSAGE

    context_str = "No active telemetry context available."
    loc = "unknown"
    stress: Optional[float] = None
    apps = 0
    task_name = "None"

    if latest_contexts:
        try:
            ctx = list(latest_contexts.values())[-1]
            sensor = ctx.get("sensor_data", {})
            user_state = ctx.get("user_state", {})
            active_task = ctx.get("active_task")

            loc = sensor.get("location", "unknown")
            stress = user_state.get("stress_score")
            noise = sensor.get("ambient_noise_db", "unknown")
            light = sensor.get("ambient_light_lux", "unknown")
            apps = sensor.get("app_switches", 0)
            if isinstance(active_task, dict):
                task_name = active_task.get("description") or active_task.get("name") or "None"

            context_str = (
                f"- User Current Location: {loc}\n"
                f"- User Stress Score: {stress if stress is not None else 'no data'}/100\n"
                f"- Active Working Task: {task_name}\n"
                f"- Application Switches (15m): {apps}\n"
                f"- Ambient Noise: {noise} dB\n"
                f"- Ambient Light Level: {light} lux\n"
            )
        except Exception as exc:
            logger.warning("Failed to compile telemetry context: %s", exc)

    text_lower = text.lower()
    is_memory_query = any(
        kw in text_lower
        for kw in [
            "memory",
            "remember",
            "recall",
            "history",
            "past",
            "episodes",
            "what did i do",
            "what was i doing",
            "last time",
        ]
    )

    memories_str = "No relevant memory episodes found."
    retrieved_memories = []
    if is_memory_query and chroma:
        try:
            query_term = text
            for kw in [
                "fetch data from memory",
                "fetch from memory",
                "query memory",
                "tell me my memory",
                "retrieve memory",
            ]:
                if kw in query_term.lower():
                    query_term = query_term.lower().replace(kw, "").strip()
            if not query_term:
                query_term = "work stress tasks activities"

            results = await asyncio.to_thread(
                chroma.query_memories, query_text=query_term, n_results=3
            )
            if results:
                retrieved_memories = results
                mem_lines = []
                for r in results:
                    t = r.get("text", "")
                    meta = r.get("metadata", {}) or {}
                    m_loc = meta.get("location", "unknown")
                    m_stress = meta.get("stress_score", "unknown")
                    mem_lines.append(f"- {t} (Location: {m_loc}, Stress: {m_stress})")
                memories_str = "\n".join(mem_lines)
        except Exception as exc:
            logger.warning("Failed to query Chroma in voice response: %s", exc)

    system_prompt = (
        "You are FRIDAY, an empathetic AI assistant. "
        "Answer the user's question in 1 or 2 concise, grounded sentences. "
        "Use only the real-time context and retrieved memories below; never invent data or claim to have changed device settings.\n\n"
        f"USER REAL-TIME CONTEXT:\n{context_str}"
    )
    if is_memory_query:
        system_prompt += f"\n\nUSER RETRIEVED MEMORIES:\n{memories_str}"

    response_text = None
    shared_state.set_voice_active(True)
    try:
        async with shared_state.get_ollama_lock():
            async with httpx.AsyncClient(timeout=settings.LLM_TIMEOUT) as client:
                resp = await client.post(
                    f"{settings.OLLAMA_BASE_URL}/api/generate",
                    json={
                        "model": settings.PRIMARY_LLM_MODEL,
                        "prompt": f"<system>{system_prompt}</system>\nUser voice command: {text}",
                        "stream": False,
                        "options": {"temperature": 0.5, "num_predict": 80},
                    },
                )
                resp.raise_for_status()
                response_text = resp.json().get("response", "").strip()
    except Exception as exc:
        logger.warning("Ollama voice response generation failed: %s", exc)
    finally:
        shared_state.set_voice_active(False)

    if response_text:
        return response_text

    if is_memory_query:
        if retrieved_memories:
            top_mem = retrieved_memories[0].get("text", "")
            if len(retrieved_memories) > 1:
                second_mem = retrieved_memories[1].get("text", "")
                return f"I retrieved two past records: '{top_mem}', and '{second_mem}'."
            return f"From your memory log: '{top_mem}'."
        return "No matching memory records were found."

    if any(
        kw in text_lower
        for kw in ["status", "stress", "how am i", "current state", "how is it going", "active task", "metric"]
    ):
        if stress is None:
            return "No live telemetry has been received from your phone yet."
        task_desc = (
            f"working on '{task_name}'"
            if task_name and task_name != "None"
            else "with no active task recorded"
        )
        return f"Current stress score is {stress}/100 at {loc}, {task_desc}."

    if any(kw in text_lower for kw in ["evening", "brief", "summary"]):
        if db:
            logs = await asyncio.to_thread(db.export_logs, limit=50)
            if logs:
                avg_stress = round(sum(row["stress_score"] for row in logs) / len(logs), 1)
                return f"Logged brief: {len(logs)} recorded events with an average stress score of {avg_stress}/100."
        return "No logged session data is available for a brief yet."

    if any(kw in text_lower for kw in ["silence", "quiet", "mute", "block", "do not disturb", "focus"]):
        return "The hub cannot toggle phone Do Not Disturb directly; toggle Focus Mode on your phone to mute alerts."

    return "The local LLM is offline, so I could not generate a custom answer right now."


# ──────────────────────────────────────────────────────────────────────────────
# HTTP — Voice Transcription (file upload)
# ──────────────────────────────────────────────────────────────────────────────


@app.post("/api/transcribe", tags=["voice"])
async def transcribe_audio(request: FastAPIRequest, file: UploadFile = File(...)):
    """HTTP endpoint for single-shot audio transcription (local or authenticated client)."""
    if not _is_authorized_voice_conn(request):
        raise HTTPException(status_code=403, detail="Authentication required")
    if voice_agent is None:
        raise HTTPException(status_code=503, detail="Voice transcription unavailable")

    chunks: list[bytes] = []
    total_size = 0
    max_bytes = settings.MAX_VOICE_AUDIO_BYTES
    while True:
        chunk = await file.read(65536)
        if not chunk:
            break
        total_size += len(chunk)
        if total_size > max_bytes:
            raise HTTPException(status_code=413, detail="Uploaded audio exceeds maximum size limit")
        chunks.append(chunk)

    audio_data = b"".join(chunks)
    if len(audio_data) == 0:
        raise HTTPException(status_code=400, detail="Empty audio file")

    ext = file.filename.rsplit(".", 1)[-1].lower() if file.filename and "." in file.filename else "wav"
    result = await voice_agent.transcribe_bytes(audio_data, source_format=ext)

    if result.get("error"):
        raise HTTPException(status_code=500, detail=result["error"])

    return {
        "text": result["text"],
        "duration_ms": result["duration_ms"],
    }


if __name__ == "__main__":
    uvicorn.run(
        "main:app",
        host="0.0.0.0",
        port=settings.PORT,
        reload=settings.DEBUG,
        log_level="info",
    )
