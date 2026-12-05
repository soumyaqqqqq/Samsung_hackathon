"""
FRIDAY - agents/memory.py
ChromaDB semantic search, history injection.

Retrieves past episodes similar to the current context and injects
them as enriched memory into subsequent agents.
"""

from __future__ import annotations

import asyncio
import logging
from typing import Any

from config import as_float, as_int, settings

logger = logging.getLogger("friday.agent.memory")


class MemoryAgent:
    """Semantic memory retrieval agent."""

    async def run(
        self,
        ctx: dict,
        results: dict[str, Any],
        db,
        chroma,
    ) -> dict[str, Any]:
        state = ctx.get("user_state") or {}
        sensor = ctx.get("sensor_data") or {}

        query = self._build_query(state, sensor)

        memories: list[dict] = []
        if chroma is not None:
            memories = await asyncio.to_thread(
                chroma.query_memories,
                query_text=query,
                n_results=settings.MAX_MEMORY_RESULTS,
            )

        alignment_score = self._alignment_score(memories)
        memory_context = self._build_context_text(memories)

        logger.info(
            "MemoryAgent → retrieved %d memories, alignment=%.1f",
            len(memories),
            alignment_score,
        )

        return {
            "memories": memories,
            "has_memories": bool(memories),
            "alignment_score": alignment_score,
            "memory_context": memory_context,
        }

    # ──────────────────────────────────────────────────────────────────────────
    # Helpers
    # ──────────────────────────────────────────────────────────────────────────

    def _build_query(self, state: dict, sensor: dict) -> str:
        """Compose a descriptive query string for vector similarity search."""
        parts = []

        label = state.get("emotion_label") or "unknown"
        location = sensor.get("location") or "unknown"
        stress = as_int(state.get("stress_score"), 0)

        parts.append(f"emotion:{label}")
        parts.append(f"location:{location}")
        parts.append(f"stress:{stress}")

        if as_int(sensor.get("notification_count"), 0) >= 10:
            parts.append("notification_overload")

        if as_int(sensor.get("app_switches"), 0) >= 15:
            parts.append("app_switching_high")

        return " ".join(parts)

    def _alignment_score(self, memories: list[dict]) -> float:
        """Score 0–100 based on similarity of top memory."""
        if not memories:
            return 0.0

        top_distance = memories[0].get("distance", 1.0)
        score = max(0.0, (1.0 - top_distance / 2.0)) * 100
        return round(score, 2)

    def _build_context_text(self, memories: list[dict]) -> str:
        """Summarise retrieved memories into a short prompt injection."""
        if not memories:
            return "No relevant past episodes found."

        lines = []
        for i, mem in enumerate(memories[:3], start=1):
            text = mem.get("text", "")
            dist = mem.get("distance", 1.0)
            similarity = round((1.0 - dist / 2.0) * 100)
            lines.append(f"{i}. [{similarity}% match] {text}")

        return "Relevant past episodes:\n" + "\n".join(lines)
