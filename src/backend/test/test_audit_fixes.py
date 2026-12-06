"""Unit and integration tests verifying audit and safety fixes."""

import asyncio
import base64
import hashlib
import hmac
import json
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

BACKEND_DIR = Path(__file__).resolve().parent.parent
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from cryptography.fernet import Fernet
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from agents.emotion import EmotionAgent
from agents.memory import MemoryAgent
from agents.voice import VoiceAgent, _sanitize_format
from config import BatteryMode, ScoringWeights, StressLevel, settings, scoring_weights
from crisis import HELPLINE_MESSAGE, detect_crisis
from database.sqlite_store import SQLiteStore
from detection.burnout import BurnoutAgent
from detection.context import ContextAgent
from detection.notif import NotifAgent
from injection.decision import DecisionAgent
from injection.task import TaskAgent
from injection.wellbeing import WellbeingAgent
import main as main_mod
from validation.orchestrator import Orchestrator


class DummyChroma:
    def query_memories(self, query_text: str, n_results: int = 5, where=None):
        return []

    def add_memory(self, doc_id: str, text: str, metadata: dict):
        return True

    def count(self) -> int:
        return 0

    def clear_all(self) -> int:
        return 0


class CrisisTests(unittest.TestCase):
    def test_crisis_detection_and_idiom_exclusions(self):
        self.assertTrue(detect_crisis("I have been self-harming lately"))
        self.assertTrue(detect_crisis("Everyone would be better off without me"))
        self.assertTrue(detect_crisis("I just want to die"))
        self.assertTrue(detect_crisis("This feels not worth living"))
        self.assertTrue(detect_crisis("I took an overdose"))
        self.assertFalse(detect_crisis("There is no point in this meeting"))
        self.assertFalse(detect_crisis("There is no point in arguing"))
        self.assertFalse(detect_crisis("This bug is killing me today"))
        self.assertFalse(detect_crisis(""))


class SQLiteEncryptionAndPrivacyTests(unittest.TestCase):
    def test_separate_owner_key_legacy_read_and_tab_encryption(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "friday_test.db")
            key_path = os.path.join(tmp, ".friday_enc.key")
            store = SQLiteStore(db_path=db_path, key_path=key_path)

            # Key file exists with 0600 permissions
            self.assertTrue(os.path.exists(key_path))
            mode = os.stat(key_path).st_mode & 0o777
            self.assertEqual(mode, 0o600)

            # Legacy HMAC-encrypted row remains readable
            legacy_bytes = hashlib.sha256(settings.HMAC_SECRET.encode()).digest()
            legacy_fernet = Fernet(base64.urlsafe_b64encode(legacy_bytes))
            legacy_payload = "[ENC]" + legacy_fernet.encrypt(
                json.dumps({"metadata": {"session_id": "legacy"}, "sensor_data": {}, "user_state": {}}).encode()
            ).decode()
            store._conn.execute(
                "INSERT INTO context_snapshots (session_id, payload, updated_at) VALUES (?, ?, ?)",
                ("legacy", legacy_payload, 1.0),
            )
            store._conn.commit()
            self.assertIsNotNone(store.get_context_snapshot("legacy"))

            # New snapshots and recent_tabs are encrypted (not plaintext in SQLite)
            store.save_context_snapshot("s1", json.dumps({"secret": "snap_val"}), 2.0)
            store.upsert_recent_tab("Private Page Title", "example.com/secret", "https://example.com/secret", 3.0)

            raw_tab = store._conn.execute("SELECT title, link FROM recent_tabs").fetchone()
            self.assertTrue(raw_tab[0].startswith("[ENC]"))
            self.assertNotIn("Private Page Title", raw_tab[0])
            self.assertTrue(raw_tab[1].startswith("[ENC]"))

            tabs = store.get_recent_tabs()
            self.assertEqual(len(tabs), 1)
            self.assertEqual(tabs[0]["title"], "Private Page Title")

            # Corrupt [ENC] payload returns None instead of raw ciphertext
            self.assertIsNone(store._decrypt_payload("[ENC]not-a-valid-fernet-token"))

            # get_context_snapshots decrypts for hydration
            snaps = store.get_context_snapshots(limit=10)
            self.assertEqual(len(snaps), 2)

            # get_my_data and delete_my_data
            store.log_kpi("u1", 55.0, "Take a break", 70.0, None, "wellbeing")
            my_data = store.get_my_data()
            self.assertEqual(len(my_data["kpi_logs"]), 1)
            self.assertEqual(len(my_data["recent_tabs"]), 1)
            store.delete_my_data()
            my_data_after = store.get_my_data()
            self.assertEqual(len(my_data_after["kpi_logs"]), 0)
            self.assertEqual(len(my_data_after["recent_tabs"]), 0)
            self.assertEqual(len(my_data_after["context_snapshots"]), 0)
            store.close()


