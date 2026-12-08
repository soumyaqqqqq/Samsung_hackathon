"""Merge the fine-tuned PEFT RoBERTa-burnout LoRA adapter and export an INT8 ONNX model for Android.

Outputs:
  - src/backend/models/onnx/friday_burnout_roberta_lora.onnx      (quantized INT8 ONNX for Android ORT)
  - src/backend/models/onnx/friday_burnout_roberta_lora.meta.json (sha256, size, test cases)
  - src/android/app/src/main/assets/roberta_tokenizer/{vocab.json,merges.txt}
  - src/shared/roberta_tokenizer_cases.json                       (Kotlin/Python BPE parity fixture)
"""

from __future__ import annotations

import hashlib
import json
import shutil
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from peft import PeftModel
from transformers import AutoModelForSequenceClassification, AutoTokenizer

ROOT = Path(__file__).resolve().parents[3]
LORA_DIR = ROOT / "src" / "backend" / "models" / "roberta-burnout-lora"
ONNX_DIR = ROOT / "src" / "backend" / "models" / "onnx"
ANDROID_TOK_DIR = ROOT / "src" / "android" / "app" / "src" / "main" / "assets" / "roberta_tokenizer"
PARITY_TOK_FILE = ROOT / "src" / "shared" / "roberta_tokenizer_cases.json"

MAX_LENGTH = 128
FP32_ONNX = ONNX_DIR / "friday_burnout_roberta_lora_fp32.onnx"
INT8_ONNX = ONNX_DIR / "friday_burnout_roberta_lora.onnx"
META_FILE = ONNX_DIR / "friday_burnout_roberta_lora.meta.json"


class _RobertaLogitsWrapper(torch.nn.Module):
    def __init__(self, model: torch.nn.Module):
        super().__init__()
        self.model = model

    def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
        return self.model(input_ids=input_ids, attention_mask=attention_mask).logits


def export() -> dict:
    ONNX_DIR.mkdir(parents=True, exist_ok=True)
    ANDROID_TOK_DIR.mkdir(parents=True, exist_ok=True)

    tokenizer = AutoTokenizer.from_pretrained(str(LORA_DIR), local_files_only=True)
    base = AutoModelForSequenceClassification.from_pretrained(
        "roberta-base",
        num_labels=1,
        local_files_only=True,
        ignore_mismatched_sizes=True,
    )
    peft_model = PeftModel.from_pretrained(base, str(LORA_DIR), is_trainable=False)
    merged = peft_model.merge_and_unload()
    merged.eval()

    sample_text = "[APP] Slack [HOUR] 09 [SESSION_MIN] 45 [NOTIF] 12 [WPM] 78 [ERRORS] 6 [TEXT] Need this report ASAP!"
    enc = tokenizer(
        sample_text,
        padding="max_length",
        truncation=True,
        max_length=MAX_LENGTH,
        return_tensors="pt",
    )

    wrapper = _RobertaLogitsWrapper(merged)
    with torch.no_grad():
        torch_out = float(wrapper(enc["input_ids"], enc["attention_mask"]).squeeze().item())

    torch.onnx.export(
        wrapper,
        (enc["input_ids"], enc["attention_mask"]),
        str(FP32_ONNX),
        input_names=["input_ids", "attention_mask"],
        output_names=["logits"],
        dynamic_axes={
            "input_ids": {0: "batch", 1: "seq"},
            "attention_mask": {0: "batch", 1: "seq"},
            "logits": {0: "batch"},
        },
        opset_version=14,
        do_constant_folding=True,
    )

    quantize_dynamic(
        model_input=str(FP32_ONNX),
        model_output=str(INT8_ONNX.with_suffix(".onnx.tmp")),
        weight_type=QuantType.QInt8,
    )
    FP32_ONNX.unlink(missing_ok=True)
    tmp_onnx = INT8_ONNX.with_suffix(".onnx.tmp")

    # Copy tokenizer vocab + merges into Android assets so tokenization always stays bundled offline.
    for fname in ("vocab.json", "merges.txt"):
        shutil.copy2(LORA_DIR / fname, ANDROID_TOK_DIR / fname)

    # Validate quantized ONNX inference against PyTorch output and build parity cases.
    sess = ort.InferenceSession(str(tmp_onnx), providers=["CPUExecutionProvider"])
    probe_texts = [
        sample_text,
        "[APP] WhatsApp [HOUR] 20 [SESSION_MIN] 15 [NOTIF] 1 [WPM] 42 [ERRORS] 1 [TEXT] Hey, dinner tonight?",
        "[APP] Gmail [HOUR] 23 [SESSION_MIN] 140 [NOTIF] 28 [WPM] 95 [ERRORS] 18 [TEXT] URGENT: Production server is down.",
        "[APP] Code [HOUR] 14 [SESSION_MIN] 35 [NOTIF] 2 [WPM] 60 [ERRORS] 2 [TEXT] Notes from today's sync are in the doc.",
    ]
    tok_cases = []
    int8_scores = []
    for txt in probe_texts:
        e = tokenizer(txt, padding="max_length", truncation=True, max_length=MAX_LENGTH, return_tensors="np")
        logits = sess.run(
            ["logits"],
            {
                "input_ids": e["input_ids"].astype(np.int64),
                "attention_mask": e["attention_mask"].astype(np.int64),
            },
        )[0]
        score = float(np.clip(logits.squeeze(), 0.0, 1.0))
        int8_scores.append(score)
        unpadded = tokenizer(txt, truncation=True, max_length=MAX_LENGTH)
        tok_cases.append({"text": txt, "input_ids": unpadded["input_ids"]})

    delta = abs(float(np.clip(torch_out, 0.0, 1.0)) - int8_scores[0])
    if delta > 0.15:
        raise RuntimeError(f"INT8 quantization drift too large on sample prompt: delta={delta:.4f}")

    PARITY_TOK_FILE.write_text(json.dumps(tok_cases, indent=1) + "\n", encoding="utf-8")

    with tmp_onnx.open("rb") as f:
        sha256 = hashlib.file_digest(f, "sha256").hexdigest()
    meta = {
        "version": "roberta-burnout-lora-int8-v1",
        "sha256": sha256,
        "size_bytes": tmp_onnx.stat().st_size,
        "max_length": MAX_LENGTH,
        "torch_sample_logit": round(torch_out, 5),
        "int8_probe_scores": [round(s, 4) for s in int8_scores],
    }
    tmp_meta = META_FILE.with_suffix(".json.tmp")
    tmp_meta.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    tmp_onnx.replace(INT8_ONNX)
    tmp_meta.replace(META_FILE)
    return meta


if __name__ == "__main__":
    print(json.dumps(export(), indent=2))
