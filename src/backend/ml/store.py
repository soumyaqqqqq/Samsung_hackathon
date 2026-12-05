"""Hub-side storage for phone training samples and per-device model versions (tables in SQLiteStore)."""

import json
import math
import time

from .features import adapter_param_count

CREATE_SAMPLES = """
CREATE TABLE IF NOT EXISTS ml_samples (
    device_id TEXT, id TEXT, ts INTEGER, payload TEXT,
    PRIMARY KEY (device_id, id)
);
"""
CREATE_MODELS = """
CREATE TABLE IF NOT EXISTS ml_models (
    device_id TEXT, version TEXT, source TEXT, weights_json TEXT, bias REAL, created_at INTEGER,
    data_until_ts INTEGER,
    PRIMARY KEY (device_id, version)
);
"""
MAX_BATCH = 200
# The phone's reported model wins: it already reflects accept/reject of hub updates and "Reset model".
_SOURCE_RANK = {"device": 0, "hub": 1}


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


def upsert_samples(db, device_id, samples) -> list[str]:
    with db._lock:
        # Encrypt under the lock so a concurrent DELETE /api/my-data key rotation cannot interleave.
        rows = [(device_id, s["id"], int(s["ts"]), db._encrypt_text(json.dumps(s))) for s in samples]
        db._conn.executemany(
            "INSERT OR REPLACE INTO ml_samples (device_id, id, ts, payload) VALUES (?, ?, ?, ?)", rows)
        db._conn.commit()
    return [r[1] for r in rows]


def labelled_samples(db, device_id) -> list[dict]:
    with db._lock:
        rows = db._conn.execute(
            "SELECT payload FROM ml_samples WHERE device_id = ? ORDER BY ts ASC", (device_id,)).fetchall()
    out = []
    for (raw,) in rows:
        text = db._decrypt_payload(raw)
        if text:
            out.append(json.loads(text))
    return out


def save_model(db, device_id, version, source, weights, bias, data_until_ts=None):
    """data_until_ts (hub models): newest sample ts the training saw, so later labels count as new."""
    with db._lock:
        db._conn.execute(
            "INSERT OR REPLACE INTO ml_models (device_id, version, source, weights_json, bias, created_at, data_until_ts) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            (device_id, version, source, json.dumps(list(weights)), float(bias), int(time.time() * 1000), data_until_ts))
        db._conn.commit()


def last_training_ts(db, device_id):
    with db._lock:
        row = db._conn.execute(
            "SELECT MAX(data_until_ts) FROM ml_models WHERE device_id = ? AND source = 'hub'", (device_id,)).fetchone()
    return row[0] if row else None


def latest_weights(db, device_id, spec):
    """(weights, bias, version): the phone's newest reported LoRA model, else newest hub-trained, else defaults."""
    with db._lock:
        rows = db._conn.execute(
            "SELECT version, source, weights_json, bias, created_at FROM ml_models WHERE device_id = ?",
            (device_id,)).fetchall()
    n = adapter_param_count(spec)
    rows = [r for r in rows if r[1] in _SOURCE_RANK and len(json.loads(r[2])) == n]
    if not rows:
        return spec["defaults"]["weights"], spec["defaults"]["bias"], "default"
    best = min(rows, key=lambda r: (_SOURCE_RANK[r[1]], -r[4]))
    return json.loads(best[2]), best[3], best[0]


def delete_device(db, device_id):
    """"Reset model" on the phone: forget this device's samples and models."""
    with db._lock:
        db._conn.execute("DELETE FROM ml_samples WHERE device_id = ?", (device_id,))
        db._conn.execute("DELETE FROM ml_models WHERE device_id = ?", (device_id,))
        db._conn.commit()
