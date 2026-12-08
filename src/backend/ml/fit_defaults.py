"""Train the day-one base MLP neural network in PyTorch, initialize rank-4 LoRA adapters,
and regenerate src/shared/friday_model_spec.json + ml_parity_cases.json.

Run from src/backend:  python -m ml.fit_defaults
"""

import itertools
import json
import math

import numpy as np

from .features import FeatureInput, assess, featurize, flow_fires
from .legacy_rules import legacy_score
from .spec import DEFAULT_SPEC_PATH, load_spec
from .train import lora_sgd_step

BASES = {
    "metric_app_switches": (6.0, 3.0, 30),
    "metric_notifications": (3.0, 2.0, 30),
    "metric_typing_cadence": (250.0, 80.0, 30),
}

INPUT_DIM = 14
HIDDEN_DIMS = [16, 8]
LORA_RANK = 4
LORA_ALPHA = 8.0


def grid() -> list[FeatureInput]:
    out = []
    # Several hours: legacy rules ignore time of day, so base MLP learns hour invariance.
    for sw, n, cad, sec, cat, base, hour in itertools.product(
        (0, 3, 6, 10, 15, 25), (0, 2, 5, 8, 15), (0, 100, 250, 700),
        (300, 3600, 7200), (None, "DEVELOPMENT", "COMMUNICATION"), ({}, BASES), (2, 8, 14, 20),
    ):
        out.append(FeatureInput(sw, n, cad, sec, hour, None, cat, dict(base)))
    return out


def fit_base_mlp(spec) -> tuple[dict, list[float]]:
    import torch
    import torch.nn as nn
    import torch.nn.functional as F

    torch.manual_seed(42)
    pts = [i for i in grid() if not flow_fires(i, spec)]
    X = torch.tensor([featurize(i, spec)[0] for i in pts], dtype=torch.float32)
    y = torch.tensor([legacy_score(i, spec) / 100.0 for i in pts], dtype=torch.float32)

    h1, h2 = HIDDEN_DIMS
    fc1 = nn.Linear(INPUT_DIM, h1)
    fc2 = nn.Linear(h1, h2)
    fc3 = nn.Linear(h2, 1)
    model = nn.Sequential(fc1, nn.Tanh(), fc2, nn.Tanh(), fc3)

    opt = torch.optim.AdamW(model.parameters(), lr=0.02, weight_decay=1e-4)
    for _ in range(1500):
        opt.zero_grad()
        logits = model(X).squeeze(-1)
        loss = F.binary_cross_entropy_with_logits(logits, y)
        loss.backward()
        opt.step()

    def _round_list(t: torch.Tensor) -> list[float]:
        return [round(float(v), 5) for v in t.detach().reshape(-1).tolist()]

    mlp_cfg = {
        "input_dim": INPUT_DIM,
        "hidden_dims": HIDDEN_DIMS,
        "lora_rank": LORA_RANK,
        "lora_alpha": LORA_ALPHA,
        "base_w1": _round_list(fc1.weight),
        "base_b1": _round_list(fc1.bias),
        "base_w2": _round_list(fc2.weight),
        "base_b2": _round_list(fc2.bias),
        "base_w3": _round_list(fc3.weight),
        "base_b3": round(float(fc3.bias.detach().item()), 5),
    }

    # Initialize LoRA A matrices deterministically (Kaiming-scale) and B / dW3 to zero so
    # day-1 ΔW = (alpha/r) * B @ A == 0 preserves the pre-trained base neural network exactly.
    rng = np.random.default_rng(42)
    a1 = [round(float(v), 5) for v in (rng.normal(0.0, 1.0 / math.sqrt(INPUT_DIM), LORA_RANK * INPUT_DIM))]
    b1 = [0.0] * (h1 * LORA_RANK)
    a2 = [round(float(v), 5) for v in (rng.normal(0.0, 1.0 / math.sqrt(h1), LORA_RANK * h1))]
    b2 = [0.0] * (h2 * LORA_RANK)
    dw3 = [0.0] * h2
    return mlp_cfg, a1 + b1 + a2 + b2 + dw3


