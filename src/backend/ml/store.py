"""Hub-side storage for phone training samples and per-device model versions (tables in SQLiteStore)."""

import json
import math
import time

from .features import adapter_param_count

CREATE_SAMPLES = """
CREATE TABLE IF NOT EXISTS ml_samples (
    device_id TEXT, id TEXT, ts INTEGER, payload TEXT,
    spec_version INTEGER DEFAULT 2,
    PRIMARY KEY (device_id, id)
);
"""
CREATE_MODELS = """
CREATE TABLE IF NOT EXISTS ml_models (
    device_id TEXT, version TEXT, source TEXT, weights_json TEXT, bias REAL, created_at INTEGER,
    data_until_ts INTEGER, spec_version INTEGER DEFAULT 2,
    PRIMARY KEY (device_id, version)
);
"""
MAX_BATCH = 200
# The phone's reported model wins: it already reflects accept/reject of hub updates and "Reset model".
_SOURCE_RANK = {"device": 0, "hub": 1}


def _ensure_spec_columns(db):
    """Idempotent column migration for databases created before spec_version tracking."""
    for table in ("ml_samples", "ml_models"):
        cols = {row[1] for row in db._conn.execute(f"PRAGMA table_info({table})").fetchall()}
        if cols and "spec_version" not in cols:
            db._conn.execute(f"ALTER TABLE {table} ADD COLUMN spec_version INTEGER DEFAULT 2")


def finite_numbers(values, n) -> bool:
    return (isinstance(values, list) and len(values) == n
            and all(isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) for v in values))


def valid_sample(s, n_features) -> bool:
    """Trust boundary: a phone-sent sample must be well-formed before it is stored or trained on."""
    try:
        return (isinstance(s.get("id"), str) and 0 < len(s["id"]) <= 64
                and isinstance(s.get("ts"), int) and not isinstance(s["ts"], bool)
                and type(s.get("label")) is int and s["label"] in (0, 1)
                and finite_numbers(s["features"], n_features)
                and isinstance(s["present"], list) and len(s["present"]) == n_features
                and all(isinstance(v, bool) for v in s["present"]))
    except (TypeError, KeyError, AttributeError):
        return False


def upsert_samples(db, device_id, samples, spec_version: int = 2) -> list[str]:
    with db._lock:
        _ensure_spec_columns(db)
        rows = [(device_id, s["id"], int(s["ts"]), db._encrypt_text(json.dumps(s)), int(spec_version)) for s in samples]
        db._conn.executemany(
            "INSERT OR REPLACE INTO ml_samples (device_id, id, ts, payload, spec_version) VALUES (?, ?, ?, ?, ?)",
            rows,
        )
        db._conn.commit()
    return [r[1] for r in rows]


def labelled_samples(db, device_id, spec_version: int | None = None) -> list[dict]:
    with db._lock:
        _ensure_spec_columns(db)
        if spec_version is None:
            rows = db._conn.execute(
                "SELECT payload FROM ml_samples WHERE device_id = ? ORDER BY ts ASC",
                (device_id,),
            ).fetchall()
        else:
            rows = db._conn.execute(
                "SELECT payload FROM ml_samples WHERE device_id = ? AND spec_version = ? ORDER BY ts ASC",
                (device_id, int(spec_version)),
            ).fetchall()
    out = []
    for (raw,) in rows:
        text = db._decrypt_payload(raw)
        if text:
            try:
                out.append(json.loads(text))
            except json.JSONDecodeError:
                continue
    return out


def save_model(db, device_id, version, source, weights, bias, data_until_ts=None, spec_version: int = 2):
    """Persist device or hub model while preserving any existing hub data_until_ts watermark."""
    with db._lock:
        _ensure_spec_columns(db)
        preserved_until = data_until_ts
        if preserved_until is None:
            existing = db._conn.execute(
                "SELECT data_until_ts FROM ml_models WHERE device_id = ? AND version = ?",
                (device_id, version),
            ).fetchone()
            if existing:
                preserved_until = existing[0]
        db._conn.execute(
            "INSERT OR REPLACE INTO ml_models (device_id, version, source, weights_json, bias, created_at, data_until_ts, spec_version) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (device_id, version, source, json.dumps(list(weights)), float(bias),
             int(time.time() * 1000), preserved_until, int(spec_version)),
        )
        db._conn.commit()


def last_training_ts(db, device_id):
    with db._lock:
        row = db._conn.execute(
            "SELECT MAX(data_until_ts) FROM ml_models WHERE device_id = ? AND data_until_ts IS NOT NULL",
            (device_id,),
        ).fetchone()
    return row[0] if row else None


def latest_weights(db, device_id, spec):
    """(weights, bias, version): the phone's newest matching model, else newest hub-trained, else defaults."""
    expected_spec = int(spec["spec_version"])
    with db._lock:
        _ensure_spec_columns(db)
        rows = db._conn.execute(
            "SELECT version, source, weights_json, bias, created_at, spec_version "
            "FROM ml_models WHERE device_id = ? AND spec_version = ?",
            (device_id, expected_spec),
        ).fetchall()
    n = adapter_param_count(spec)
    parsed = []
    for version, source, w_raw, bias, created_at, _ in rows:
        if source not in _SOURCE_RANK:
            continue
        try:
            w = json.loads(w_raw)
        except Exception:
            continue
        if isinstance(w, list) and len(w) == n:
            parsed.append((version, source, w, bias, created_at))
    if not parsed:
        return spec["defaults"]["weights"], spec["defaults"]["bias"], "default"
    best = min(parsed, key=lambda r: (_SOURCE_RANK[r[1]], -r[4]))
    return best[2], best[3], best[0]


def delete_device(db, device_id):
    """"Reset model" on the phone: forget this device's samples and models."""
    with db._lock:
        db._conn.execute("DELETE FROM ml_samples WHERE device_id = ?", (device_id,))
        db._conn.execute("DELETE FROM ml_models WHERE device_id = ?", (device_id,))
        db._conn.commit()
