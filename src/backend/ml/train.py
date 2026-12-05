"""Hub retraining: full-batch gradient descent with the same objective as the phone's OnlineTrainer
(cross-entropy + L2 toward the default weights, weights clipped to default ± clip)."""

import math

import numpy as np

ITERATIONS = 500
LR = 0.1


def should_retrain(n_labelled: int, n_new_since_last: int, spec) -> bool:
    t = spec["training"]
    return n_labelled >= t["min_labels"] and n_new_since_last >= t["min_new_labels"]


def logloss(samples, weights, bias) -> float:
    if not samples:
        return 0.0
    X = np.array([s["features"] for s in samples], dtype=float)
    y = np.array([s["label"] for s in samples], dtype=float)
    p = np.clip(1 / (1 + np.exp(-np.clip(X @ np.array(weights, dtype=float) + bias, -60, 60))), 1e-7, 1 - 1e-7)
    return float(-np.mean(y * np.log(p) + (1 - y) * np.log(1 - p)))


def train(samples: list[dict], init_w, init_b, spec) -> dict:
    t = spec["training"]
    data = sorted(samples, key=lambda s: s["ts"])
    # At least min_accept_samples, or the phone rejects the update as REJECTED_TOO_FEW.
    n_hold = max(math.ceil(t["holdout_fraction"] * len(data)), t["min_accept_samples"])
    fit, hold = data[: len(data) - n_hold], data[len(data) - n_hold:]
    d = np.array(spec["defaults"]["weights"], dtype=float)
    w, b = np.array(init_w, dtype=float), float(init_b)
    X = np.array([s["features"] for s in fit], dtype=float)
    y = np.array([s["label"] for s in fit], dtype=float)
    for _ in range(ITERATIONS):
        p = 1 / (1 + np.exp(-np.clip(X @ w + b, -60, 60)))
        g = p - y
        w = np.clip(w - LR * (X.T @ g / len(y) + t["l2"] * (w - d)), d - t["clip"], d + t["clip"])
        b -= LR * float(g.mean())
    weights = [float(v) for v in w]
    return {
        "weights": weights,
        "bias": b,
        "holdout_ids": [s["id"] for s in hold],
        "holdout_logloss": logloss(hold, weights, b),
        "trained_until_ts": fit[-1]["ts"],
    }
