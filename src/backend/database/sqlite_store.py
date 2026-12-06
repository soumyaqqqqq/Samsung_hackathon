"""
FRIDAY - database/sqlite_store.py
KPI logging, session event tracking, encrypted local snapshots, and data-control APIs.
"""

from __future__ import annotations

import base64
import hashlib
import json
import logging
import os
import sqlite3
import stat
import threading
import time
from pathlib import Path
from typing import Optional

from ml.store import CREATE_MODELS as ML_CREATE_MODELS, CREATE_SAMPLES as ML_CREATE_SAMPLES
from cryptography.fernet import Fernet, MultiFernet

logger = logging.getLogger("friday.db.sqlite")

# ──────────────────────────────────────────────────────────────────────────────
# DDL
# ──────────────────────────────────────────────────────────────────────────────

_CREATE_KPI_LOGS = """
CREATE TABLE IF NOT EXISTS kpi_logs (
    log_id          INTEGER PRIMARY KEY AUTOINCREMENT,
    timestamp       DATETIME DEFAULT (datetime('now')),
    user_id         TEXT     NOT NULL,
    stress_score    REAL     NOT NULL,          -- 0–100
    suggested_action TEXT    NOT NULL,
    response_score  REAL     NOT NULL,          -- 0–100
    user_reaction   TEXT,                       -- 'helpful' / 'dismissed' / 'ignored' / NULL
    agent_type      TEXT     NOT NULL
);
"""

_CREATE_SESSION_EVENTS = """
CREATE TABLE IF NOT EXISTS session_events (
    event_id    INTEGER PRIMARY KEY AUTOINCREMENT,
    timestamp   DATETIME DEFAULT (datetime('now')),
    session_id  TEXT    NOT NULL,
    device_id   TEXT    NOT NULL,
    event_type  TEXT    NOT NULL,    -- 'context_received' / 'response_sent'
    is_offline  INTEGER NOT NULL DEFAULT 0,   -- BOOLEAN (0/1)
    latency_ms  INTEGER NOT NULL DEFAULT 0
);
"""

_CREATE_STRESS_HISTORY = """
CREATE TABLE IF NOT EXISTS stress_history (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    timestamp   DATETIME DEFAULT (datetime('now')),
    user_id     TEXT    NOT NULL,
    stress_score REAL   NOT NULL    -- 0–100
);
"""

_CREATE_RECENT_APPS = """
CREATE TABLE IF NOT EXISTS recent_apps (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    name        TEXT    NOT NULL,
    icon        TEXT    NOT NULL DEFAULT 'category',
    color       TEXT    NOT NULL DEFAULT '#757575',
    updated_at  REAL    NOT NULL
);
"""

_CREATE_RECENT_TABS = """
CREATE TABLE IF NOT EXISTS recent_tabs (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    title       TEXT    NOT NULL,
    url         TEXT    NOT NULL,
    link        TEXT    NOT NULL,
    updated_at  REAL    NOT NULL
);
"""

_CREATE_CONTEXT_SNAPSHOTS = """
CREATE TABLE IF NOT EXISTS context_snapshots (
    session_id  TEXT    PRIMARY KEY,
    payload     TEXT    NOT NULL,
    updated_at  REAL    NOT NULL
);
"""

_CREATE_HANDOFF_STATES = """
CREATE TABLE IF NOT EXISTS handoff_states (
    user_id     TEXT    PRIMARY KEY,
    status      TEXT    NOT NULL,
    context     TEXT,
    updated_at  REAL    NOT NULL
);
"""

_INDICES = [
    "CREATE INDEX IF NOT EXISTS idx_kpi_user     ON kpi_logs (user_id, timestamp);",
    "CREATE INDEX IF NOT EXISTS idx_kpi_reaction ON kpi_logs (user_reaction);",
    "CREATE INDEX IF NOT EXISTS idx_sess_session ON session_events (session_id, timestamp);",
    "CREATE INDEX IF NOT EXISTS idx_stress_user  ON stress_history (user_id, timestamp);",
    "CREATE INDEX IF NOT EXISTS idx_recent_apps_name ON recent_apps (name);",
    "CREATE INDEX IF NOT EXISTS idx_recent_tabs_link ON recent_tabs (link);",
]


