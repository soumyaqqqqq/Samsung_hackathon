"""Reference implementation of the shared stress model. Kotlin mirrors this exactly
(com.friday.node.ml); src/shared/ml_parity_cases.json keeps the two in lockstep."""

import math
from dataclasses import dataclass, field

Z_METRICS = ("metric_app_switches", "metric_notifications", "metric_typing_cadence")


@dataclass
class FeatureInput:
    app_switches: int
    notifications: int
    typing_cadence_ms: int
    screen_on_sec: int
    hour: int
    focused_app: str | None = None
    domain_category: str | None = None
    baselines: dict = field(default_factory=dict)  # metric -> (mean, std, count)


def round_half_up(v: float) -> int:
    # Kotlin Math.round is half-up; Python round() is half-even.
    return math.floor(v + 0.5)


def _clamp(v, lo, hi):
    return max(lo, min(hi, v))


def _is_work(inp: FeatureInput, spec) -> bool:
    flow = spec["flow"]
    if inp.domain_category in flow["work_categories"]:
        return True
    app = (inp.focused_app or "").lower()
    return any(s in app for s in flow["work_app_substrings"])


def _z(value, metric, inp, spec):
    b = inp.baselines.get(metric)
    if not b:
        return 0.0, False
    mean, std, count = b
    if count < spec["baseline_min_samples"] or std <= 1e-4:
        return 0.0, False
    clip = spec["z_clip"]
    return float(_clamp((value - mean) / std, -clip, clip)), True


def featurize(inp: FeatureInput, spec) -> tuple[list[float], list[bool]]:
    cadence = inp.typing_cadence_ms
    zs, ps = _z(inp.app_switches, Z_METRICS[0], inp, spec)
    zn, pn = _z(inp.notifications, Z_METRICS[1], inp, spec)
    zc, pc = _z(cadence, Z_METRICS[2], inp, spec) if cadence > 0 else (0.0, False)
    sec = inp.screen_on_sec
    angle = 2 * math.pi * inp.hour / 24
    cats = spec["categories"]
    values = {
        "z_app_switches": (zs, ps),
        "z_notifications": (zn, pn),
        "z_typing_cadence": (zc, pc),
        "raw_switches": (min(max(inp.app_switches, 0) / 15, 1.0), True),
        "raw_notifs": (min(max(inp.notifications, 0) / 10, 1.0), True),
        "typing_fast": (1.0 if 10 <= cadence <= 180 else 0.0, True),
        "typing_slow": (1.0 if cadence > 600 else 0.0, True),
        "screen_on_norm": (_clamp(sec / 1800, 0.0, 1.0), True),
        "screen_long": (_clamp((sec - 5400) / 3600, 0.0, 1.0), True),
        "hour_sin": (math.sin(angle), True),
        "hour_cos": (math.cos(angle), True),
        "cat_work": (1.0 if _is_work(inp, spec) else 0.0, True),
        "cat_social": (1.0 if inp.domain_category in cats["social"] else 0.0, True),
        "cat_media": (1.0 if inp.domain_category in cats["media"] else 0.0, True),
    }
    pairs = [values[name] for name in spec["features"]]
    return [float(v) for v, _ in pairs], [p for _, p in pairs]


def adapter_param_count(spec) -> int:
    """Number of trainable LoRA + head adapter floats stored in weights."""
    mlp = spec.get("mlp") if spec else None
    if not mlp:
        return len(spec["features"])
    d_in = int(mlp["input_dim"])
    h1, h2 = int(mlp["hidden_dims"][0]), int(mlp["hidden_dims"][1])
    r = int(mlp["lora_rank"])
    return (r * d_in + h1 * r) + (r * h1 + h2 * r) + h2


def _effective_mlp_weights(adapter, spec):
    """Compose frozen base MLP matrices with rank-r LoRA delta W_eff = W_base + (alpha/r) * (B @ A)."""
    mlp = spec["mlp"]
    d_in = int(mlp["input_dim"])
    h1, h2 = int(mlp["hidden_dims"][0]), int(mlp["hidden_dims"][1])
    r = int(mlp["lora_rank"])
    scale = float(mlp["lora_alpha"]) / r

    n_a1 = r * d_in
    n_b1 = h1 * r
    n_a2 = r * h1
    n_b2 = h2 * r
    off = 0
    a1 = adapter[off:off + n_a1]; off += n_a1
    b1 = adapter[off:off + n_b1]; off += n_b1
    a2 = adapter[off:off + n_a2]; off += n_a2
    b2 = adapter[off:off + n_b2]; off += n_b2
    dw3 = adapter[off:off + h2]

    base_w1 = mlp["base_w1"]
    w1 = [
        base_w1[i * d_in + j] + scale * sum(b1[i * r + k] * a1[k * d_in + j] for k in range(r))
        for i in range(h1) for j in range(d_in)
    ]
    base_w2 = mlp["base_w2"]
    w2 = [
        base_w2[i * h1 + j] + scale * sum(b2[i * r + k] * a2[k * h1 + j] for k in range(r))
        for i in range(h2) for j in range(h1)
    ]
    base_w3 = mlp["base_w3"]
    w3 = [base_w3[i] + dw3[i] for i in range(h2)]
    return w1, mlp["base_b1"], w2, mlp["base_b2"], w3, float(mlp["base_b3"]), d_in, h1, h2


