"""Tests for the shared on-device/hub stress model (src/backend/ml)."""

import json
import math
import sys
import unittest
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parents[1]
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from ml.features import FeatureInput, assess, band_for, featurize  # noqa: E402
from ml.spec import load_spec  # noqa: E402

SPEC = load_spec()
FULL_BASE = {
    "metric_app_switches": (5.0, 1.0, 30),
    "metric_notifications": (3.0, 2.0, 30),
    "metric_typing_cadence": (250.0, 80.0, 30),
}


def inp(**kw):
    base = dict(app_switches=0, notifications=0, typing_cadence_ms=0, screen_on_sec=0,
                hour=14, focused_app=None, domain_category=None, baselines={})
    base.update(kw)
    return FeatureInput(**base)


class FeatureTests(unittest.TestCase):
    def test_feature_order_matches_spec(self):
        x, present = featurize(inp(), SPEC)
        self.assertEqual(len(x), 14)
        self.assertEqual(len(present), 14)

    def test_z_features_missing_without_baseline(self):
        x, present = featurize(inp(app_switches=10, notifications=3, typing_cadence_ms=200), SPEC)
        self.assertEqual(present[0:3], [False, False, False])
        self.assertEqual(x[0:3], [0.0, 0.0, 0.0])

    def test_z_clip(self):
        x, present = featurize(inp(app_switches=50, baselines=FULL_BASE), SPEC)
        self.assertTrue(present[0])
        self.assertEqual(x[0], 4.0)

    def test_raw_features(self):
        x, _ = featurize(inp(app_switches=30, notifications=20, typing_cadence_ms=100, screen_on_sec=7200), SPEC)
        f = dict(zip(SPEC["features"], x))
        self.assertEqual(f["raw_switches"], 1.0)
        self.assertEqual(f["raw_notifs"], 1.0)
        self.assertEqual(f["typing_fast"], 1.0)
        self.assertEqual(f["typing_slow"], 0.0)
        self.assertEqual(f["screen_on_norm"], 1.0)
        self.assertEqual(f["screen_long"], 0.5)

    def test_categories(self):
        def cats(**kw):
            f = dict(zip(SPEC["features"], featurize(inp(**kw), SPEC)[0]))
            return f["cat_work"], f["cat_social"], f["cat_media"]

        self.assertEqual(cats(domain_category="DEVELOPMENT"), (1.0, 0.0, 0.0))
        self.assertEqual(cats(domain_category="COMMUNICATION"), (0.0, 1.0, 0.0))
        self.assertEqual(cats(focused_app="com.github.android"), (1.0, 0.0, 0.0))

    def test_bands(self):
        self.assertEqual(band_for(74, SPEC), "FOCUS_SHIELD")
        self.assertEqual(band_for(75, SPEC), "CRITICAL")
        self.assertEqual(band_for(49, SPEC), "STABLE")
        self.assertEqual(band_for(50, SPEC), "ELEVATED")

    def test_flow_guardrail(self):
        hot = list(SPEC["defaults"]["weights"])
        r = assess(inp(app_switches=2, notifications=1, domain_category="DEVELOPMENT"), SPEC, weights=hot, bias=6.0)
        self.assertTrue(r["flow"])
        self.assertLessEqual(r["score"], 40)
        r2 = assess(inp(app_switches=10, notifications=1, domain_category="DEVELOPMENT"), SPEC, weights=hot, bias=6.0)
        self.assertEqual(r2["status"], "FLOW_STATE")

    def test_confidence_learning(self):
        few = {k: (v[0], v[1], 3) for k, v in FULL_BASE.items()}
        r = assess(inp(app_switches=5, typing_cadence_ms=250, baselines=few), SPEC)
        self.assertTrue(r["learning"])
        r = assess(inp(app_switches=5, notifications=3, typing_cadence_ms=250, baselines=FULL_BASE), SPEC)
        coverage = sum(r["present"]) / 14
        m = abs(2 * r["p"] - 1)
        self.assertFalse(r["learning"])
        self.assertEqual(r["confidence"], math.floor(100 * 1.0 * coverage * (0.5 + 0.5 * m) + 0.5))

    def test_no_nan(self):
        zero_std = {k: (v[0], 0.0, 30) for k, v in FULL_BASE.items()}
        r = assess(inp(typing_cadence_ms=0, screen_on_sec=-5, baselines=zero_std), SPEC)
        self.assertTrue(math.isfinite(r["p"]))
        self.assertTrue(0 <= r["score"] <= 100)


