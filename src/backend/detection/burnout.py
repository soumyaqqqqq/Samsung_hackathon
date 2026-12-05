"""
FRIDAY - detection/burnout.py
Dedicated burnout prediction agent.
Uses sustained stress history, workload indicators, and recovery headroom.
"""
from __future__ import annotations

import logging
from typing import Any

from config import as_float

logger = logging.getLogger("friday.agent.burnout")


class BurnoutAgent:
    """
    Predicts burnout risk using historical stress and workload data.
    Complements WellbeingAgent with explicit burnout-specific logic.
    """

    _W_SUSTAINED = 0.45
    _W_WORKLOAD = 0.45
    _W_RECOVERY = 0.10

    async def run(
        self,
        ctx: dict,
        previous_results: dict[str, Any],
        db,
        chroma,
    ) -> dict[str, Any]:
        meta = ctx.get("metadata") or {}
        user_id = meta.get("device_id") or "unknown"
        sensor = ctx.get("sensor_data") or {}

        # ── 1. Sustained stress ───────────────────────────────────────────────
        recent = db.recent_stress_logs(user_id=user_id, limit=50) if db else []
        avg_recent_stress = (
            sum(as_float(r.get("stress_score"), 0.0) for r in recent) / len(recent)
            if recent
            else 0.0
        )
        sustained_score = min(max(avg_recent_stress, 0.0), 100.0)

        # ── 2. Workload indicators ────────────────────────────────────────────
        app_switches = as_float(sensor.get("app_switches"), 0.0)
        notif_count = as_float(sensor.get("notification_count"), 0.0)
        screen_minutes = as_float(sensor.get("screen_on_time"), 0.0) / 60.0
        workload_score = min(
            max(
                (app_switches / 30.0 * 40.0)
                + (notif_count / 20.0 * 30.0)
                + (screen_minutes / 240.0 * 30.0),
                0.0,
            ),
            100.0,
        )

        # ── 3. Recovery indicator ─────────────────────────────────────────────
        battery = min(max(as_float(sensor.get("battery_level"), 100.0), 0.0), 100.0)
        charging = bool(sensor.get("is_charging", False))
        recovery_score = 0.0 if charging else max(0.0, min(100.0, 100.0 - battery))

        # ── 4. Deterministic composite ────────────────────────────────────────
        composite = round(
            min(
                max(
                    sustained_score * self._W_SUSTAINED
                    + workload_score * self._W_WORKLOAD
                    + recovery_score * self._W_RECOVERY,
                    0.0,
                ),
                100.0,
            ),
            2,
        )

        risk_label = (
            "critical" if composite >= 80 else
            "high"     if composite >= 60 else
            "medium"   if composite >= 40 else
            "low"
        )

        logger.info("BurnoutAgent → composite=%s risk=%s", composite, risk_label)

        return {
            "burnout_composite": composite,
            "risk_label":        risk_label,
            "sustained_score":   round(sustained_score, 1),
            "workload_score":    round(workload_score, 1),
            "recovery_score":    round(recovery_score, 1),
            "model_score":       None,
            "model_used":        False,
            "recommendation":    self._recommend(risk_label),
        }

    def _recommend(self, risk: str) -> str:
        recs = {
            "critical": "Please prioritise rest. Consider blocking your calendar for tomorrow morning.",
            "high":     "You're burning through energy fast. A short break now will pay off.",
            "medium":   "Watch your workload — try to finish one thing before starting another.",
            "low":      "You're managing well. Keep it up!",
        }
        return recs.get(risk, "")