def mlp_forward(x, adapter, bias, spec) -> tuple[list[float], list[float], float]:
    """Forward pass through the 2-hidden-layer tanh MLP with LoRA adapters; returns (h1, h2, p)."""
    w1, b1, w2, b2, w3, b3, d_in, h1_dim, h2_dim = _effective_mlp_weights(adapter, spec)
    h1 = [
        math.tanh(b1[i] + sum(w1[i * d_in + j] * x[j] for j in range(d_in)))
        for i in range(h1_dim)
    ]
    h2 = [
        math.tanh(b2[i] + sum(w2[i * h1_dim + j] * h1[j] for j in range(h1_dim)))
        for i in range(h2_dim)
    ]
    z = (b3 + float(bias)) + sum(w3[i] * h2[i] for i in range(h2_dim))
    z = _clamp(z, -60.0, 60.0)
    return h1, h2, 1.0 / (1.0 + math.exp(-z))


def predict_p(x, weights, bias, spec=None) -> float:
    if spec and spec.get("mlp") and len(weights) == adapter_param_count(spec):
        return mlp_forward(x, weights, bias, spec)[2]
    z = bias + sum(w * v for w, v in zip(weights, x))
    z = _clamp(z, -60.0, 60.0)  # keeps exp() finite
    return 1.0 / (1.0 + math.exp(-z))


def band_for(score: int, spec) -> str:
    b = spec["bands"]
    if score >= b["critical"]:
        return "CRITICAL"
    if score >= b["focus_shield"]:
        return "FOCUS_SHIELD"
    if score >= b["elevated"]:
        return "ELEVATED"
    return "STABLE"


def flow_fires(inp: FeatureInput, spec) -> bool:
    return _is_work(inp, spec) and inp.notifications <= spec["flow"]["max_notifications"]


def apply_guardrail(score: int, flow: bool, spec) -> int:
    if not flow:
        return score
    f = spec["flow"]
    return int(min(score * f["multiplier"], f["cap"]))


def status_for(score: int, flow: bool, app_switches: int, spec) -> str:
    if flow and app_switches > spec["flow"]["status_min_switches"]:
        return "FLOW_STATE"
    b = spec["bands"]
    if score >= b["critical"]:
        return "CRITICAL_OVERLOAD"
    if score >= b["elevated"]:
        return "ELEVATED_STRESS"
    return "STABLE"


def confidence(p: float, present: list[bool], min_samples: int, spec) -> tuple[int, bool]:
    c = spec["confidence"]
    d = min(1.0, min_samples / c["full_data_samples"])
    coverage = sum(present) / len(present)
    m = abs(2 * p - 1)
    return round_half_up(100 * d * coverage * (0.5 + 0.5 * m)), min_samples < c["learning_below_samples"]


def min_samples(inp: FeatureInput) -> int:
    return min(int(inp.baselines.get(m, (0, 0, 0))[2]) for m in Z_METRICS)


def score_from_features(x, present, flow, app_switches, n_min, spec, weights=None, bias=None) -> dict:
    """Score a precomputed feature vector (hub path: phone sends its features)."""
    if weights is None:
        weights, bias = spec["defaults"]["weights"], spec["defaults"]["bias"]
    p = predict_p(x, weights, bias, spec)
    score = apply_guardrail(_clamp(round_half_up(100 * p), 0, 100), flow, spec)
    conf, learning = confidence(p, present, n_min, spec)
    return {
        "p": p, "score": score, "band": band_for(score, spec),
        "status": status_for(score, flow, app_switches, spec), "flow": flow,
        "confidence": conf, "learning": learning, "features": x, "present": present,
    }


def assess(inp: FeatureInput, spec, weights=None, bias=None) -> dict:
    x, present = featurize(inp, spec)
    return score_from_features(x, present, flow_fires(inp, spec), inp.app_switches,
                               min_samples(inp), spec, weights, bias)
