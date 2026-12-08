"""
FRIDAY - agents/emotion.py
Calculates a stress score (0–100) from real behavioral signals.
Uses a deterministic weighted formula; no LLM call needed.
"""

from __future__ import annotations

import logging
from typing import Any

from config import StressLevel, as_float, as_int

logger = logging.getLogger("friday.agent.emotion")


class EmotionAgent:
    """
    Deterministic emotion/stress scorer.

    Input signals (all from sensor_data):
      - app_switches       : rapid switching → stress (30%)
      - notification_count : overload → stress (30%)
      - typing_cadence     : inter-keystroke delay in ms (0=idle, >600ms=fatigue) (20%)
      - screen_on_time     : long sessions in seconds → fatigue (20%)
    """

    # Signal weights (sum = 1.0, real signals only — typo_rate removed)
    _WEIGHTS = {
        "app_switches": 0.30,
        "notification_count": 0.30,
        "typing_cadence": 0.20,
        "screen_on_time": 0.20,
    }

    # Normalisation ceilings (values at which the sub-score hits 100)
    _CEILINGS = {
        "app_switches": 30,      # 30+ switches → max
        "notification_count": 20,  # 20+ notifications → max
        "typing_cadence": 1600,  # >= 1600 ms inter-key delay → max fatigue
        "screen_on_time": 10800, # 3 h of screen-on → max fatigue
    }

    async def run(
        self,
        ctx: dict,
        previous_results: dict[str, Any],
        db,
        chroma,
    ) -> dict[str, Any]:
        sensor = ctx.get("sensor_data") or {}

        sub_scores: dict[str, float] = {}

        # 1. App switches
        sub_scores["app_switches"] = self._normalise(
            as_float(sensor.get("app_switches"), 0.0),
            self._CEILINGS["app_switches"],
        )

        # 2. Notification count
        notif_count = as_int(sensor.get("notification_count"), 0)
        sub_scores["notification_count"] = self._normalise(
            float(notif_count), self._CEILINGS["notification_count"]
        )

        # 3. Typing cadence (inter-keystroke delay in ms: 0=idle, >600ms=slow/fatigued)
        raw_cadence = as_float(sensor.get("typing_cadence"), 0.0)
        if raw_cadence <= 0:
            cadence_stress = 0.0
        elif raw_cadence <= 180.0:
            # Rapid burst tapping (10-180ms) indicates mild urgency without dominating fatigue
            cadence_stress = 35.0
        elif raw_cadence <= 600.0:
            # Steady typing cadence
            cadence_stress = 0.0
        else:
            cadence_stress = round(
                min(max((raw_cadence - 600.0) / 1000.0, 0.0), 1.0) * 100, 2
            )
        sub_scores["typing_cadence"] = cadence_stress

        # 4. Screen on time
        sub_scores["screen_on_time"] = self._normalise(
            as_float(sensor.get("screen_on_time"), 0.0),
            self._CEILINGS["screen_on_time"],
        )

        # Weighted average
        composite = sum(sub_scores[k] * self._WEIGHTS[k] for k in self._WEIGHTS)
        composite = round(min(max(composite, 0.0), 100.0), 2)

        emotion_label = StressLevel.label(composite)

        logger.info("EmotionAgent → stress=%s label=%s", composite, emotion_label)

        return {
            "stress_score": composite,
            "emotion_label": emotion_label,
            "sub_scores": sub_scores,
            "summary": self._generate_summary(composite, emotion_label, {"notification_count": notif_count}),
        }

    # ──────────────────────────────────────────────────────────────────────────
    # Helpers
    # ──────────────────────────────────────────────────────────────────────────

    @staticmethod
    def _normalise(value: float, ceiling: float) -> float:
        """Clamp value to [0, ceiling], then scale to 0–100."""
        if ceiling <= 0:
            return 0.0
        return round(min(max(float(value) / ceiling, 0.0), 1.0) * 100, 2)

    @staticmethod
    def _generate_summary(score: float, label: str, sensor: dict) -> str:
        """Human-readable explanation of the current emotional state."""
        if label == "crisis":
            return (
                "You seem to be under intense pressure right now. "
                "Looks like a lot is happening — want to take a quick breath?"
            )
        if label == "high":
            notif = sensor.get("notification_count", 0)
            if notif >= 10:
                return (
                    f"You have {notif} notifications piling up and your activity "
                    "looks a bit scattered. Want me to help prioritise?"
                )
            return "Looks like you're stressed. Want to prioritise your tasks?"
        if label == "medium":
            return "You seem a bit busy. I'm keeping an eye out for you."
        return "You seem calm. Carry on!"
