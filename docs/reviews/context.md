# FRIDAY: What Changed and Why

Branch `fix/critical-bugs`, December 2026. This file records every change made in this round of work and the reasoning behind it, so someone picking the project up can understand the decisions without the chat history.

Commits, oldest first:

| Commit | What it holds |
|---|---|
| `3cbe059` | Design document for the local-first on-device ML |
| `7094477` | The security hardening, unified stress bands, and the whole local-first ML feature |
| `d219408` | Fixes from the first two code reviews |
| `be93046` | Fixes from the third review (clock sync, replay cache, reset safety) |
| *(uncommitted)* | Neural ML + LoRA upgrade (`spec_version=2` 14→16→8→1 MLP + rank-4 LoRA adapters, pure-NumPy hub retraining, `RoBERTa-Burnout-LoRA` INT8 ONNX export & signed Android download, plus Goldfish review hardening fixes) |

---

## 1. Starting point

FRIDAY has three parts:

- **Android app** (Kotlin, Jetpack Compose): watches app switches, notifications, typing speed and screen time, and shows a stress score.
- **Python hub** (FastAPI on a laptop): stores data, runs an agent chain with a local LLM (Ollama), and relays "continue on laptop" handoffs.
- **Chrome extension**: shows a sidebar and a "Focus Shield" on the laptop.

An EGM review of `ISSUES.md` against the code found these problems, among others:

- The Android app had no way to set the shared secret, so it always signed with the public default secret, and the hub accepted that from any machine on the Wi-Fi.
- Three different stress scorers (phone, hub, extension) used different thresholds (`> 75`, `>= 65`, `>= 70`) and could disagree.
- The "confidence" number on the dashboard was invented: `55 + 5 × number of samples`.
- The app only worked well when the hub was reachable, but there is no cloud server: the hub is a laptop that is often off.

The full review is in `FRIDAY_review_combined.md`. The five separate stage reports were deleted later because the combined file holds them as appendices A–E.

---

## 2. Security hardening (commit `7094477`)

| Change | Why |
|---|---|
| **Hub secret field in Android Settings** (min 16 characters, saved and reconnects) | The phone had no way to set the secret, so authentication meant nothing. |
| **Hub refuses LAN clients while the secret is the built-in default** (closes with code 1008, `hub_secret_not_configured`) | The default secret is public in the source code. Accepting it from the network is the same as no authentication. Loopback (same machine) still works for development. |
| **`ENFORCE_HMAC` defaults to `true`** | Signing that can be silently skipped by default does not protect anything. |
| **`src/backend/.env.example` rewritten** with every setting and how to generate a secret | Setup was guesswork; the secret is now documented as required. |
| **"Simulate Workspace Journey" hidden in release builds** | It is a demo tool and should not ship to users. |

---

## 3. Unified stress bands (commit `7094477`)

All three parts now use the same bands, always compared with `>=`:

| Score | Band | What happens |
|---|---|---|
| `>= 75` | Critical | Android alert |
| `>= 65` | Focus Shield | Extension desaturates the page, shows "High Load" |
| `>= 50` | Elevated | |
| `< 50` | Stable | |

**Why:** the same moment could be "stressed" on the phone and "fine" on the laptop. The values live in one shared file (`src/shared/friday_model_spec.json`). Kotlin uses named constants (`StressBands`), and the extension uses `FRIDAY_FOCUS_SHIELD_THRESHOLD`. Tests fail if either drifts from the shared file.

---

## 4. Local-first on-device ML (commits `3cbe059`, `7094477`)

### The goal (the owner's request, condensed)

> "we dont have cloud server so hub wont be available always… make the local system of android stronger… keep the hub optional… most time app is offline it computes offline… when hub is connected the data is uploaded onto hub and the compute happens on hub… make core ML infused inside the offline app… dont break."

### Options considered

- **A. Keep the hand-written rules on the phone and only tidy them.** Cheap, but it never learns and the confidence stays fake.
- **B. A small learning model on the phone plus hub retraining.** *(chosen)*
- **C. A large pre-trained neural model on the phone (e.g. Gemma or Phi-3).** Rejected: no public model takes FRIDAY's inputs, it adds hundreds of MB to GB, and a 2.3 GB Phi-3 had already been removed for that reason.

### What option B does

