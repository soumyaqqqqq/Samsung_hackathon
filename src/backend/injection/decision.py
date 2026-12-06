"""
FRIDAY - agents/decision.py
Assembles and scores response candidates from upstream agents and (when stressed) Ollama.
"""

from __future__ import annotations

import logging
from typing import Any

import httpx

import state as shared_state
from config import as_float, as_int, settings

logger = logging.getLogger("friday.agent.decision")


def _compute_action_quality(
    response_type: str,
    stress_score: float,
    memory_alignment: float,
    has_active_task: bool,
) -> float:
    """Dynamically compute Action Quality [0-100] for a candidate response."""
    type_specificity = {
        "CRISIS_SUPPORT": 1.00,
        "BURNOUT_WARNING": 0.85,
        "WELLBEING_NOTE": 0.80,
        "SUGGEST_BREAK": 0.65,
        "SUGGEST_FOCUS": 0.70,
        "BATCH_NOTIFICATIONS": 0.65,
        "CONTEXT_ALERT": 0.62,
        "DEADLINE_APPROACHING": 0.75,
        "DEADLINE_URGENT": 0.85,
        "STRESS_CHECK_IN": 0.72,
        "MEMORY_PROMPT": 0.68,
        "LLM_GENERATED": 0.80,
        "GENERIC": 0.40,
        "DEADLINE_MISSED": 0.78,
    }
    base = type_specificity.get(response_type, 0.50) * 100

    stress_types = {
        "CRISIS_SUPPORT",
        "BURNOUT_WARNING",
        "WELLBEING_NOTE",
        "STRESS_CHECK_IN",
        "SUGGEST_BREAK",
        "LLM_GENERATED",
        "MEMORY_PROMPT",
    }
    if response_type in stress_types and stress_score >= 65:
        stress_bonus = (stress_score - 65) * 0.35
    elif (
        response_type in {"SUGGEST_FOCUS", "DEADLINE_APPROACHING", "DEADLINE_URGENT"}
        and has_active_task
    ):
        stress_bonus = 8.0
    else:
        stress_bonus = 0.0

    memory_bonus = (memory_alignment / 100) * 10
    quality = min(base + stress_bonus + memory_bonus, 100.0)
    return round(quality, 1)


def _compute_intrusiveness(
    response_type: str,
    stress_score: float,
    notification_count: int,
    screen_on_seconds: int,
) -> float:
    """Dynamically compute Intrusiveness Penalty [0-100] (higher = more intrusive)."""
    type_base = {
        "CRISIS_SUPPORT": 0.0,
        "BURNOUT_WARNING": 20.0,
        "WELLBEING_NOTE": 25.0,
        "SUGGEST_BREAK": 25.0,
        "SUGGEST_FOCUS": 40.0,
        "BATCH_NOTIFICATIONS": 35.0,
        "CONTEXT_ALERT": 40.0,
        "DEADLINE_APPROACHING": 45.0,
        "DEADLINE_URGENT": 60.0,
        "STRESS_CHECK_IN": 30.0,
        "MEMORY_PROMPT": 20.0,
        "LLM_GENERATED": 25.0,
        "GENERIC": 50.0,
        "DEADLINE_MISSED": 65.0,
    }
    base = type_base.get(response_type, 50.0)
    stress_factor = (stress_score / 100) * 15
    notif_factor = min(notification_count * 1.5, 15.0)
    screen_minutes = screen_on_seconds / 60
    fatigue_factor = min(max(screen_minutes - 120, 0) * 0.1, 10.0)

    intrusiveness = min(base + stress_factor + notif_factor + fatigue_factor, 100.0)
    return round(intrusiveness, 1)