class AgentsAndOrchestratorTests(unittest.TestCase):
    def test_emotion_agent_idle_typing_and_no_typo_rate(self):
        agent = EmotionAgent()
        ctx = {
            "sensor_data": {
                "app_switches": 0,
                "notification_count": 0,
                "typing_cadence": 0,
                "screen_on_time": 0,
            }
        }
        res = asyncio.run(agent.run(ctx, {}, None, None))
        self.assertEqual(res["sub_scores"]["typing_cadence"], 0.0)
        self.assertEqual(res["stress_score"], 0.0)
        self.assertNotIn("typo_rate", res["sub_scores"])

    def test_context_and_task_agents_handle_numeric_timestamps(self):
        ctx_agent = ContextAgent()
        task_agent = TaskAgent()
        ctx = {
            "metadata": {"timestamp": 1700000000000},
            "sensor_data": {"location": "library", "app_switches": 12, "battery_level": 80},
            "active_task": {"description": "Write tests", "deadline": "2026-01-01T00:00:00", "progress": 0.2},
            "user_state": {"stress_score": 50},
        }
        c_res = asyncio.run(ctx_agent.run(ctx, {}, None, None))
        self.assertIn("period", c_res["time_context"])
        t_res = asyncio.run(task_agent.run(ctx, {}, None, None))
        self.assertTrue(any(s["type"] == "DEADLINE_MISSED" for s in t_res["suggestions"]))

    def test_wellbeing_crisis_surfaces_through_decision_and_orchestrator(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = SQLiteStore(os.path.join(tmp, "orch.db"), os.path.join(tmp, ".k"))
            orch = Orchestrator(db=store, chroma=DummyChroma(), laptop_connections={})
            ctx = {
                "metadata": {
                    "timestamp": 1700000000000,
                    "device_id": "dev1",
                    "session_id": "sess1",
                    "message_id": "m1",
                },
                "user_state": {"stress_score": 20, "emotion_label": "low"},
                "sensor_data": {"battery_level": 90, "app_switches": 1, "notification_count": 1},
                "text_input": "I think everyone would be better off without me",
            }
            card = asyncio.run(orch.process(ctx))
            self.assertIsNotNone(card)
            self.assertEqual(card["agent"], "wellbeing")
            self.assertIn("14416", card["message"])
            self.assertEqual(card["score"], 100.0)

            # Offline replay should be ignored (returns None)
            replay_ctx = {**ctx, "is_offline_replay": True}
            self.assertIsNone(asyncio.run(orch.process(replay_ctx)))
            store.close()

    def test_rlhf_dismiss_increases_intrusiveness_weight(self):
        defaults = ScoringWeights()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                store = SQLiteStore(os.path.join(tmp, "rlhf.db"), os.path.join(tmp, ".k"))
                log_id = store.log_kpi("dev1", 65.0, "Take a break", 75.0, None, "wellbeing")
                orch = Orchestrator(db=store, chroma=DummyChroma(), laptop_connections={})
                orch._pending_actions["act_real"] = log_id
                before = scoring_weights.w_intrusive
                asyncio.run(orch.record_feedback("act_real", "dismissed"))
                self.assertGreater(scoring_weights.w_intrusive, before)
                rows = store.export_logs(limit=10)
                self.assertEqual(rows[0]["user_reaction"], "dismissed")
                store.close()
        finally:
            scoring_weights.w_emotion = defaults.w_emotion
            scoring_weights.w_timing = defaults.w_timing
            scoring_weights.w_memory = defaults.w_memory
            scoring_weights.w_action = defaults.w_action
            scoring_weights.w_intrusive = defaults.w_intrusive

    def test_emotion_cadence_ms_and_null_json_resilience(self):
        emotion = EmotionAgent()
        burnout = BurnoutAgent()
        notif = NotifAgent()
        memory = MemoryAgent()
        wellbeing = WellbeingAgent()
        task = TaskAgent()
        context = ContextAgent()

        # High ms delay (>600ms) reflects fatigued slow typing, not zero stress
        slow_res = asyncio.run(
            emotion.run({"sensor_data": {"typing_cadence": 1200}}, {}, None, None)
        )
        self.assertGreater(slow_res["sub_scores"]["typing_cadence"], 0.0)

        # Explicit JSON nulls across every field must not raise TypeError/AttributeError
        null_ctx = {
            "metadata": {"timestamp": None, "device_id": None, "session_id": None, "message_id": None},
            "user_state": {"stress_score": None, "emotion_label": None},
            "sensor_data": {
                "app_switches": None,
                "notification_count": None,
                "typing_cadence": None,
                "screen_on_time": None,
                "battery_level": None,
                "location": None,
            },
            "active_task": {"description": None, "progress": None, "deadline": None},
        }
        e_res = asyncio.run(emotion.run(null_ctx, {}, None, None))
        b_res = asyncio.run(burnout.run(null_ctx, {}, None, None))
        n_res = asyncio.run(notif.run(null_ctx, {}, None, None))
        m_res = asyncio.run(memory.run(null_ctx, {}, None, None))
        w_res = asyncio.run(wellbeing.run(null_ctx, {}, None, None))
        t_res = asyncio.run(task.run(null_ctx, {}, None, None))
        c_res = asyncio.run(context.run(null_ctx, {}, None, None))
        self.assertEqual(e_res["stress_score"], 0.0)
        self.assertFalse(b_res["model_used"])
        self.assertEqual(n_res["notification_count"], 0)
        self.assertFalse(m_res["has_memories"])
        self.assertFalse(w_res["crisis_detected"])
        self.assertIn("suggestions", t_res)
        self.assertEqual(c_res["location"], "unknown")

    def test_battery_boundary(self):
        self.assertEqual(BatteryMode.from_level(60), BatteryMode.AWARE)
        self.assertEqual(BatteryMode.from_level(61), BatteryMode.ACTIVE)
        self.assertEqual(BatteryMode.from_level(19), BatteryMode.GHOST)

    def test_stress_level_matches_unified_bands(self):
        self.assertEqual(StressLevel.label(49.9), "low")
        self.assertEqual(StressLevel.label(50.0), "medium")
        self.assertEqual(StressLevel.label(65.0), "high")
        self.assertEqual(StressLevel.label(75.0), "crisis")

    def test_burnout_agent_uses_phone_lora_score_and_orchestrator_keeps_phone_stress(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = SQLiteStore(os.path.join(tmp, "b.db"), os.path.join(tmp, ".k"))
            orch = Orchestrator(db=store, chroma=DummyChroma(), laptop_connections={})
            ctx = {
                "metadata": {"timestamp": 1700000000000, "device_id": "d1", "session_id": "s1", "message_id": "m2"},
                "user_state": {"stress_score": 82, "burnout_score": 88},
                "sensor_data": {"battery_level": 80, "app_switches": 22, "notification_count": 2},
            }
            card = asyncio.run(orch.process(ctx))
            self.assertIsNotNone(card)
            b_res = asyncio.run(BurnoutAgent().run(ctx, {}, store, None))
            self.assertTrue(b_res["model_used"])
            self.assertEqual(b_res["model_score"], 88.0)
            self.assertGreaterEqual(b_res["burnout_composite"], 60.0)
            store.close()


class VoiceSanitizationTests(unittest.TestCase):
    def test_sanitize_format_blocks_traversal(self):
        self.assertEqual(_sanitize_format("aac"), "aac")
        self.assertEqual(_sanitize_format(".WAV"), "wav")
        self.assertEqual(_sanitize_format("wav/../../../etc/passwd"), "wav")


class FastAPIEndpointTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self._orig_sqlite = settings.SQLITE_PATH
        self._orig_chroma = settings.CHROMA_PATH
        self._orig_enc = settings.ENCRYPTION_KEY_PATH
        self._orig_hmac = settings.ENFORCE_HMAC
        settings.SQLITE_PATH = os.path.join(self._tmp.name, "api.db")
        settings.CHROMA_PATH = os.path.join(self._tmp.name, "chroma")
        settings.ENCRYPTION_KEY_PATH = os.path.join(self._tmp.name, ".enc.key")

    def tearDown(self):
        settings.SQLITE_PATH = self._orig_sqlite
        settings.CHROMA_PATH = self._orig_chroma
        settings.ENCRYPTION_KEY_PATH = self._orig_enc
        settings.ENFORCE_HMAC = self._orig_hmac
        self._tmp.cleanup()

    def test_local_guard_my_data_telemetry_and_cors(self):
        with patch("main.ChromaStore", return_value=DummyChroma()), patch(
            "main.start_discovery_service", return_value=(None, None)
        ):
            with TestClient(main_mod.app) as client:
                # Telemetry with no data has null stressScore (not hardcoded 42)
                r = client.get("/api/telemetry")
                self.assertEqual(r.status_code, 200)
                self.assertIsNone(r.json()["stressScore"])

                # Proxy header simulating ngrok tunnel is blocked with 403
                r_proxy = client.get("/api/telemetry", headers={"X-Forwarded-For": "1.2.3.4"})
                self.assertEqual(r_proxy.status_code, 403)
                r_mydata_proxy = client.get("/api/my-data", headers={"X-Forwarded-For": "1.2.3.4"})
                self.assertEqual(r_mydata_proxy.status_code, 403)

                # Host header DNS rebinding attempt is blocked with 403
                r_rebind = client.get("/api/my-data", headers={"Host": "evil.example:8000"})
                self.assertEqual(r_rebind.status_code, 403)
                r_telemetry_rebind = client.get("/api/telemetry", headers={"Host": "evil.example:8000"})
                self.assertEqual(r_telemetry_rebind.status_code, 403)

                # Simulation endpoint is disabled when DEBUG=false
                orig_debug = settings.DEBUG
                try:
                    settings.DEBUG = False
                    r_sim = client.post("/api/handoff/simulate_disconnect")
                    self.assertEqual(r_sim.status_code, 404)
                finally:
                    settings.DEBUG = orig_debug

                # Laptop WS rejects missing Origin and accepts allowed chrome-extension origin
                with self.assertRaises(WebSocketDisconnect):
                    with client.websocket_connect("/ws/laptop"):
                        pass
                ext_origin = "chrome-extension://" + ("a" * 32)
                with client.websocket_connect("/ws/laptop", headers={"Origin": ext_origin}) as lws:
                    lws.send_json({"type": "REGISTER", "session_id": "laptop_test"})
                    reg = lws.receive_json()
                    self.assertEqual(reg["type"], "REGISTERED")
                    lws.send_json({"type": "PING"})
                    pong = lws.receive_json()
                    self.assertEqual(pong["type"], "PONG")

                # Local /api/my-data works
                r_get = client.get("/api/my-data")
                self.assertEqual(r_get.status_code, 200)
                r_del = client.delete("/api/my-data")
                self.assertEqual(r_del.status_code, 200)
                self.assertEqual(r_del.json()["status"], "deleted")

                # CORS blocks evil origin and allows chrome-extension
                r_evil = client.options(
                    "/health",
                    headers={"Origin": "https://evil.com", "Access-Control-Request-Method": "GET"},
                )
                self.assertNotIn("access-control-allow-origin", r_evil.headers)

                r_ext = client.options(
                    "/health",
                    headers={"Origin": ext_origin, "Access-Control-Request-Method": "GET"},
                )
                self.assertEqual(r_ext.headers.get("access-control-allow-origin"), ext_origin)

                # Voice WS text crisis check works even when VoiceAgent is None
                with client.websocket_connect("/ws/voice") as ws:
                    ws.send_json({"type": "voice_start", "format": "text"})
                    ws.send_json({"type": "voice_end", "text": "I want to kill myself"})
                    resp = ws.receive_json()
                    self.assertEqual(resp["type"], "VOICE_TRANSCRIPTION")
                    self.assertIn("14416", resp["response"])

                # HMAC enforcement rejects unauthenticated frames and persists signed telemetry
                settings.ENFORCE_HMAC = True
                with client.websocket_connect("/ws/android") as ws:
                    status_msg = ws.receive_json()  # LAPTOP_STATUS
                    self.assertEqual(status_msg["recent_tabs"], [])
                    payload = {
                        "metadata": {
                            "timestamp": 1700000000000,
                            "device_id": "d1",
                            "session_id": "s1",
                            "message_id": "m1",
                        },
                        "user_state": {"stress_score": 10},
                        "sensor_data": {"battery_level": 80},
                    }
                    ws.send_json(payload)
                    err = ws.receive_json()
                    self.assertIn("error", err)

                    # Unsigned feedback before auth must also be rejected
                    ws.send_json({"type": "feedback", "action_id": "a1", "user_reaction": "helpful"})
                    err_fb = ws.receive_json()
                    self.assertIn("error", err_fb)

                    payload["sig_ts"] = int(time.time())
                    canonical = json.dumps(payload, sort_keys=True, separators=(",", ":")).encode("utf-8")
                    sig = hmac.new(settings.HMAC_SECRET.encode("utf-8"), canonical, hashlib.sha256).hexdigest()
                    signed_payload = {**payload, "hmac_signature": sig}
                    ws.send_json(signed_payload)
                    post_auth_status = ws.receive_json()
                    self.assertEqual(post_auth_status["type"], "LAPTOP_STATUS")
                    card = ws.receive_json()
                    self.assertEqual(card["type"], "FRIDAY_CARD")

                    # Send a batch summary sync after telemetry so the server finishes persisting before disconnect
                    # Every frame must be signed now, not only the first one.
                    batch = {"type": "BATCH_SUMMARY_REQUEST", "raw_payload": "2 updates from Calendar", "sig_ts": int(time.time())}
                    batch_canon = json.dumps(batch, sort_keys=True, separators=(",", ":")).encode("utf-8")
                    batch["hmac_signature"] = hmac.new(settings.HMAC_SECRET.encode("utf-8"), batch_canon, hashlib.sha256).hexdigest()
                    ws.send_json(batch)
                    digest = ws.receive_json()
                    self.assertEqual(digest["type"], "INACTIVITY_DIGEST_RESPONSE")

                # Verify signed telemetry was actually persisted to SQLite
                after = client.get("/api/my-data").json()
                self.assertEqual(len(after["context_snapshots"]), 1)
                self.assertGreaterEqual(len(after["session_events"]), 1)


class DefaultSecretLanTests(unittest.TestCase):
    """The public default HMAC secret must never authenticate a non-loopback client."""

    class _Conn:
        def __init__(self, client_host, headers):
            self.client = type("C", (), {"host": client_host})()
            self.headers = headers
            self.query_params = {}

    def setUp(self):
        self._orig_secret = settings.HMAC_SECRET

    def tearDown(self):
        settings.HMAC_SECRET = self._orig_secret

    def _signed_headers(self):
        import time as _time

        ts = int(_time.time())
        sig = hmac.new(
            settings.HMAC_SECRET.encode("utf-8"), f"friday-auth:{ts}".encode("utf-8"), hashlib.sha256
        ).hexdigest()
        return {"x-friday-timestamp": str(ts), "x-friday-signature": sig, "host": "192.168.1.10:8000"}

    def test_default_secret_rejects_lan_client(self):
        from config import DEFAULT_HMAC_SECRET

        settings.HMAC_SECRET = DEFAULT_HMAC_SECRET
        self.assertTrue(settings.hmac_secret_is_default)
        conn = self._Conn("192.168.1.50", self._signed_headers())
        self.assertFalse(main_mod._verify_auth_headers(conn))
        self.assertFalse(main_mod._is_authorized_voice_conn(conn))

    def test_custom_secret_accepts_signed_lan_client(self):
        settings.HMAC_SECRET = "a3f1c9e2b7d84f60a1b2c3d4e5f60718"
        self.assertFalse(settings.hmac_secret_is_default)
        conn = self._Conn("192.168.1.50", self._signed_headers())
        self.assertTrue(main_mod._verify_auth_headers(conn))
        bad = self._Conn("192.168.1.50", {**self._signed_headers(), "x-friday-signature": "0" * 64})
        self.assertFalse(main_mod._verify_auth_headers(bad))


if __name__ == "__main__":
    unittest.main()