1. **One shared definition.** `src/shared/friday_model_spec.json` (`spec_version = 2`) holds the 14 inputs, the bands, the training settings, the frozen `14 → 16 → 8 → 1` base MLP weights, and the rank-4 LoRA adapter defaults. Kotlin (`com.friday.node.ml`) and Python (`src/backend/ml`) both read it, verified by `ml_parity_cases.json` and `ml_lora_step_parity.json`.
2. **Two real neural/LoRA paths on Android:**
   - **Behavioral Stress (`StressModel` + `OnlineTrainer`):** A 3-layer MLP with frozen base matrices and trainable rank-4 LoRA adapters `(A1, B1, A2, B2)` + head deltas `(dW3, db3)` updated via on-device backpropagation and synced with the NumPy backprop trainer on the hub (`src/backend/ml/train.py`, keeping `requirements.txt` free of PyTorch).
   - **Notification/Text Burnout (`BurnoutLoraEngine`):** Merges `roberta-base` with the fine-tuned PEFT LoRA adapter (`src/backend/models/roberta-burnout-lora/`), exports a quantized INT8 ONNX model (`ml/export_roberta_lora_onnx.py`), serves it via signed/SHA-256-verified `/api/models/roberta-burnout-lora.*`, and scores sanitized notification telemetry locally inside `FRIDAYForegroundService` using `onnxruntime-android:1.18.0` and `RobertaTokenizer`.
3. **Day-one behaviour matches the old rules.** The starting weights were fitted to the old rule engine (average difference 4.76 points), so nothing jumps for existing users. The "flow state" guardrail stays a rule outside the model, so deep work is never scored as stress.
4. **Real confidence:** `round(100 × data × coverage × (0.5 + 0.5 × certainty))`. "Data" grows with baseline samples up to 30, "coverage" is the share of inputs actually available, and "certainty" is how far the prediction is from 50/50. Below 5 samples the dashboard shows "Learning…".
5. **The user teaches it.** The dashboard asks "Does this feel right?" (😌 Calmer, 👍 About right, 😣 More stressed), at most once per 15 minutes. Each answer takes one small training step on the phone. Weights stay within ±3 of the defaults, so a few odd answers cannot wreck the model.
6. **The hub is optional.** When connected:
   - The phone uploads labelled windows (`ML_SAMPLES_SYNC`, at most 200 per batch). The hub confirms with `ML_SAMPLES_ACK`, and only confirmed samples are marked uploaded, so nothing is lost if the connection drops.
   - After 20 or more labels, with 5 or more new ones, the hub retrains with numpy on the older 80% and holds back the newest 20% (at least 5) for testing. It then sends `MODEL_UPDATE`.
   - The phone accepts the update only if it does at least as well on samples the hub did not train on. A hub update can therefore never make the phone worse.
7. **Storage:** Android database version 4 adds two tables, `ml_samples` and `ml_models`. The upgrade only adds tables; existing data is untouched.
8. **"Reset model"** in Settings returns to the default weights.

### Calls made during implementation

These were decided without asking, each with its risk if wrong:

- No per-task commits, because the files already held unrelated uncommitted security work.
- Rounding is half-up in both languages, to match each other.
- The starting weights were fitted across several hours of the day, because fitting at one hour made the score shift at night.
- The shared spec ships as a Java resource, so plain unit tests can read it.
- The time of the last check-in is kept in memory only. Worst case: one extra prompt after an app restart.
- Hub "new labels" are counted from a stored `data_until_ts`, so held-back test samples don't keep triggering retraining.
- The APK size growth was estimated (about 104 KB uncompressed), not measured.

---

## 5. Review round 1: whole-feature review before the first commit

| Problem found | Fix |
|---|---|
| The phone printed decimals like Java (`5.0E-4`) and the hub like Python (`0.0005`), so signatures failed during some hours of the day. | The phone formats numbers exactly like Python when signing. |
| A hub update containing NaN or infinity was accepted, then crashed the app. | Rejected, and the update handler can no longer crash. |
| The hub kept using a model the phone had rejected or reset. | The hub now prefers the model the phone reports it is running. |
| The first hub update was always rejected (too few held-back samples). | At least 5 samples are always held back. |
| The hub stored malformed numbers sent by the phone. | Strict validation of every sample and reported model. |

---

## 6. Review round 2: standalone review (commit `d219408`)

| Problem found | Fix and reasoning |
|---|---|
| **One valid signed message unlocked the whole connection,** and signed messages never expired, so anyone on the Wi-Fi could replay one. | Every message must be signed and carry `sig_ts`; messages older than 300 s are rejected. Live feedback, which was sent unsigned, is now signed. |
| Hub-to-phone messages were not authenticated. | The hub signs `MODEL_UPDATE`; the phone ignores unsigned or altered updates. |
| "Reset model" didn't forget check-ins, and the hub retrained on them again. | Reset deletes local check-ins and sends `ML_RESET`, so the hub deletes that phone's data. It is retried until acknowledged. |
| "About right" could store the opposite label. | The label is decided from the stored window's own prediction, not the number on screen. |
| Immediate pushes threw away training windows. | They record their sample too. |
| While connected, the dashboard showed the hub's copy of the previous window instead of the live score. | The dashboard always shows the live on-device score (`ScoreSource` removed). |
| Phone-to-phone transfer could copy the secret and behaviour data. | Backup rules exclude settings, the database and files. |
| Recent apps and tabs lists were changed from several threads without a lock. | Added a lock. |
| `CHANGES.md` described an architecture that was never built, and said the secret was not needed. | Marked "Superseded", with the wrong lines corrected. |
| Review documents contained an absolute home-folder path. | Replaced with relative wording. |
| A duplicate root `.env.example` held a generated secret. | Deleted; the hub's real `.env` has its own secret. |