class ExtensionThresholdTests(unittest.TestCase):
    def test_extension_threshold_matches_spec(self):
        js = (BACKEND_DIR.parent / "laptop" / "content.js").read_text()
        self.assertIn(f"const FRIDAY_FOCUS_SHIELD_THRESHOLD = {SPEC['bands']['focus_shield']};", js)
        self.assertNotIn("stressScore >= 70", js)
        self.assertNotIn("clampedScore >= 65", js)


class DefaultFitTests(unittest.TestCase):
    def test_legacy_matches_audit_cases(self):
        from ml.legacy_rules import legacy_score

        self.assertGreaterEqual(legacy_score(inp(app_switches=15, notifications=5, typing_cadence_ms=700, screen_on_sec=300)), 50)
        flow = inp(app_switches=10, notifications=1, typing_cadence_ms=220,
                   focused_app="com.github.android", domain_category="DEVELOPMENT")
        self.assertLessEqual(legacy_score(flow), 40)

    def test_defaults_close_to_legacy(self):
        from ml.fit_defaults import grid
        from ml.legacy_rules import legacy_score

        points = grid()
        mad = sum(abs(assess(i, SPEC)["score"] - legacy_score(i)) for i in points) / len(points)
        self.assertLessEqual(mad, 8.0, f"mean abs diff {mad:.2f}")

    def test_time_of_day_has_no_default_effect(self):
        night = assess(inp(app_switches=10, notifications=5, hour=2), SPEC)["score"]
        day = assess(inp(app_switches=10, notifications=5, hour=14), SPEC)["score"]
        self.assertLessEqual(abs(night - day), 2)

    def test_audit_cases_keep_their_status(self):
        elevated = assess(inp(app_switches=15, notifications=5, typing_cadence_ms=700, screen_on_sec=300), SPEC)
        self.assertEqual(elevated["status"], "ELEVATED_STRESS")
        self.assertGreaterEqual(elevated["score"], 50)
        flow = assess(inp(app_switches=10, notifications=1, typing_cadence_ms=220,
                          focused_app="com.github.android", domain_category="DEVELOPMENT"), SPEC)
        self.assertEqual(flow["status"], "FLOW_STATE")

    def test_parity_fixture_matches_python(self):
        import json

        from ml.spec import DEFAULT_SPEC_PATH

        cases = json.loads((DEFAULT_SPEC_PATH.parent / "ml_parity_cases.json").read_text())
        self.assertGreaterEqual(len(cases), 30)
        for case in cases:
            i = dict(case["input"])
            i["baselines"] = {k: tuple(v) for k, v in i["baselines"].items()}
            got = assess(FeatureInput(**i), SPEC)
            exp = case["expected"]
            for key in ("score", "band", "status", "confidence", "learning", "present"):
                self.assertEqual(got[key], exp[key], f"{key} in {case['input']}")
            self.assertAlmostEqual(got["p"], exp["p"], places=6)
            for a, b in zip(got["features"], exp["features"]):
                self.assertAlmostEqual(a, b, places=6)


def _synthetic(n):
    """y = 1 iff raw_switches > 0.5 (feature index 3)."""
    out = []
    for i in range(n):
        x = [0.0] * 14
        x[3] = 0.9 if i % 2 else 0.1
        out.append({"id": f"t{i}", "ts": 1000 + i, "features": x, "present": [True] * 14,
                    "p": 0.5, "label": i % 2, "label_source": "checkin"})
    return out


