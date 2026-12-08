"""
FRIDAY - crisis.py
Deterministic crisis language check with idiom exclusions.
Runs before any network or LLM call and never sends crisis text to an LLM.
"""

from __future__ import annotations

import re

# Benign idioms containing crisis-adjacent words that should not trigger an alert.
_BENIGN_EXCLUSIONS = re.compile(
    r"\b("
    r"no point in (this|the) meeting|"
    r"this bug is killing me|"
    r"killing (time|it)|"
    r"dead tired|"
    r"dying (to|of laughter|for)"
    r")\b",
    re.IGNORECASE,
)

_CRISIS_PATTERNS = re.compile(
    r"\b("
    r"suicid\w*|"
    r"self[- ]?harm\w*|"
    r"hurt(?:ing)? (?:my)?self|"
    r"kill(?:ing)? myself|"
    r"cut(?:ting)? myself|"
    r"hang(?:ing)? myself|"
    r"overdos\w*|"
    r"(?:want|wanna) to die|"
    r"wish i (?:was|were) dead|"
    r"take my (?:own )?life|"
    r"end(?:ing)? (?:it all|my (?:own )?life)|"
    r"not worth living|"
    r"can'?t go on|"
    r"don'?t want to (?:be here|live)|"
    r"better off without me|"
    r"no point (?:in living|going on|anymore)"
    r")\b",
    re.IGNORECASE,
)

HELPLINE_MESSAGE = (
    "It sounds like you are going through a very difficult time. "
    "Please reach out to someone who can support you right now: "
    "Tele-MANAS 14416 (free, 24/7) or 112 in immediate danger."
)


def detect_crisis(text: str | None) -> bool:
    """Return True when text contains crisis language after filtering benign idioms."""
    if not text or not isinstance(text, str):
        return False
    cleaned = _BENIGN_EXCLUSIONS.sub(" ", text)
    return bool(_CRISIS_PATTERNS.search(cleaned))
