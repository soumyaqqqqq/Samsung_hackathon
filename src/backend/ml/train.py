"""Hub retraining via PyTorch backpropagation through the frozen base MLP + trainable LoRA adapters.

Base neural network layers stay frozen (requires_grad=False); only the low-rank adapters
(A1, B1, A2, B2) and output head delta (dW3, db3) are fine-tuned with L2 anchoring toward defaults.
"""

import math

import torch
import torch.nn as nn
import torch.nn.functional as F

from .features import adapter_param_count, predict_p

ITERATIONS = 400
LR = 0.08


class StressMlpLoRAModel(nn.Module):
    """2-hidden-layer tanh MLP with frozen base weights and trainable rank-r LoRA matrices."""

    def __init__(self, spec: dict, init_adapter: list[float], init_bias: float):
        super().__init__()
        mlp = spec["mlp"]
        d_in = int(mlp["input_dim"])
        h1, h2 = int(mlp["hidden_dims"][0]), int(mlp["hidden_dims"][1])
        r = int(mlp["lora_rank"])
        self.scale = float(mlp["lora_alpha"]) / r

        self.register_buffer("base_w1", torch.tensor(mlp["base_w1"], dtype=torch.float64).view(h1, d_in))
        self.register_buffer("base_b1", torch.tensor(mlp["base_b1"], dtype=torch.float64).view(h1))
        self.register_buffer("base_w2", torch.tensor(mlp["base_w2"], dtype=torch.float64).view(h2, h1))
        self.register_buffer("base_b2", torch.tensor(mlp["base_b2"], dtype=torch.float64).view(h2))
        self.register_buffer("base_w3", torch.tensor(mlp["base_w3"], dtype=torch.float64).view(h2))
        self.register_buffer("base_b3", torch.tensor(float(mlp["base_b3"]), dtype=torch.float64))

        n_a1, n_b1 = r * d_in, h1 * r
        n_a2, n_b2 = r * h1, h2 * r
        off = 0
        t = torch.tensor(init_adapter, dtype=torch.float64)
        self.lora_a1 = nn.Parameter(t[off:off + n_a1].view(r, d_in).clone()); off += n_a1
        self.lora_b1 = nn.Parameter(t[off:off + n_b1].view(h1, r).clone()); off += n_b1
        self.lora_a2 = nn.Parameter(t[off:off + n_a2].view(r, h1).clone()); off += n_a2
        self.lora_b2 = nn.Parameter(t[off:off + n_b2].view(h2, r).clone()); off += n_b2
        self.head_dw3 = nn.Parameter(t[off:off + h2].view(h2).clone())
        self.head_db3 = nn.Parameter(torch.tensor(float(init_bias), dtype=torch.float64))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        w1 = self.base_w1 + self.scale * (self.lora_b1 @ self.lora_a1)
        h1 = torch.tanh(F.linear(x, w1, self.base_b1))
        w2 = self.base_w2 + self.scale * (self.lora_b2 @ self.lora_a2)
        h2 = torch.tanh(F.linear(h1, w2, self.base_b2))
        w3 = self.base_w3 + self.head_dw3
        return torch.clamp(h2 @ w3 + (self.base_b3 + self.head_db3), -60.0, 60.0)

    def flat_adapter(self) -> list[float]:
        with torch.no_grad():
            parts = [
                self.lora_a1.reshape(-1),
                self.lora_b1.reshape(-1),
                self.lora_a2.reshape(-1),
                self.lora_b2.reshape(-1),
                self.head_dw3.reshape(-1),
            ]
            return [float(v) for v in torch.cat(parts).tolist()]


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


def lora_sgd_step(adapter: list[float], bias: float, x: list[float], y: int, spec: dict) -> tuple[list[float], float]:
    """Single-sample PyTorch backprop SGD step matching Kotlin OnlineTrainer.step exactly."""
    tr = spec["training"]
    lr = float(tr["lr"])
    l2 = float(tr["l2"])
    clip = float(tr["clip"])
    defaults = torch.tensor(spec["defaults"]["weights"], dtype=torch.float64)

    net = StressMlpLoRAModel(spec, adapter, bias)
    logits = net(torch.tensor(x, dtype=torch.float64).unsqueeze(0)).squeeze(0)
    loss = F.binary_cross_entropy_with_logits(logits, torch.tensor(float(y), dtype=torch.float64))
    loss.backward()

    params = [net.lora_a1, net.lora_b1, net.lora_a2, net.lora_b2, net.head_dw3]
    offset = 0
    with torch.no_grad():
        for p in params:
            n = p.numel()
            d_slice = defaults[offset:offset + n].view_as(p)
            p.copy_(torch.clamp(p - lr * (p.grad + l2 * (p - d_slice)), d_slice - clip, d_slice + clip))
            offset += n
        net.head_db3.copy_(torch.clamp(net.head_db3 - lr * net.head_db3.grad, -clip, clip))
    return net.flat_adapter(), float(net.head_db3.item())


def train(samples: list[dict], init_w, init_b, spec) -> dict:
    t = spec["training"]
    data = sorted(samples, key=lambda s: s["ts"])
    n_hold = max(math.ceil(t["holdout_fraction"] * len(data)), t["min_accept_samples"])
    fit, hold = data[: len(data) - n_hold], data[len(data) - n_hold:]

    n_adapter = adapter_param_count(spec)
    init_list = list(init_w) if len(init_w) == n_adapter else list(spec["defaults"]["weights"])
    defaults = torch.tensor(spec["defaults"]["weights"], dtype=torch.float64)
    clip = float(t["clip"])
    l2 = float(t["l2"])

    net = StressMlpLoRAModel(spec, init_list, float(init_b))
    X = torch.tensor([s["features"] for s in fit], dtype=torch.float64)
    y = torch.tensor([float(s["label"]) for s in fit], dtype=torch.float64)
    params = [net.lora_a1, net.lora_b1, net.lora_a2, net.lora_b2, net.head_dw3]

    for _ in range(ITERATIONS):
        net.zero_grad()
        logits = net(X)
        loss = F.binary_cross_entropy_with_logits(logits, y)
        loss.backward()
        with torch.no_grad():
            offset = 0
            for p in params:
                n = p.numel()
                d_slice = defaults[offset:offset + n].view_as(p)
                p.copy_(torch.clamp(p - LR * (p.grad + l2 * (p - d_slice)), d_slice - clip, d_slice + clip))
                offset += n
            net.head_db3.copy_(torch.clamp(net.head_db3 - LR * net.head_db3.grad, -clip, clip))

    weights = net.flat_adapter()
    bias = float(net.head_db3.item())
    return {
        "weights": weights,
        "bias": bias,
        "holdout_ids": [s["id"] for s in hold],
        "holdout_logloss": logloss(hold, weights, bias, spec),
        "trained_until_ts": fit[-1]["ts"],
    }