class TrainTests(unittest.TestCase):
    def test_should_retrain_thresholds(self):
        from ml.train import should_retrain

        self.assertFalse(should_retrain(19, 10, SPEC))
        self.assertFalse(should_retrain(20, 4, SPEC))
        self.assertTrue(should_retrain(20, 5, SPEC))

    def test_train_improves_separable(self):
        from ml.train import logloss, train

        d = SPEC["defaults"]
        r = train(_synthetic(60), d["weights"], d["bias"], SPEC)
        hold = [s for s in _synthetic(60) if s["id"] in set(r["holdout_ids"])]
        self.assertLess(r["holdout_logloss"], logloss(hold, d["weights"], d["bias"], SPEC))

    def test_lora_frozen_base_and_two_step_backprop(self):
        import json as _json
        from ml.spec import DEFAULT_SPEC_PATH
        from ml.train import lora_sgd_step

        d = SPEC["defaults"]
        base_snapshot = _json.dumps(SPEC["mlp"])
        x = [0.4] * 14
        w1, b1 = lora_sgd_step(d["weights"], d["bias"], x, 1, SPEC)
        w2, _ = lora_sgd_step(w1, b1, x, 1, SPEC)
        # Base MLP matrices remain untouched; LoRA adapter changes across steps
        self.assertEqual(base_snapshot, _json.dumps(SPEC["mlp"]))
        self.assertNotEqual(w1, d["weights"])
        self.assertNotEqual(w2[:56], w1[:56])  # A1 adapts once B1 became non-zero on step 1

        # Verify pure-NumPy lora_sgd_step matches PyTorch parity fixture case
        lora_case = _json.loads((DEFAULT_SPEC_PATH.parent / "ml_lora_step_parity.json").read_text())
        s1_w, s1_b = lora_sgd_step(d["weights"], d["bias"], lora_case["features"], 1, SPEC)
        s2_w, s2_b = lora_sgd_step(s1_w, s1_b, lora_case["features"], 1, SPEC)
        for a, b in zip(s1_w, lora_case["after_step1_weights"]):
            self.assertAlmostEqual(a, b, places=6)
        self.assertAlmostEqual(s1_b, lora_case["after_step1_bias"], places=6)
        for a, b in zip(s2_w, lora_case["after_step2_weights"]):
            self.assertAlmostEqual(a, b, places=6)
        self.assertAlmostEqual(s2_b, lora_case["after_step2_bias"], places=6)

        # Extreme bias |z|>60 must keep non-zero gradient toward y=0 (matches OnlineTrainer.kt)
        _, b_sat = lora_sgd_step(d["weights"], 80.0, [0.0] * 14, 0, SPEC)
        self.assertLess(b_sat, 80.0)

    def test_clip_and_holdout(self):
        from ml.train import train

        d = SPEC["defaults"]
        data = _synthetic(60)
        r = train(data, d["weights"], d["bias"], SPEC)
        for w, dw in zip(r["weights"], d["weights"]):
            self.assertLessEqual(abs(w - dw), SPEC["training"]["clip"] + 1e-9)
        self.assertEqual(r["holdout_ids"], [s["id"] for s in data[-12:]])
        self.assertEqual(r["trained_until_ts"], data[-13]["ts"])


class ReviewFixTests(unittest.TestCase):
    def test_holdout_at_least_min_accept(self):
        from ml.train import train

        d = SPEC["defaults"]
        r = train(_synthetic(20), d["weights"], d["bias"], SPEC)
        self.assertGreaterEqual(len(r["holdout_ids"]), SPEC["training"]["min_accept_samples"])

    def test_valid_sample_rejects_non_finite(self):
        from ml.store import valid_sample

        good = _synthetic(1)[0]
        self.assertTrue(valid_sample(good, 14))
        self.assertFalse(valid_sample({**good, "features": [float("nan")] + [0.0] * 13}, 14))
        self.assertFalse(valid_sample({**good, "present": ["yes"] * 14}, 14))
        self.assertFalse(valid_sample({**good, "label": True}, 14))