---

## 7. Review round 3 (uncommitted)

| Problem found | Fix and reasoning |
|---|---|
| **If the phone's clock was more than 5 minutes off the laptop's, every message was rejected,** and the phone deleted its offline copies as if they had been delivered. Silent data loss. | The hub's first message (`LAPTOP_STATUS`) already carries its clock time. The phone learns the offset, signs with hub time, and only starts uploading cached data after that message arrives. |
| The 300 s window limited replay but did not stop it. | The hub remembers each signature for the window and rejects repeats. It also rejects timestamps more than 30 s in the future, or a missing or non-numeric `sig_ts`. The phone ignores a replayed model update. |
| The hub confirmed a reset even when it deleted nothing. | It confirms only after a real delete; otherwise it replies `ml_reset_failed` and the phone retries. |
| A reset could be overtaken by an older sync, so the hub stored the deleted samples again. | Syncs run one at a time under a mutex, and the reset goes first. |
| The hub computed and sent a stress score the phone no longer used. | Removed, along with the extra context fields that fed it. This reverses the earlier choice to have the hub compute the score: since the hub only re-scored the phone's previous window with the same model, it added nothing. |
| Non-ASCII text would break hub signatures. | The hub signs raw UTF-8, as the phone does. |
| Overlapping pushes could duplicate or lose a training sample. | The result is read inside the same lock as the window reset. |
| **Found by the new tests:** the phone verified hub messages after printing and re-reading them, which turns `0.0` into `0`. Updates with an exact-zero weight would have been rejected on real phones. | The phone copies the values directly before checking the signature. |

---

## 8. Things that are intentionally not done

- **Cleartext `ws://` on the LAN.** Accepted for a trusted-Wi-Fi demo. Proper fix: TLS, or limiting cleartext to local addresses.
- **Older app builds against the new hub.** They are rejected, because the frames they send are exactly what an attacker could replay. Update the app and hub together.
- **One shared secret for every phone.** Anyone with the secret can upload or reset any device's data. Per-device keys would be needed to change that.
- **LoRA fine-tuning & export scripts** (`src/backend/models/roberta-burnout-lora/`, `src/backend/scripts/train_model.py`): source artifacts used by `ml/export_roberta_lora_onnx.py` to generate `friday_burnout_roberta_lora.onnx`; optional PyTorch/PEFT/ONNX export dependencies live in `src/backend/requirements-ml-export.txt` rather than runtime `requirements.txt`.
- **Hard-coded dashboard numbers still to replace:** Memory match (`60 + samples`), Productivity (`(100 − stress) × 0.9`), Burnout, Fatigue and Social load formulas, and the fixed "Synced 2m ago" text. (The hub's `StressLevel` bands in `config.py` are now aligned to `<50` / `<65` / `<75` / `>=75`.)
- **A pre-trained starting point.** The best option is to fit the starting weights to a public phone-usage dataset such as StudentLife, instead of to the old rules. Not started; the dataset's fields and licence need checking first.

---

## 9. Before installing on a phone

1. In `src/backend/.env`, set `ENFORCE_HMAC=true` and a `FRIDAY_HMAC_SECRET`. Generate one with `python3 -c "import secrets; print(secrets.token_hex(24))"`.
2. Enter the same secret in the app under **Settings › Hub secret**.
3. Run the hub from this branch. An old hub ignores the new messages, and the new hub rejects an old app.
4. Build and install: in `src/android`, run `./gradlew :app:assembleDebug`, then `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

### First things to check on the device (never tested on real hardware)

- [ ] Installing over the old version keeps saved items and buffered events (database v3 → v4).
- [ ] The dashboard moves from "Learning…" to a percentage after about 5 time windows.
- [ ] A check-in shows "Got it — FRIDAY is learning"; a second tap within 15 minutes is refused.
- [ ] With the hub running, its log shows `ML_SAMPLES_ACK` and never "HMAC signature expired" or "replayed".
- [ ] After 25 check-ins the hub logs a `MODEL_UPDATE`, and the phone logs accepted or rejected.
- [ ] "Reset model" restores the defaults, and the hub logs the device's data being deleted.

---

## 10. How to run the tests

```sh
# Hub (48 tests)
cd src && .venv/bin/python -m unittest discover -s backend/test

# Android unit tests + debug APK
cd src/android && ./gradlew --offline :app:testDebugUnitTest :app:assembleDebug

# Extension syntax
node --check src/laptop/*.js
```

Retrain the starting weights and regenerate the parity cases after changing the model inputs:

```sh
cd src/backend && ../.venv/bin/python -m ml.fit_defaults
```

Design and plan documents:

- `docs/superpowers/specs/2026-12-05-local-first-ml-design.md`
- `docs/superpowers/plans/2026-12-05-local-first-ml.md`
