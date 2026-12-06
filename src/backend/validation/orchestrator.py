"""
FRIDAY - orchestrator.py
Context interpretation, agent routing, response assembly.
"""

from __future__ import annotations

import asyncio
import importlib
import logging
import uuid
from typing import Any, Optional

from config import (
    AGENT_REGISTRY,
    APP_SWITCH_OVERLOAD,
    NOTIF_OVERLOAD_THRESHOLD,
    ROUTING_RULES,
    BatteryMode,
    as_float,
    as_int,
    scoring_weights,
    settings,
)

logger = logging.getLogger("friday.orchestrator")


class Orchestrator:
    """Routes ContextObjects to the right agent chains and assembles responses."""

    def __init__(self, db, chroma, laptop_connections: dict):
        self.db = db
        self.chroma = chroma
        self.laptop_connections = laptop_connections

        self._agents: dict[str, Any] = {}
        self._pending_actions: dict[str, int] = {}
        self._bg_tasks: set[asyncio.Task] = set()
        self._lock = asyncio.Lock()

    async def drain_background_tasks(self):
        """Cancel pending memory-write tasks and clear pending actions (used by erase/shutdown)."""
        tasks = list(self._bg_tasks)
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        async with self._lock:
            self._pending_actions.clear()

    def _target_laptops(self, session_id: str) -> list:
        ws = self.laptop_connections.get(session_id)
        if ws is not None:
            return [ws]
        return list(self.laptop_connections.values())

    async def process(self, ctx: dict) -> Optional[dict]:
        """Accepts a validated ContextObject dict and returns an action card or None."""
        meta = ctx.get("metadata") or {}
        sensor = ctx.get("sensor_data") or {}
        user_state = ctx.get("user_state") or {}

        session_id = meta.get("session_id") or "unknown"
        user_id = meta.get("device_id") or "unknown"
        battery = as_int(sensor.get("battery_level"), 100)
        mode = BatteryMode.from_level(battery)

        # Offline replays are only recorded, never re-orchestrated
        if ctx.get("is_offline_replay"):
            logger.info("Recorded offline replay snapshot for session %s", session_id)
            return None

        # Push real-time telemetry updates to connected laptop(s)
        for ws in self._target_laptops(session_id):
            stress_score = as_float(user_state.get("stress_score"), 0.0)
            try:
                await ws.send_json(
                    {"type": "INTERRUPTION_SHIELD", "stress_score": stress_score}
                )
            except Exception as exc:
                logger.warning("Failed to push interruption shield: %s", exc)

            active_media = sensor.get("active_media")
            if isinstance(active_media, dict) and active_media:
                try:
                    await ws.send_json(
                        {"type": "MEDIA_HANDOFF", "active_media": active_media}
                    )
                except Exception as exc:
                    logger.warning("Failed to push media handoff: %s", exc)

            active_page = sensor.get("active_page")
            if isinstance(active_page, dict) and active_page:
                try:
                    await ws.send_json(
                        {"type": "PAGE_HANDOFF", "active_page": active_page}
                    )
                except Exception as exc:
                    logger.warning("Failed to push page handoff: %s", exc)

        # Ghost mode: no inference, just log
        if mode == BatteryMode.GHOST:
            logger.info("Ghost mode active (battery %s%%) — skipping inference", battery)
            return None

        condition, agent_names = self._route(ctx)
        logger.info("Condition: %s | Chain: %s", condition, agent_names)

        effective_ctx, agent_results = await self._run_chain(agent_names, ctx)

        score, response_text, agent_used = self._assemble(
            effective_ctx, agent_results, condition
        )

        logger.info(
            "Response score: %.1f / 100 (threshold %.1f)",
            score,
            settings.RESPONSE_SCORE_THRESHOLD,
        )

        if score < settings.RESPONSE_SCORE_THRESHOLD:
            logger.info("Score below threshold → SILENCE")
            if self.db:
                await asyncio.to_thread(
                    self.db.log_kpi,
                    user_id=user_id,
                    stress_score=as_float(effective_ctx["user_state"].get("stress_score"), 0.0),
                    suggested_action="[SILENCED]",
                    response_score=score,
                    user_reaction=None,
                    agent_type=agent_used,
                )
            return None

        action_id = str(uuid.uuid4())
        response = {
            "type": "FRIDAY_CARD",
            "action_id": action_id,
            "score": round(score, 1),
            "condition": condition,
            "message": response_text,
            "agent": agent_used,
            "timestamp": meta.get("timestamp", 0),
            "laptop_active": len(self.laptop_connections) > 0,
        }

        if self.db:
            log_id = await asyncio.to_thread(
                self.db.log_kpi,
                user_id=user_id,
                stress_score=as_float(effective_ctx["user_state"].get("stress_score"), 0.0),
                suggested_action=response_text,
                response_score=score,
                user_reaction=None,
                agent_type=agent_used,
            )
            async with self._lock:
                if len(self._pending_actions) >= 500:
                    oldest_key = next(iter(self._pending_actions))
                    self._pending_actions.pop(oldest_key, None)
                self._pending_actions[action_id] = log_id

        await self._push_to_laptop(session_id, response)

        task = asyncio.create_task(self._store_memory(effective_ctx, response_text, agent_used))
        self._bg_tasks.add(task)
        task.add_done_callback(self._bg_tasks.discard)

        return response

    async def record_feedback(self, action_id: str, reaction: str):
        """Update KPI log and adjust scoring weights without inverting intrusiveness penalty."""
        async with self._lock:
            log_id = self._pending_actions.pop(action_id, None)
            if log_id and self.db:
                await asyncio.to_thread(
                    self.db.update_reaction, log_id=log_id, reaction=reaction
                )

            step = settings.RLHF_STEP
            if reaction == "helpful":
                scoring_weights.w_emotion += step * 0.5
                scoring_weights.w_memory += step * 0.5
            elif reaction == "dismissed":
                # Higher w_intrusive increases the weight on (100 - intrusiveness), penalizing loud cards
                scoring_weights.w_intrusive = min(0.50, scoring_weights.w_intrusive + step)
            elif reaction == "ignored":
                scoring_weights.w_intrusive = min(0.50, scoring_weights.w_intrusive + step * 0.5)

            scoring_weights.renormalize()
            new_w = scoring_weights.as_dict()

        logger.info("RLHF Feedback recorded: reaction=%s, new_weights=%s", reaction, new_w)

    def agent_status(self) -> dict:
        """Return which agents are loaded."""
        return {
            name: ("loaded" if name in self._agents else "lazy")
            for name in AGENT_REGISTRY
        }

    def _route(self, ctx: dict) -> tuple[str, list[str]]:
        """Determine the highest-priority matching condition and its agent chain."""
        sensor = ctx.get("sensor_data") or {}
        state = ctx.get("user_state") or {}

        stress = as_float(state.get("stress_score"), 0.0)
        notif_count = as_int(sensor.get("notification_count"), 0)
        app_switches = as_int(sensor.get("app_switches"), 0)
        active_task = ctx.get("active_task")
        location = sensor.get("location")

        flags: dict[str, bool] = {
            "burnout_risk": stress >= 75 and app_switches >= 20,
            "high_stress": stress >= 65 or bool(ctx.get("text_input")),
            "notification_overload": (
                notif_count >= NOTIF_OVERLOAD_THRESHOLD
                or app_switches >= APP_SWITCH_OVERLOAD
            ),
            "task_active": active_task is not None,
            "context_shift": bool(location and location != "unknown"),
            "default": True,
        }

        for rule in sorted(ROUTING_RULES, key=lambda r: r["priority"]):
            if flags.get(rule["condition"], False):
                return rule["condition"], rule["agents"]

        return "default", ["emotion", "decision"]

    async def _run_chain(self, agent_names: list[str], ctx: dict) -> tuple[dict, dict[str, Any]]:
        """Lazy-load and run each agent in the chain, updating effective_ctx mid-chain."""
        results: dict[str, Any] = {}
        effective_ctx = ctx
        for name in agent_names:
            agent = self._load_agent(name)
            if agent is None:
                logger.warning("Agent '%s' could not be loaded — skipping", name)
                continue
            try:
                result = await agent.run(effective_ctx, results, self.db, self.chroma)
                results[name] = result
                if name == "emotion" and isinstance(result, dict) and "stress_score" in result:
                    effective_state = dict(effective_ctx.get("user_state") or {})
                    # Respect on-device ML stress_score when supplied by the phone; fall back to EmotionAgent otherwise.
                    if effective_state.get("stress_score") is None or isinstance(effective_state.get("stress_score"), bool):
                        effective_state["stress_score"] = result["stress_score"]
                        effective_state["emotion_label"] = result.get(
                            "emotion_label", effective_state.get("emotion_label", "low")
                        )
                    else:
                        from config import StressLevel
                        effective_state["emotion_label"] = StressLevel.label(as_float(effective_state["stress_score"], 0.0))
                    effective_ctx = {**effective_ctx, "user_state": effective_state}
            except Exception as exc:
                logger.exception("Agent '%s' raised: %s", name, exc)
                results[name] = {"error": str(exc)}
        return effective_ctx, results

    def _load_agent(self, name: str) -> Optional[Any]:
        """Lazy-load an agent by name from the registry."""
        if name in self._agents:
            return self._agents[name]

        spec = AGENT_REGISTRY.get(name)
        if not spec:
            logger.error("Unknown agent: %s", name)
            return None

        try:
            module = importlib.import_module(spec["module"])
            cls = getattr(module, spec["class"])
            instance = cls()
            self._agents[name] = instance
            logger.info("Lazy-loaded agent: %s", name)
            return instance
        except Exception as exc:
            logger.exception("Failed to load agent '%s': %s", name, exc)
            return None

    def _assemble(
        self,
        ctx: dict,
        results: dict[str, Any],
        condition: str,
    ) -> tuple[float, str, str]:
        """Score each candidate response and pick the best one."""
        decision_result = results.get("decision", {})
        candidates = decision_result.get("candidates", [])

        if not candidates:
            emotion_result = results.get("emotion", {})
            fallback_text = emotion_result.get(
                "summary", "I noticed something. How are you holding up?"
            )
            candidates = [{"text": fallback_text, "agent": "emotion"}]

        best_score = -1.0
        best_text = candidates[0]["text"]
        best_agent = candidates[0].get("agent", "decision")

        state = ctx.get("user_state", {})
        sensor = ctx.get("sensor_data", {})

        for cand in candidates:
            score = self._score_candidate(cand, state, sensor, results)
            if score > best_score:
                best_score = score
                best_text = cand["text"]
                best_agent = cand.get("agent", "decision")

        return best_score, best_text, best_agent

    def _score_candidate(
        self,
        candidate: dict,
        state: dict,
        sensor: dict,
        results: dict,
    ) -> float:
        """Compute weighted score [0-100] unless candidate provides an explicit override."""
        if "score_override" in candidate:
            return float(candidate["score_override"])

        w = scoring_weights
        emotional_relevance = min(max(as_float(state.get("stress_score"), 0.0), 0.0), 100.0)
        timing_score = self._compute_timing(sensor)
        memory_data = results.get("memory") or {}
        if memory_data and memory_data.get("has_memories", True):
            memory_score = as_float(memory_data.get("alignment_score"), 50.0)
        else:
            memory_score = 50.0
        action_quality = as_float(candidate.get("action_quality"), 60.0)
        intrusiveness_raw = as_float(candidate.get("intrusiveness"), 50.0)
        intrusiveness_penalty = 100.0 - intrusiveness_raw

        score = (
            emotional_relevance * w.w_emotion
            + timing_score * w.w_timing
            + memory_score * w.w_memory
            + action_quality * w.w_action
            + intrusiveness_penalty * w.w_intrusive
        )
        return round(score, 2)

    def _compute_timing(self, sensor: dict) -> float:
        """Timing score (0-100) based on battery and session length."""
        battery = max(0, min(as_int(sensor.get("battery_level"), 100), 100))
        screen_min = max(0.0, as_float(sensor.get("screen_on_time"), 0.0) / 60.0)

        battery_factor = battery / 100.0
        fatigue_factor = max(0.0, 1.0 - screen_min / 180.0)
        return round((battery_factor * 0.5 + fatigue_factor * 0.5) * 100.0, 1)

    async def _push_to_laptop(self, session_id: str, response: dict):
        """Forward a UI command to connected Laptop Chrome Extension(s)."""
        targets = self._target_laptops(session_id)
        if not targets:
            return

        ui_command = {
            "type": "SHOW_CONTINUITY",
            "action_id": response["action_id"],
            "content": {
                "title": "FRIDAY",
                "message": response["message"],
                "score": response["score"],
                "condition": response["condition"],
                "source_device": "android",
            },
        }
        for ws in targets:
            try:
                await ws.send_json(ui_command)
            except Exception as exc:
                logger.warning("Failed to push to laptop: %s", exc)

    async def _store_memory(self, ctx: dict, response_text: str, agent_used: str = ""):
        """Compress and store a memory episode in ChromaDB without blocking loop."""
        if agent_used == "memory" or "I remember" in response_text:
            return
        if not self.chroma:
            return
        try:
            meta = ctx["metadata"]
            state = ctx.get("user_state", {})
            sensor = ctx.get("sensor_data", {})

            summary = (
                f"[{meta['timestamp']}] "
                f"Stress={state.get('stress_score', 0)} "
                f"Emotion={state.get('emotion_label', 'unknown')} "
                f"Location={sensor.get('location', 'unknown')} "
                f"Action: {response_text[:100]}"
            )

            await asyncio.to_thread(
                self.chroma.add_memory,
                doc_id=meta["message_id"],
                text=summary,
                metadata={
                    "timestamp": str(meta["timestamp"]),
                    "session_id": str(meta["session_id"]),
                    "device_id": str(meta["device_id"]),
                    "emotion": str(state.get("emotion_label", "unknown")),
                    "stress_score": str(state.get("stress_score", 0)),
                    "location": str(sensor.get("location", "unknown")),
                    "action": response_text,
                },
            )
        except Exception as exc:
            logger.warning("Memory storage failed: %s", exc)
