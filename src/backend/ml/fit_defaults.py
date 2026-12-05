"""Fit day-one default weights to the legacy rules, then write the spec defaults and the
Kotlin/Python parity fixture.  Run from src/backend:  python -m ml.fit_defaults"""

import itertools
import json

import numpy as np

from .features import FeatureInput, assess, featurize, flow_fires
from .legacy_rules import legacy_score
from .spec import DEFAULT_SPEC_PATH, load_spec

BASES = {
    "metric_app_switches": (6.0, 3.0, 30),
    "metric_notifications": (3.0, 2.0, 30),
    "metric_typing_cadence": (250.0, 80.0, 30),
}


def grid() -> list[FeatureInput]:
    out = []
    # Several hours: the legacy rules ignore time of day, so hour weights must fit to ~0.
    for sw, n, cad, sec, cat, base, hour in itertools.product(
        (0, 3, 6, 10, 15, 25), (0, 2, 5, 8, 15), (0, 100, 250, 700),
        (300, 3600, 7200), (None, "DEVELOPMENT", "COMMUNICATION"), ({}, BASES), (2, 8, 14, 20),
    ):
        out.append(FeatureInput(sw, n, cad, sec, hour, None, cat, dict(base)))
    return out


def fit(spec, iters=5000, lr=0.5):
    pts = [i for i in grid() if not flow_fires(i, spec)]  # guardrail handles flow points
    X = np.array([featurize(i, spec)[0] for i in pts])
    y = np.array([legacy_score(i, spec) / 100.0 for i in pts])
    w, b = np.zeros(X.shape[1]), 0.0
    for _ in range(iters):
        p = 1 / (1 + np.exp(-(X @ w + b)))
        g = p - y
        w -= lr * X.T @ g / len(y)
        b -= lr * g.mean()
    return [round(float(v), 4) for v in w], round(float(b), 4)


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
    weights, bias = fit(spec)
    spec["defaults"] = {"weights": weights, "bias": bias}
    DEFAULT_SPEC_PATH.write_text(json.dumps(spec, indent=2) + "\n")
    cases = [_case(i, spec) for i in parity_inputs(spec)]
    (DEFAULT_SPEC_PATH.parent / "ml_parity_cases.json").write_text(json.dumps(cases, indent=1) + "\n")
    pts = grid()
    mad = sum(abs(assess(i, spec)["score"] - legacy_score(i, spec)) for i in pts) / len(pts)
    print(f"weights={weights} bias={bias} mean_abs_diff={mad:.2f} cases={len(cases)}")


if __name__ == "__main__":
    main()