def parity_inputs(spec) -> list[FeatureInput]:
    g = grid()
    picks = g[:: max(1, len(g) // 30)][:30]
    few = {k: (v[0], v[1], 4) for k, v in BASES.items()}
    five = {k: (v[0], v[1], 5) for k, v in BASES.items()}
    zero_std = {k: (v[0], 0.0, 30) for k, v in BASES.items()}
    picks += [
        FeatureInput(15, 5, 700, 300, 14, None, None, {}),
        FeatureInput(10, 1, 220, 0, 14, "com.github.android", "DEVELOPMENT", {}),
        FeatureInput(4, 2, 0, 600, 9, None, None, dict(BASES)),
        FeatureInput(0, 0, 0, -5, 0, None, None, {}),
        FeatureInput(8, 3, 300, 1200, 22, None, None, zero_std),
        FeatureInput(8, 3, 300, 1200, 22, None, None, few),
        FeatureInput(8, 3, 300, 1200, 22, None, None, five),
        FeatureInput(20, 9, 150, 9000, 3, "com.whatsapp", "COMMUNICATION", dict(BASES)),
        FeatureInput(2, 0, 400, 2000, 18, "com.google.android.youtube", "MEDIA_STREAMING", dict(BASES)),
        FeatureInput(12, 6, 90, 5400, 11, "notion.so", None, dict(BASES)),
    ]
    return picks


def _case(i: FeatureInput, spec) -> dict:
    r = assess(i, spec)
    inp = dict(vars(i))
    inp["baselines"] = {k: list(v) for k, v in i.baselines.items()}
    keys = ("features", "present", "p", "score", "band", "status", "confidence", "learning")
    return {"input": inp, "expected": {k: r[k] for k in keys}}


def main():
    spec = load_spec()
    mlp_cfg, default_adapter = fit_base_mlp(spec)
    spec["spec_version"] = 2
    spec["training"]["clip"] = 1.5
    spec["mlp"] = mlp_cfg
    spec["defaults"] = {"weights": default_adapter, "bias": 0.0}

    # Include 1 deterministic LoRA SGD parity check inside ml_parity_cases? No, keep parity fixture schema clean
    # and store a 2-step LoRA update check alongside the cases if needed; here verify forward parity across 40 cases.
    DEFAULT_SPEC_PATH.write_text(json.dumps(spec, indent=2) + "\n")
    cases = [_case(i, spec) for i in parity_inputs(spec)]
    (DEFAULT_SPEC_PATH.parent / "ml_parity_cases.json").write_text(json.dumps(cases, indent=1) + "\n")

    # Verify a 2-step backprop update moves both B (step 1) and A (step 2) without changing frozen base weights
    w1, b1 = lora_sgd_step(default_adapter, 0.0, featurize(FeatureInput(18, 8, 120, 3600, 14, None, None, dict(BASES)), spec)[0], 1, spec)
    w2, b2 = lora_sgd_step(w1, b1, featurize(FeatureInput(18, 8, 120, 3600, 14, None, None, dict(BASES)), spec)[0], 1, spec)
    lora_case = {
        "features": featurize(FeatureInput(18, 8, 120, 3600, 14, None, None, dict(BASES)), spec)[0],
        "after_step1_weights": [round(v, 8) for v in w1],
        "after_step1_bias": round(b1, 8),
        "after_step2_weights": [round(v, 8) for v in w2],
        "after_step2_bias": round(b2, 8),
    }
    (DEFAULT_SPEC_PATH.parent / "ml_lora_step_parity.json").write_text(json.dumps(lora_case, indent=1) + "\n")

    pts = grid()
    mad = sum(abs(assess(i, spec)["score"] - legacy_score(i, spec)) for i in pts) / len(pts)
    print(f"spec_version=2 adapter_len={len(default_adapter)} mean_abs_diff={mad:.2f} cases={len(cases)}")


if __name__ == "__main__":
    main()