class HubSyncTests(unittest.TestCase):
    """ML_SAMPLES_SYNC / ACK and same-model STRESS_ASSESSMENT on /ws/android."""

    def setUp(self):
        import os
        import tempfile

        from config import settings

        self.settings = settings
        self._tmp = tempfile.TemporaryDirectory()
        self._orig = (settings.SQLITE_PATH, settings.CHROMA_PATH, settings.ENCRYPTION_KEY_PATH, settings.ENFORCE_HMAC)
        settings.SQLITE_PATH = os.path.join(self._tmp.name, "api.db")
        settings.CHROMA_PATH = os.path.join(self._tmp.name, "chroma")
        settings.ENCRYPTION_KEY_PATH = os.path.join(self._tmp.name, ".enc.key")
        settings.ENFORCE_HMAC = False  # signing is covered by test_audit_fixes; these test the ML protocol

    def tearDown(self):
        s = self.settings
        s.SQLITE_PATH, s.CHROMA_PATH, s.ENCRYPTION_KEY_PATH, s.ENFORCE_HMAC = self._orig
        self._tmp.cleanup()

    def _client(self):
        from unittest.mock import patch

        from fastapi.testclient import TestClient

        import main as main_mod
        from test_audit_fixes import DummyChroma

        self._patches = [patch("main.ChromaStore", return_value=DummyChroma()),
                         patch("main.start_discovery_service", return_value=(None, None))]
        for p in self._patches:
            p.start()
        self.addCleanup(lambda: [p.stop() for p in self._patches])
        return TestClient(main_mod.app)

    @staticmethod
    def _until(ws, wanted, limit=10):
        seen = []
        for _ in range(limit):
            m = ws.receive_json()
            seen.append(m.get("type") or m.get("error"))
            if m.get("type") == wanted or m.get("error") == wanted:
                return m, seen
        raise AssertionError(f"{wanted} not received; saw {seen}")

    @staticmethod
    def _samples(n, start=0):
        return [{"id": f"s{i}", "ts": 1000 + i, "features": [0.1] * 14, "present": [True] * 14,
                 "p": 0.4, "label": i % 2, "label_source": "checkin"} for i in range(start, start + n)]

    def _sync(self, samples, spec_version=None):
        return {"type": "ML_SAMPLES_SYNC", "device_id": "d1",
                "spec_version": SPEC["spec_version"] if spec_version is None else spec_version,
                "current_model": {"version": "local-1", "weights": SPEC["defaults"]["weights"],
                                  "bias": SPEC["defaults"]["bias"]},
                "samples": samples}

    def _context(self, user_state):
        return {"metadata": {"timestamp": 1700000000000, "device_id": "d1", "session_id": "s1", "message_id": "m1"},
                "user_state": user_state, "sensor_data": {"battery_level": 80}}

    def test_sync_idempotent(self):
        import main as main_mod
        from ml import store

        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync(self._samples(3)))
                ack1, _ = self._until(ws, "ML_SAMPLES_ACK")
                ws.send_json(self._sync(self._samples(3)))
                ack2, _ = self._until(ws, "ML_SAMPLES_ACK")
            self.assertEqual(sorted(ack1["ids"]), ["s0", "s1", "s2"])
            self.assertEqual(sorted(ack2["ids"]), ["s0", "s1", "s2"])
            self.assertEqual(len(store.labelled_samples(main_mod.db, "d1")), 3)

    def test_spec_mismatch_acks_nothing(self):
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync(self._samples(2), spec_version=999))
                ack, _ = self._until(ws, "ML_SAMPLES_ACK")
        self.assertEqual(ack["ids"], [])

    def test_batch_too_large(self):
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync(self._samples(201)))
                self._until(ws, "batch_too_large")

    def test_no_hub_stress_assessment(self):
        # The phone shows its own live score; the hub no longer sends a duplicate one.
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._context({"stress_score": 10, "ml_features": [0.1] * 14, "ml_present": [True] * 14}))
                ws.send_json(self._sync([]))
                _, seen = self._until(ws, "ML_SAMPLES_ACK")
        self.assertNotIn("STRESS_ASSESSMENT", seen)

    def test_model_update_sent_after_enough_labels(self):
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync(self._samples(19)))
                ws.send_json(self._sync([]))  # second ACK proves no MODEL_UPDATE came between
                self._until(ws, "ML_SAMPLES_ACK")
                _, seen = self._until(ws, "ML_SAMPLES_ACK")
                self.assertNotIn("MODEL_UPDATE", seen)
                ws.send_json(self._sync(self._samples(6, start=19)))
                upd, _ = self._until(ws, "MODEL_UPDATE")
                self.assertEqual(len(upd["weights"]), len(SPEC["defaults"]["weights"]))
                self.assertEqual(upd["spec_version"], SPEC["spec_version"])
                self.assertTrue(upd["version"].startswith("hub-d1-"))
                self.assertEqual(len(upd["holdout_ids"]), 5)
                # Only 2 new labels since that training: no new update.
                ws.send_json(self._sync(self._samples(2, start=25)))
                ws.send_json(self._sync([]))
                self._until(ws, "ML_SAMPLES_ACK")
                _, seen = self._until(ws, "ML_SAMPLES_ACK")
                self.assertNotIn("MODEL_UPDATE", seen)

    def test_hub_scores_with_phone_reported_model(self):
        """A hub model the phone rejected or reset must not drive the hub's score."""
        import main as main_mod
        from ml import store

        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync([]))
                self._until(ws, "ML_SAMPLES_ACK")
            store.save_model(main_mod.db, "d1", "hub-d1-1", "hub", [9.0] * len(SPEC["defaults"]["weights"]), 9.0, 0)
            self.assertEqual(store.latest_weights(main_mod.db, "d1", SPEC)[2], "local-1")

    def test_bad_current_model_not_stored(self):
        import main as main_mod
        from ml import store

        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                msg = self._sync([])
                msg["current_model"]["weights"] = ["x"] * 14
                ws.send_json(msg)
                self._until(ws, "ML_SAMPLES_ACK")
            self.assertEqual(store.latest_weights(main_mod.db, "d1", SPEC)[2], "default")

    def _signed(self, msg, sig_ts=None):
        import hashlib
        import hmac as hmac_mod
        import time as time_mod
        import uuid

        if sig_ts == "omit":
            body = dict(msg)
        else:
            body = {
                **msg,
                "sig_ts": int(time_mod.time()) if sig_ts is None else sig_ts,
                "sig_nonce": uuid.uuid4().hex,
            }
        canonical = json.dumps(body, sort_keys=True, separators=(",", ":")).encode("utf-8")
        sig = hmac_mod.new(self.settings.HMAC_SECRET.encode("utf-8"), canonical, hashlib.sha256).hexdigest()
        return {**body, "hmac_signature": sig}

    def test_unsigned_frame_after_signed_rejected(self):
        self.settings.ENFORCE_HMAC = True
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._signed(self._sync([])))
                self._until(ws, "ML_SAMPLES_ACK")
                ws.send_json(self._sync(self._samples(2)))
                self._until(ws, "HMAC signature required")

    def test_stale_signed_frame_rejected(self):
        import time as time_mod

        self.settings.ENFORCE_HMAC = True
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._signed(self._sync([]), sig_ts=int(time_mod.time()) - 1000))
                self._until(ws, "HMAC signature expired")

    def test_ml_reset_wipes_device(self):
        import main as main_mod
        from ml import store

        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync(self._samples(3)))
                self._until(ws, "ML_SAMPLES_ACK")
                ws.send_json({"type": "ML_RESET", "device_id": "d1"})
                self._until(ws, "ML_RESET_ACK")
            self.assertEqual(store.labelled_samples(main_mod.db, "d1"), [])
            self.assertEqual(store.latest_weights(main_mod.db, "d1", SPEC)[2], "default")

    def test_model_update_is_signed(self):
        import hashlib
        import hmac as hmac_mod

        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                msg = self._sync(self._samples(25))
                msg["device_id"] = "dé"  # non-ASCII must sign the same way the phone verifies (raw UTF-8)
                ws.send_json(msg)
                upd, _ = self._until(ws, "MODEL_UPDATE")
        sig = upd.pop("hmac_signature")
        canonical = json.dumps(upd, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        self.assertEqual(sig, hmac_mod.new(self.settings.HMAC_SECRET.encode("utf-8"), canonical, hashlib.sha256).hexdigest())

    def test_replayed_frame_rejected(self):
        self.settings.ENFORCE_HMAC = True
        frame = self._signed(self._sync([]))
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(frame)
                self._until(ws, "ML_SAMPLES_ACK")
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(frame)
                self._until(ws, "HMAC signature replayed")

    def test_same_second_distinct_nonces_accepted(self):
        import time as time_mod

        self.settings.ENFORCE_HMAC = True
        fixed_ts = int(time_mod.time())
        first = self._signed(self._sync([]), sig_ts=fixed_ts)
        second = self._signed(self._sync([]), sig_ts=fixed_ts)
        self.assertNotEqual(first["hmac_signature"], second["hmac_signature"])
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(first)
                self._until(ws, "ML_SAMPLES_ACK")
                ws.send_json(second)
                self._until(ws, "ML_SAMPLES_ACK")

    def test_bad_sig_ts_rejected(self):
        import time as time_mod

        self.settings.ENFORCE_HMAC = True
        now = int(time_mod.time())
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                for bad in (now + 300, float(now), True):
                    ws.send_json(self._signed(self._sync([]), sig_ts=bad))
                    self._until(ws, "HMAC signature expired")
                ws.send_json(self._signed(self._sync([]), sig_ts="omit"))
                self._until(ws, "HMAC signature expired")

    def test_ml_reset_signed(self):
        import main as main_mod
        from ml import store

        self.settings.ENFORCE_HMAC = True
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._signed(self._sync(self._samples(2))))
                self._until(ws, "ML_SAMPLES_ACK")
                ws.send_json(self._signed({"type": "ML_RESET", "device_id": "d1"}))
                self._until(ws, "ML_RESET_ACK")
            self.assertEqual(store.labelled_samples(main_mod.db, "d1"), [])

    def test_ml_reset_without_device_not_acked(self):
        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json({"type": "ML_RESET"})
                _, seen = self._until(ws, "ml_reset_failed")
        self.assertNotIn("ML_RESET_ACK", seen)

    def test_delete_my_data_wipes_ml(self):
        import main as main_mod
        from ml import store

        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync(self._samples(2)))
                self._until(ws, "ML_SAMPLES_ACK")
            self.assertEqual(client.delete("/api/my-data").status_code, 200)
            self.assertEqual(store.labelled_samples(main_mod.db, "d1"), [])
            self.assertEqual(store.latest_weights(main_mod.db, "d1", SPEC)[2], "default")

    def test_roberta_lora_onnx_endpoints(self):
        import hashlib
        import hmac as hmac_mod
        import tempfile
        import time as _time
        from unittest.mock import patch
        import main as main_mod

        with tempfile.TemporaryDirectory() as tmp:
            onnx_file = Path(tmp) / "m.onnx"
            meta_file = Path(tmp) / "m.meta.json"
            with patch.object(main_mod, "_ONNX_MODEL_PATH", onnx_file), patch.object(main_mod, "_ONNX_META_PATH", meta_file):
                with self._client() as client:
                    # Clean checkout without exported ONNX returns available=False & 404
                    r_missing = client.get("/api/models/roberta-burnout-lora.meta")
                    self.assertEqual(r_missing.status_code, 200)
                    self.assertFalse(r_missing.json()["available"])
                    self.assertEqual(client.get("/api/models/roberta-burnout-lora.onnx").status_code, 404)

                    # Exported ONNX without valid meta sha256 fails closed
                    payload = b"onnx-test-bytes"
                    onnx_file.write_bytes(payload)
                    meta_file.write_text(json.dumps({"sha256": None}), encoding="utf-8")
                    self.assertFalse(client.get("/api/models/roberta-burnout-lora.meta").json()["available"])

                    # Valid meta + binary -> signed meta response & downloadable binary
                    sha = hashlib.sha256(payload).hexdigest()
                    meta_file.write_text(json.dumps({"version": "v1", "sha256": sha}), encoding="utf-8")
                    meta_resp = client.get("/api/models/roberta-burnout-lora.meta")
                    self.assertEqual(meta_resp.status_code, 200)
                    info = meta_resp.json()
                    self.assertTrue(info["available"])
                    self.assertEqual(info["sha256"], sha)
                    self.assertIn("hmac_signature", info)
                    dl = client.get("/api/models/roberta-burnout-lora.onnx")
                    self.assertEqual(dl.status_code, 200)
                    self.assertEqual(dl.content, payload)

                    # LAN enforcement + single-use nonce header replay check
                    self.settings.ENFORCE_HMAC = True
                    orig_secret = self.settings.HMAC_SECRET
                    self.settings.HMAC_SECRET = "a3f1c9e2b7d84f60a1b2c3d4e5f60718"
                    try:
                        blocked = client.get("/api/models/roberta-burnout-lora.meta", headers={"X-Forwarded-For": "1.2.3.4"})
                        self.assertEqual(blocked.status_code, 403)
                        ts = str(int(_time.time()))
                        nonce = "nonce-1"
                        sig = hmac_mod.new(
                            self.settings.HMAC_SECRET.encode("utf-8"),
                            f"friday-auth:{ts}:{nonce}".encode("utf-8"),
                            hashlib.sha256,
                        ).hexdigest()
                        conn_ok = type("C", (), {"client": type("A", (), {"host": "192.168.1.9"})(), "headers": {"x-friday-timestamp": ts, "x-friday-nonce": nonce, "x-friday-signature": sig}, "query_params": {}})()
                        self.assertTrue(main_mod._verify_auth_headers(conn_ok))
                        # Reusing the same nonce+signature must be rejected
                        self.assertFalse(main_mod._verify_auth_headers(conn_ok))
                    finally:
                        self.settings.HMAC_SECRET = orig_secret

    def test_hub_model_sync_preserves_data_until_ts_and_spec_version(self):
        import main as main_mod
        from ml import store

        with self._client() as client:
            with client.websocket_connect("/ws/android") as ws:
                ws.send_json(self._sync(self._samples(25)))
                upd, _ = self._until(ws, "MODEL_UPDATE")
                # Phone adopts hub model and sends it back on next sync; data_until_ts must remain intact.
                sync_back = self._sync(self._samples(1, start=25))
                sync_back["current_model"] = {"version": upd["version"], "weights": upd["weights"], "bias": upd["bias"]}
                ws.send_json(sync_back)
                self._until(ws, "ML_SAMPLES_ACK")
            self.assertEqual(store.last_training_ts(main_mod.db, "d1"), 1024)
            # Incompatible spec_version rows must be ignored by latest_weights
            store.save_model(main_mod.db, "d1", "old-v1", "device", SPEC["defaults"]["weights"], 0.0, spec_version=1)
            self.assertEqual(store.latest_weights(main_mod.db, "d1", SPEC)[2], upd["version"])

    def test_seen_signatures_bounded(self):
        import main as main_mod

        with main_mod._seen_lock:
            main_mod._seen_signatures.clear()
        for i in range(main_mod._SEEN_SIG_MAX + 50):
            self.assertTrue(main_mod._remember_signature(f"sig_{i}"))
        with main_mod._seen_lock:
            self.assertLessEqual(len(main_mod._seen_signatures), main_mod._SEEN_SIG_MAX)
            main_mod._seen_signatures.clear()


if __name__ == "__main__":
    unittest.main()