def _load_or_create_owner_key(key_path: Path) -> bytes:
    """Load or generate a random Fernet key stored owner-only (0600)."""
    key_path.parent.mkdir(parents=True, exist_ok=True)
    if key_path.exists():
        raw = key_path.read_bytes().strip()
        if raw:
            return raw
    key = Fernet.generate_key()
    fd = os.open(str(key_path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, key)
    finally:
        os.close(fd)
    try:
        os.chmod(key_path, stat.S_IRUSR | stat.S_IWUSR)
    except OSError:
        pass
    return key


class SQLiteStore:
    """Thread-safe SQLite wrapper with separate owner-only at-rest encryption."""

    def __init__(self, db_path: str = "data/friday.db", key_path: Optional[str] = None):
        from config import settings

        self._lock = threading.RLock()
        self._path = str(Path(db_path).expanduser())
        Path(self._path).parent.mkdir(parents=True, exist_ok=True)
        self._conn = sqlite3.connect(self._path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL;")
        self._conn.execute("PRAGMA foreign_keys=ON;")
        self._init_schema()

        # Primary key: dedicated random owner-only key separate from HMAC_SECRET.
        self._key_path = (
            Path(key_path).expanduser()
            if key_path
            else (
                Path(settings.ENCRYPTION_KEY_PATH)
                if Path(self._path).resolve() == Path(settings.SQLITE_PATH).resolve()
                else Path(self._path).with_name(".friday_enc.key")
            )
        )
        primary_fernet = Fernet(_load_or_create_owner_key(self._key_path))

        # Legacy read-only fallback key so snapshots encrypted with HMAC_SECRET remain readable.
        legacy_bytes = hashlib.sha256(settings.HMAC_SECRET.encode()).digest()
        legacy_fernet = Fernet(base64.urlsafe_b64encode(legacy_bytes))
        self._fernet = MultiFernet([primary_fernet, legacy_fernet])

        logger.info("SQLiteStore initialised: %s", self._path)

    def rotate_encryption_key(self):
        """Delete and regenerate the owner-only encryption key on full data wipe."""
        with self._lock:
            try:
                if self._key_path.exists():
                    self._key_path.unlink()
            except OSError as exc:
                logger.warning("Failed removing old encryption key: %s", exc)
            new_fernet = Fernet(_load_or_create_owner_key(self._key_path))
            self._fernet = MultiFernet([new_fernet])

    # ──────────────────────────────────────────────────────────────────────────
    # Encryption helpers
    # ──────────────────────────────────────────────────────────────────────────

    def _encrypt_text(self, plaintext: str) -> str:
        try:
            token = self._fernet.encrypt(plaintext.encode("utf-8")).decode("ascii")
            return f"[ENC]{token}"
        except Exception as exc:
            logger.error("Failed to encrypt payload: %s", exc)
            raise

    def _decrypt_payload(self, db_payload: Optional[str]) -> Optional[str]:
        if not db_payload:
            return None
        if not db_payload.startswith("[ENC]"):
            return db_payload
        try:
            encrypted_data = db_payload[5:]
            decrypted_bytes = self._fernet.decrypt(encrypted_data.encode("ascii"))
            return decrypted_bytes.decode("utf-8")
        except Exception as exc:
            logger.error("Failed to decrypt stored payload: %s", exc)
            return None

    # ──────────────────────────────────────────────────────────────────────────
    # Schema init
    # ──────────────────────────────────────────────────────────────────────────

    def _init_schema(self):
        with self._lock:
            cur = self._conn.cursor()
            cur.executescript(
                _CREATE_KPI_LOGS
                + _CREATE_SESSION_EVENTS
                + _CREATE_STRESS_HISTORY
                + _CREATE_RECENT_APPS
                + _CREATE_RECENT_TABS
                + _CREATE_CONTEXT_SNAPSHOTS
                + _CREATE_HANDOFF_STATES
                + ML_CREATE_SAMPLES
                + ML_CREATE_MODELS
                + "".join(_INDICES)
            )
            self._conn.commit()

    # ──────────────────────────────────────────────────────────────────────────
    # KPI logs
    # ──────────────────────────────────────────────────────────────────────────

    def log_kpi(
        self,
        user_id: str,
        stress_score: float,
        suggested_action: str,
        response_score: float,
        user_reaction: Optional[str],
        agent_type: str,
    ) -> int:
        """Insert a KPI log row. Returns the new log_id."""
        with self._lock:
            cur = self._conn.execute(
                """
                INSERT INTO kpi_logs
                    (user_id, stress_score, suggested_action, response_score, user_reaction, agent_type)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (user_id, stress_score, suggested_action, response_score, user_reaction, agent_type),
            )
            self._conn.execute(
                "INSERT INTO stress_history (user_id, stress_score) VALUES (?, ?)",
                (user_id, stress_score),
            )
            self._conn.commit()
            return cur.lastrowid

    def update_reaction(self, log_id: int, reaction: str):
        """Update user_reaction for a previously logged decision."""
        with self._lock:
            self._conn.execute(
                "UPDATE kpi_logs SET user_reaction = ? WHERE log_id = ?",
                (reaction, log_id),
            )
            self._conn.commit()

    def export_logs(
        self,
        start_date: Optional[str] = None,
        limit: int = 1000,
    ) -> list[dict]:
        """Return kpi_logs rows as list of dicts."""
        safe_limit = max(1, min(int(limit), 10000))
        query = "SELECT * FROM kpi_logs"
        params: list = []

        if start_date:
            query += " WHERE timestamp >= ?"
            params.append(start_date)

        query += " ORDER BY timestamp DESC LIMIT ?"
        params.append(safe_limit)
        with self._lock:
            cur = self._conn.execute(query, params)
            return [dict(row) for row in cur.fetchall()]

    def count_logs(self) -> int:
        with self._lock:
            row = self._conn.execute("SELECT COUNT(*) FROM kpi_logs").fetchone()
            return row[0] if row else 0

    # ──────────────────────────────────────────────────────────────────────────
    # Session events
    # ──────────────────────────────────────────────────────────────────────────

    def log_session_event(
        self,
        session_id: str,
        device_id: str,
        event_type: str,
        is_offline: bool,
        latency_ms: int,
    ):
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO session_events
                    (session_id, device_id, event_type, is_offline, latency_ms)
                VALUES (?, ?, ?, ?, ?)
                """,
                (session_id, device_id, event_type, int(is_offline), latency_ms),
            )
            self._conn.commit()

    # ──────────────────────────────────────────────────────────────────────────
    # Stress history
    # ──────────────────────────────────────────────────────────────────────────

    def recent_stress_logs(self, user_id: str, limit: int = 20) -> list[dict]:
        """Return the most recent stress scores for a user."""
        safe_limit = max(1, min(int(limit), 500))
        with self._lock:
            cur = self._conn.execute(
                """
                SELECT stress_score, timestamp
                FROM stress_history
                WHERE user_id = ?
                ORDER BY timestamp DESC
                LIMIT ?
                """,
                (user_id, safe_limit),
            )
            return [dict(row) for row in cur.fetchall()]

    # ──────────────────────────────────────────────────────────────────────────
    # Persistent state: recent apps
    # ──────────────────────────────────────────────────────────────────────────

    def upsert_recent_app(self, name: str, icon: str, color: str, timestamp: float):
        """Insert or update a recent app entry. Keeps at most 4 entries."""
        with self._lock:
            self._conn.execute("DELETE FROM recent_apps WHERE name = ?", (name,))
            self._conn.execute(
                "INSERT INTO recent_apps (name, icon, color, updated_at) VALUES (?, ?, ?, ?)",
                (name, icon, color, timestamp),
            )
            self._conn.execute(
                "DELETE FROM recent_apps WHERE id NOT IN "
                "(SELECT id FROM recent_apps ORDER BY updated_at DESC LIMIT 4)"
            )
            self._conn.commit()

    def get_recent_apps(self, limit: int = 4) -> list[dict]:
        """Return recent apps ordered by most recent first."""
        safe_limit = max(1, min(int(limit), 20))
        with self._lock:
            cur = self._conn.execute(
                "SELECT name, icon, color, updated_at FROM recent_apps ORDER BY updated_at DESC LIMIT ?",
                (safe_limit,),
            )
            return [
                {"name": r[0], "icon": r[1], "color": r[2], "timestamp": r[3]}
                for r in cur.fetchall()
            ]

    # ──────────────────────────────────────────────────────────────────────────
    # Persistent state: recent tabs (encrypted browsing history)
    # ──────────────────────────────────────────────────────────────────────────

    def upsert_recent_tab(self, title: str, url: str, link: str, timestamp: float):
        """Insert or update a recent tab entry encrypted at rest. Keeps at most 3 entries."""
        enc_title = self._encrypt_text(title)
        enc_url = self._encrypt_text(url)
        enc_link = self._encrypt_text(link)
        link_hash = hashlib.sha256(link.encode("utf-8")).hexdigest()

        with self._lock:
            existing = self._conn.execute("SELECT id, link FROM recent_tabs").fetchall()

        delete_ids = []
        for row in existing:
            dec_link = self._decrypt_payload(row[1])
            if dec_link == link or row[1] == link_hash:
                delete_ids.append(row[0])

        with self._lock:
            for row_id in delete_ids:
                self._conn.execute("DELETE FROM recent_tabs WHERE id = ?", (row_id,))
            self._conn.execute(
                "INSERT INTO recent_tabs (title, url, link, updated_at) VALUES (?, ?, ?, ?)",
                (enc_title, enc_url, enc_link, timestamp),
            )
            self._conn.execute(
                "DELETE FROM recent_tabs WHERE id NOT IN "
                "(SELECT id FROM recent_tabs ORDER BY updated_at DESC LIMIT 3)"
            )
            self._conn.commit()

    def get_recent_tabs(self, limit: int = 3) -> list[dict]:
        """Return decrypted recent tabs ordered by most recent first."""
        safe_limit = max(1, min(int(limit), 20))
        with self._lock:
            cur = self._conn.execute(
                "SELECT title, url, link, updated_at FROM recent_tabs ORDER BY updated_at DESC LIMIT ?",
                (safe_limit,),
            )
            rows = cur.fetchall()

        tabs = []
        for r in rows:
            title = self._decrypt_payload(r[0])
            url = self._decrypt_payload(r[1])
            link = self._decrypt_payload(r[2])
            if title is None or url is None or link is None:
                continue
            tabs.append({"title": title, "url": url, "link": link, "timestamp": r[3]})
        return tabs

    # ──────────────────────────────────────────────────────────────────────────
    # Persistent state: context snapshots
    # ──────────────────────────────────────────────────────────────────────────

    def save_context_snapshot(self, session_id: str, payload_json: str, timestamp: float):
        """Upsert the latest context object for a session, encrypting the payload."""
        db_payload = self._encrypt_text(payload_json)
        with self._lock:
            self._conn.execute(
                "INSERT OR REPLACE INTO context_snapshots (session_id, payload, updated_at) VALUES (?, ?, ?)",
                (session_id, db_payload, timestamp),
            )
            self._conn.commit()

    def get_context_snapshot(self, session_id: str) -> Optional[str]:
        """Return the latest context JSON for a session, decrypting if necessary."""
        with self._lock:
            row = self._conn.execute(
                "SELECT payload FROM context_snapshots WHERE session_id = ?",
                (session_id,),
            ).fetchone()
        return self._decrypt_payload(row[0]) if row else None

    def get_latest_context_snapshot(self) -> Optional[str]:
        """Return the most recently updated context snapshot across all sessions."""
        with self._lock:
            row = self._conn.execute(
                "SELECT payload FROM context_snapshots ORDER BY updated_at DESC LIMIT 1"
            ).fetchone()
        return self._decrypt_payload(row[0]) if row else None

    def get_context_snapshots(self, limit: int = 10) -> list[tuple[str, dict]]:
        """Return up to `limit` decrypted (session_id, context_dict) pairs."""
        safe_limit = max(1, min(int(limit), 100))
        with self._lock:
            rows = self._conn.execute(
                "SELECT session_id, payload FROM context_snapshots ORDER BY updated_at DESC LIMIT ?",
                (safe_limit,),
            ).fetchall()

        decoded: list[tuple[str, dict]] = []
        for session_id, raw_payload in rows:
            decrypted = self._decrypt_payload(raw_payload)
            if not decrypted:
                continue
            try:
                decoded.append((session_id, json.loads(decrypted)))
            except Exception:
                continue
        return decoded

    # ──────────────────────────────────────────────────────────────────────────
    # Cross-device handoff state
    # ──────────────────────────────────────────────────────────────────────────

    def get_latest_context(self, user_id: str) -> dict:
        """Return the last known context for a user, falling back to the most recent snapshot."""
        raw = self.get_context_snapshot(user_id) or self.get_latest_context_snapshot()
        if raw:
            try:
                data = json.loads(raw)
                sensor = data.get("sensor_data", {})
                return {
                    "active_app": sensor.get("focused_app", ""),
                    "active_page": sensor.get("active_page"),
                    "active_media": sensor.get("active_media"),
                    "raw": data,
                }
            except Exception:
                pass
        return {"active_app": ""}

    def set_handoff_state(self, user_id: str, status: str, context_json: Optional[str] = None):
        """Upsert a PENDING_HANDOFF (or RESOLVED) flag for a user, encrypting context."""
        stored_context = self._encrypt_text(context_json) if context_json else None
        with self._lock:
            self._conn.execute(
                "INSERT OR REPLACE INTO handoff_states (user_id, status, context, updated_at) VALUES (?, ?, ?, ?)",
                (user_id, status, stored_context, time.time()),
            )
            self._conn.commit()

    # ──────────────────────────────────────────────────────────────────────────
    # User data transparency & deletion (/api/my-data)
    # ──────────────────────────────────────────────────────────────────────────

    def get_my_data(self) -> dict:
        """Return all persisted user records (decrypted) for inspection."""
        with self._lock:
            kpi_rows = [
                dict(r)
                for r in self._conn.execute(
                    "SELECT * FROM kpi_logs ORDER BY timestamp DESC"
                ).fetchall()
            ]
            session_rows = [
                dict(r)
                for r in self._conn.execute(
                    "SELECT * FROM session_events ORDER BY timestamp DESC"
                ).fetchall()
            ]
            stress_rows = [
                dict(r)
                for r in self._conn.execute(
                    "SELECT * FROM stress_history ORDER BY timestamp DESC"
                ).fetchall()
            ]
            handoff_raw = self._conn.execute(
                "SELECT user_id, status, context, updated_at FROM handoff_states"
            ).fetchall()

        recent_apps = self.get_recent_apps(limit=20)
        recent_tabs = self.get_recent_tabs(limit=20)
        snapshots = [
            {"session_id": sid, "payload": payload}
            for sid, payload in self.get_context_snapshots(limit=100)
        ]
        handoff_rows = [
            {
                "user_id": r[0],
                "status": r[1],
                "context": self._decrypt_payload(r[2]),
                "updated_at": r[3],
            }
            for r in handoff_raw
        ]

        return {
            "kpi_logs": kpi_rows,
            "session_events": session_rows,
            "stress_history": stress_rows,
            "recent_apps": recent_apps,
            "recent_tabs": recent_tabs,
            "context_snapshots": snapshots,
            "handoff_states": handoff_rows,
        }

    def clear_active_field_in_snapshots(self, field_name: str):
        """Clear active_media or active_page in persisted snapshots so dismissed handoffs stay dismissed."""
        if field_name not in {"active_media", "active_page"}:
            return
        with self._lock:
            rows = self._conn.execute(
                "SELECT session_id, payload, updated_at FROM context_snapshots"
            ).fetchall()

        updates: list[tuple[str, str, float]] = []
        for session_id, raw_payload, updated_at in rows:
            decrypted = self._decrypt_payload(raw_payload)
            if not decrypted:
                continue
            try:
                data = json.loads(decrypted)
                sensor = data.get("sensor_data")
                if isinstance(sensor, dict) and sensor.get(field_name) is not None:
                    sensor[field_name] = None
                    updates.append((self._encrypt_text(json.dumps(data)), session_id, updated_at))
            except Exception:
                continue

        if updates:
            with self._lock:
                for enc_payload, session_id, updated_at in updates:
                    self._conn.execute(
                        "UPDATE context_snapshots SET payload = ?, updated_at = ? WHERE session_id = ?",
                        (enc_payload, updated_at, session_id),
                    )
                self._conn.commit()

    def resolve_pending_handoffs(self, user_id: Optional[str] = None):
        """Mark PENDING_HANDOFF records as RESOLVED."""
        with self._lock:
            if user_id:
                self._conn.execute(
                    "UPDATE handoff_states SET status = 'RESOLVED', updated_at = ? WHERE user_id = ? AND status = 'PENDING_HANDOFF'",
                    (time.time(), user_id),
                )
            else:
                self._conn.execute(
                    "UPDATE handoff_states SET status = 'RESOLVED', updated_at = ? WHERE status = 'PENDING_HANDOFF'",
                    (time.time(),),
                )
            self._conn.commit()

    def delete_my_data(self) -> dict[str, int]:
        """Erase all stored user data, checkpoint WAL, vacuum free pages, and rotate encryption key."""
        tables = (
            "kpi_logs",
            "session_events",
            "stress_history",
            "recent_apps",
            "recent_tabs",
            "context_snapshots",
            "handoff_states",
            "ml_samples",
            "ml_models",
        )
        deleted: dict[str, int] = {}
        with self._lock:
            for table in tables:
                cur = self._conn.execute(f"DELETE FROM {table}")
                deleted[table] = cur.rowcount
            self._conn.commit()
            try:
                self._conn.execute("PRAGMA wal_checkpoint(TRUNCATE);")
                self._conn.execute("VACUUM;")
            except sqlite3.Error as exc:
                logger.warning("SQLite cleanup checkpoint/vacuum failed: %s", exc)
        self.rotate_encryption_key()
        return deleted

    # ──────────────────────────────────────────────────────────────────────────
    # Utilities
    # ──────────────────────────────────────────────────────────────────────────

    def close(self):
        with self._lock:
            self._conn.close()
        logger.info("SQLiteStore connection closed.")