class DecisionAgent:
    """Collects candidates from upstream agents and optional Ollama fallback."""

    async def run(
        self,
        ctx: dict,
        previous_results: dict[str, Any],
        db,
        chroma,
    ) -> dict[str, Any]:
        state = ctx.get("user_state") or {}
        sensor = ctx.get("sensor_data") or {}

        emotion_result = previous_results.get("emotion") or {}
        stress_score = as_float(
            emotion_result.get("stress_score", state.get("stress_score")), 0.0
        )
        emotion_label = (
            emotion_result.get("emotion_label")
            or state.get("emotion_label")
            or "low"
        )
        notification_count = as_int(sensor.get("notification_count"), 0)
        screen_on_seconds = as_int(sensor.get("screen_on_time"), 0)
        has_active_task = ctx.get("active_task") is not None
        mem_res = previous_results.get("memory") or {}
        memory_alignment = (
            as_float(mem_res.get("alignment_score"), 50.0)
            if mem_res and mem_res.get("has_memories", True)
            else 50.0
        )

        # 0. Crisis check — never rewrite with LLM and never silence
        wellbeing_result = previous_results.get("wellbeing", {})
        if wellbeing_result.get("crisis_detected") and wellbeing_result.get("wellbeing_note"):
            return {
                "candidates": [
                    {
                        "text": wellbeing_result["wellbeing_note"],
                        "type": "CRISIS_SUPPORT",
                        "action_quality": 100.0,
                        "intrusiveness": 0.0,
                        "score_override": 100.0,
                        "agent": "wellbeing",
                    }
                ]
            }

        candidates: list[dict] = []

        # 1. Task suggestions
        task_result = previous_results.get("task", {})
        for sug in task_result.get("suggestions", []):
            rtype = sug["type"]
            candidates.append(
                {
                    "text": sug["text"],
                    "type": rtype,
                    "action_quality": _compute_action_quality(
                        rtype, stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        rtype, stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "task",
                }
            )

        # 2. Wellbeing note (burnout / sustained high stress)
        wellbeing_note = wellbeing_result.get("wellbeing_note")
        if wellbeing_note:
            candidates.append(
                {
                    "text": wellbeing_note,
                    "type": "WELLBEING_NOTE",
                    "action_quality": _compute_action_quality(
                        "WELLBEING_NOTE", stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        "WELLBEING_NOTE", stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "wellbeing",
                }
            )

        # 3. Burnout recommendation
        burnout_result = previous_results.get("burnout", {})
        burnout_rec = burnout_result.get("recommendation")
        if burnout_rec and burnout_result.get("risk_label") in {"high", "critical"}:
            candidates.append(
                {
                    "text": burnout_rec,
                    "type": "BURNOUT_WARNING",
                    "action_quality": _compute_action_quality(
                        "BURNOUT_WARNING", stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        "BURNOUT_WARNING", stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "burnout",
                }
            )

        # 4. Notification overload summary
        notif_result = previous_results.get("notif", {})
        notif_summary = notif_result.get("summary")
        if notif_summary and notif_result.get("notification_count", 0) >= 5:
            candidates.append(
                {
                    "text": notif_summary,
                    "type": "BATCH_NOTIFICATIONS",
                    "action_quality": _compute_action_quality(
                        "BATCH_NOTIFICATIONS", stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        "BATCH_NOTIFICATIONS", stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "notif",
                }
            )

        # 5. Context anomalies / battery warnings
        context_result = previous_results.get("context", {})
        ctx_anomaly = context_result.get("anomaly") or {}
        if ctx_anomaly.get("message"):
            candidates.append(
                {
                    "text": ctx_anomaly["message"],
                    "type": "CONTEXT_ALERT",
                    "action_quality": _compute_action_quality(
                        "CONTEXT_ALERT", stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        "CONTEXT_ALERT", stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "context",
                }
            )
        elif context_result.get("battery_note"):
            candidates.append(
                {
                    "text": context_result["battery_note"],
                    "type": "CONTEXT_ALERT",
                    "action_quality": _compute_action_quality(
                        "CONTEXT_ALERT", stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        "CONTEXT_ALERT", stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "context",
                }
            )

        # 6. Emotion summary
        emotion_summary = emotion_result.get("summary", "")
        if emotion_summary:
            candidates.append(
                {
                    "text": emotion_summary,
                    "type": "STRESS_CHECK_IN",
                    "action_quality": _compute_action_quality(
                        "STRESS_CHECK_IN", stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        "STRESS_CHECK_IN", stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "emotion",
                }
            )

        # 7. Memory prompt (if strong memory match)
        mem_result = previous_results.get("memory", {})
        if mem_result.get("alignment_score", 0) >= 60:
            memories = mem_result.get("memories", [])
            if memories:
                top_mem = memories[0]
                top_mem_text = top_mem.get("text", "")
                top_metadata = top_mem.get("metadata") or {}

                prev_action = top_metadata.get("action")
                prev_location = top_metadata.get("location", "home")

                if not prev_action and "Action: " in top_mem_text:
                    prev_action = top_mem_text.split("Action: ")[-1].strip()

                if prev_action:
                    if "I remember" in prev_action:
                        mem_text = "I noticed similar stress levels earlier today. How are you holding up?"
                    else:
                        mem_text = f"Earlier when you were at {prev_location}, we tried: '{prev_action}'. Would you like to do that again?"
                else:
                    mem_text = "I noticed similar patterns in your activity earlier. How are you feeling?"

                candidates.append(
                    {
                        "text": mem_text,
                        "type": "MEMORY_PROMPT",
                        "action_quality": _compute_action_quality(
                            "MEMORY_PROMPT", stress_score, memory_alignment, has_active_task
                        ),
                        "intrusiveness": _compute_intrusiveness(
                            "MEMORY_PROMPT", stress_score, notification_count, screen_on_seconds
                        ),
                        "agent": "memory",
                    }
                )

        # 8. LLM-generated empathetic response (only when stressed and voice is idle)
        is_stressed = stress_score >= 65 or emotion_label in {
            "high",
            "crisis",
            "stressed",
            "anxious",
            "overwhelmed",
        }
        if is_stressed:
            llm_candidate = await self._llm_candidate(
                ctx,
                previous_results,
                stress_score,
                memory_alignment,
                has_active_task,
                notification_count,
                screen_on_seconds,
            )
            if llm_candidate:
                candidates.append(llm_candidate)

        # 9. Guarantee at least one candidate
        if not candidates:
            candidates.append(
                {
                    "text": "I'm here if you need anything.",
                    "type": "GENERIC",
                    "action_quality": _compute_action_quality(
                        "GENERIC", stress_score, memory_alignment, has_active_task
                    ),
                    "intrusiveness": _compute_intrusiveness(
                        "GENERIC", stress_score, notification_count, screen_on_seconds
                    ),
                    "agent": "decision",
                }
            )

        logger.info("DecisionAgent → %d candidates assembled", len(candidates))
        return {"candidates": candidates}

    async def _llm_candidate(
        self,
        ctx: dict,
        previous_results: dict,
        stress_score: float,
        memory_alignment: float,
        has_active_task: bool,
        notification_count: int,
        screen_on_seconds: int,
    ) -> dict | None:
        state = ctx.get("user_state", {})
        sensor = ctx.get("sensor_data", {})
        mem_ctx = previous_results.get("memory", {}).get("memory_context", "")
        task = ctx.get("active_task")
        emotion = previous_results.get("emotion", {})

        stress_label = emotion.get("emotion_label", state.get("emotion_label", "medium"))
        location = sensor.get("location", "unknown location")
        task_desc = (
            (task.get("description") or task.get("name") or "active task")
            if isinstance(task, dict)
            else "no active task"
        )

        system_prompt = (
            "You are FRIDAY, an empathetic AI assistant embedded in a Samsung device. "
            "Your goal is to reduce cognitive load and support the user emotionally. "
            "Keep responses under 2 sentences. Be warm, concise, and non-intrusive. "
            "Never sound like a push notification. Sound like a thoughtful friend."
        )
        user_prompt = (
            f"User state: stress level is {stress_label}. "
            f"Location: {location}. "
            f"Active task: {task_desc}. "
            f"{mem_ctx}\n\n"
            "Generate one empathetic, helpful message for the user right now."
        )

        try:
            if shared_state.is_voice_active():
                logger.info("Skipping background LLM candidate — voice command has priority")
                return None

            async with shared_state.get_ollama_lock():
                if shared_state.is_voice_active():
                    return None
                async with httpx.AsyncClient(timeout=settings.LLM_TIMEOUT) as client:
                    resp = await client.post(
                        f"{settings.OLLAMA_BASE_URL}/api/generate",
                        json={
                            "model": settings.FALLBACK_LLM_MODEL,
                            "prompt": f"<system>{system_prompt}</system>\n{user_prompt}",
                            "stream": False,
                            "options": {"temperature": 0.7, "num_predict": 80},
                        },
                    )
                    resp.raise_for_status()
                    text = resp.json().get("response", "").strip()

                    if text:
                        return {
                            "text": text,
                            "type": "LLM_GENERATED",
                            "action_quality": _compute_action_quality(
                                "LLM_GENERATED", stress_score, memory_alignment, has_active_task
                            ),
                            "intrusiveness": _compute_intrusiveness(
                                "LLM_GENERATED", stress_score, notification_count, screen_on_seconds
                            ),
                            "agent": "llm",
                        }
        except httpx.TimeoutException:
            logger.warning("LLM call timed out — using rule-based candidates only")
        except Exception as exc:
            logger.warning("LLM call failed: %s", exc)

        return None
