"""Hub retraining via pure-NumPy backpropagation through the frozen base MLP + trainable LoRA adapters.

Base neural network layers stay frozen; only the low-rank adapters (A1, B1, A2, B2) and output head
delta (dW3, db3) are fine-tuned with L2 anchoring toward defaults, matching Kotlin OnlineTrainer.kt.
Using NumPy keeps hub runtime lean (no PyTorch requirement at FastAPI startup) and avoids
logit-clamping zero-gradient artifacts.
"""

import math

import numpy as np

from .features import adapter_param_count, predict_p

ITERATIONS = 500


def should_retrain(n_labelled: int, n_new_since_last: int, spec) -> bool:
    t = spec["training"]
    return n_labelled >= t["min_labels"] and n_new_since_last >= t["min_new_labels"]


def logloss(samples, weights, bias, spec=None) -> float:
    if not samples:
        return 0.0
    total = 0.0
    for s in samples:
        p = min(max(predict_p(s["features"], weights, bias, spec), 1e-7), 1.0 - 1e-7)
        y = float(s["label"])
        total += -(y * math.log(p) + (1.0 - y) * math.log(1.0 - p))
    return total / len(samples)


def _unpack_adapter(adapter: np.ndarray, d_in: int, h1: int, h2: int, r: int):
    off = 0
    a1 = adapter[off:off + r * d_in].reshape(r, d_in); off += r * d_in
    b1 = adapter[off:off + h1 * r].reshape(h1, r); off += h1 * r
    a2 = adapter[off:off + r * h1].reshape(r, h1); off += r * h1
    b2 = adapter[off:off + h2 * r].reshape(h2, r); off += h2 * r
    dw3 = adapter[off:off + h2]
    return a1, b1, a2, b2, dw3


def _backprop_batch(
    X: np.ndarray,
    y: np.ndarray,
    adapter: np.ndarray,
    bias: float,
    spec: dict,
) -> tuple[np.ndarray, float]:
    """Compute exact mean cross-entropy gradients w.r.t. (adapter, bias) without zeroing past |z|>60."""
    mlp = spec["mlp"]
    d_in = int(mlp["input_dim"])
    h1_dim, h2_dim = int(mlp["hidden_dims"][0]), int(mlp["hidden_dims"][1])
    r = int(mlp["lora_rank"])
    scale = float(mlp["lora_alpha"]) / r

    base_w1 = np.asarray(mlp["base_w1"], dtype=np.float64).reshape(h1_dim, d_in)
    base_b1 = np.asarray(mlp["base_b1"], dtype=np.float64)
    base_w2 = np.asarray(mlp["base_w2"], dtype=np.float64).reshape(h2_dim, h1_dim)
    base_b2 = np.asarray(mlp["base_b2"], dtype=np.float64)
    base_w3 = np.asarray(mlp["base_w3"], dtype=np.float64)
    base_b3 = float(mlp["base_b3"])

    a1, b1, a2, b2, dw3 = _unpack_adapter(adapter, d_in, h1_dim, h2_dim, r)
    n = float(X.shape[0])

    # Forward pass
    w1_eff = base_w1 + scale * (b1 @ a1)
    h1 = np.tanh(X @ w1_eff.T + base_b1)
    w2_eff = base_w2 + scale * (b2 @ a2)
    h2 = np.tanh(h1 @ w2_eff.T + base_b2)
    w3_eff = base_w3 + dw3
    z3 = np.clip(h2 @ w3_eff + (base_b3 + bias), -60.0, 60.0)
    p = 1.0 / (1.0 + np.exp(-z3))

    # Backward pass: exact dL/dz3 = (p - y) / N
    g3 = (p - y) / n
    grad_db3 = float(np.sum(g3))
    grad_dw3 = h2.T @ g3

    delta2 = np.outer(g3, w3_eff) * (1.0 - h2 * h2)
    u2 = h1 @ a2.T
    grad_b2 = scale * (delta2.T @ u2)
    grad_a2 = scale * ((delta2 @ b2).T @ h1)

    delta1 = (delta2 @ w2_eff) * (1.0 - h1 * h1)
    u1 = X @ a1.T
    grad_b1 = scale * (delta1.T @ u1)
    grad_a1 = scale * ((delta1 @ b1).T @ X)

    grad_flat = np.concatenate([
        grad_a1.reshape(-1),
        grad_b1.reshape(-1),
        grad_a2.reshape(-1),
        grad_b2.reshape(-1),
        grad_dw3.reshape(-1),
    ])
    return grad_flat, grad_db3


def lora_sgd_step(adapter: list[float], bias: float, x: list[float], y: int, spec: dict) -> tuple[list[float], float]:
    """Single-sample NumPy backprop step matching Kotlin OnlineTrainer.step identically."""
    tr = spec["training"]
    lr = float(tr["lr"])
    l2 = float(tr["l2"])
    clip = float(tr["clip"])
    defaults = np.asarray(spec["defaults"]["weights"], dtype=np.float64)
    w = np.asarray(adapter, dtype=np.float64)
    grad, gb = _backprop_batch(
        np.asarray(x, dtype=np.float64).reshape(1, -1),
        np.asarray([float(y)], dtype=np.float64),
        w,
        float(bias),
        spec,
    )
    nw = np.clip(w - lr * (grad + l2 * (w - defaults)), defaults - clip, defaults + clip)
    nb = float(np.clip(float(bias) - lr * gb, -clip, clip))
    return [float(v) for v in nw.tolist()], nb


def train(samples: list[dict], init_w, init_b, spec) -> dict:
    t = spec["training"]
    data = sorted(samples, key=lambda s: s["ts"])
    n_hold = max(math.ceil(t["holdout_fraction"] * len(data)), t["min_accept_samples"])
    if len(data) <= n_hold:
        fit = data
        hold = data
    else:
        fit, hold = data[: len(data) - n_hold], data[len(data) - n_hold:]

    n_adapter = adapter_param_count(spec)
    defaults = np.asarray(spec["defaults"]["weights"], dtype=np.float64)
    if len(init_w) == n_adapter:
        w = np.asarray(init_w, dtype=np.float64).copy()
        b = float(init_b)
    else:
        w = defaults.copy()
        b = float(spec["defaults"]["bias"])

    lr = float(t["lr"])
    l2 = float(t["l2"])
    clip = float(t["clip"])
    X = np.asarray([s["features"] for s in fit], dtype=np.float64)
    y = np.asarray([float(s["label"]) for s in fit], dtype=np.float64)

    for _ in range(ITERATIONS):
        grad, gb = _backprop_batch(X, y, w, b, spec)
        w = np.clip(w - lr * (grad + l2 * (w - defaults)), defaults - clip, defaults + clip)
        b = float(np.clip(b - lr * gb, -clip, clip))

    weights = [float(v) for v in w.tolist()]
    return {
        "weights": weights,
        "bias": b,
        "holdout_ids": [s["id"] for s in hold],
        "holdout_logloss": logloss(hold, weights, b, spec),
        "trained_until_ts": fit[-1]["ts"],
    }
