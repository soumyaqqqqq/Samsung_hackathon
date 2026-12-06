"""Load the shared FRIDAY model spec (src/shared/friday_model_spec.json)."""

import json
from pathlib import Path

DEFAULT_SPEC_PATH = Path(__file__).resolve().parents[2] / "shared" / "friday_model_spec.json"


def load_spec(path=None) -> dict:
    with open(path or DEFAULT_SPEC_PATH, encoding="utf-8") as f:
        return json.load(f)
