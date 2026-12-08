# FRIDAY: Interview Preparation Guide

> Built from the **actual code** on branch `fix/critical-bugs` (Dec 2026), not only the docs.
> Where the docs and the code disagree, this guide says so (see §14). **In an interview, describe what the code does.**

---

## 0. Your pitch

### 30-second version
> "FRIDAY is a privacy-first ambient wellbeing assistant built for Samsung's 'Empathetic Intelligence' problem statement. It runs across three devices: an Android app, a Python FastAPI hub on the user's own laptop, and a Chrome extension. The phone watches *behavioural* signals: app-switching rate, notification load, typing rhythm and screen time. It does not read message content. It scores cognitive load on-device with a small neural network that personalises itself from the user's feedback. The key idea is **empathetic silence**: every possible intervention is scored, and anything under 40/100 is suppressed. The system tries to *reduce* interruptions, not add to them. Everything runs locally, with no cloud."

### 2-minute version (add these points)
1. **Three tiers**: Android (sensing + on-device ML), local hub (multi-agent orchestration + LLM through Ollama + memory), Chrome extension (Focus Shield + cross-device handoff).
2. **On-device ML**: a 14→16→8→1 MLP with a frozen base and **rank-4 LoRA adapters** (224 trainable params). It trains on the phone by SGD from a 3-button check-in. The hub can retrain it in NumPy and send back weights. The phone accepts them **only if they are not worse on held-out labels**.
3. **Personal baselines** with Welford's online algorithm, so stress is measured as a *deviation from you* (z-scores), not against global thresholds.
4. **RoBERTa-base + LoRA burnout model** exported to INT8 ONNX (~125 MB). It runs on the phone through ONNX Runtime. It is downloaded from the hub with HMAC-signed metadata and a SHA-256 check.
5. **Security**: per-frame HMAC-SHA256 over canonical JSON, a replay cache, a timestamp window, Fernet encryption at rest on the hub, AES-256-GCM (AndroidKeyStore) on the phone, DNS-rebinding protection, and a pinned extension origin.
6. **Safety**: deterministic crisis-language detection runs *before* any LLM call and surfaces Tele-MANAS 14416 / 112.

### Team / context
- Samsung hackathon, Problem #5 "Designing Empathetic Intelligence UX for Everyday Life"
- Team "Stack Overflow": Soumya Gupta and Nirvik Goswami, VIT Chennai
- License: Apache 2.0

---

## 1. The problem and the philosophy

- Assistants are **reactive** (they wait to be asked) and **engagement-maximising** (more notifications).
- Stressed users get *more* interruptions, which is exactly backwards.
- FRIDAY is **passive and continuous** and **optimises for fewer, better interventions**. Silence is treated as a correct outcome, not a failure.
- Privacy stance: use **metadata, not content**, keep all inference on hardware the user owns, and require consent for restores and handoffs.

---

## 2. Architecture at a glance

```
┌──────────── Android (com.friday.node, Kotlin + Compose) ─────────────┐
│ NotificationListener ─┐                                              │
│ AccessibilityService ─┼─► ForegroundService (30/60/120 s window)      │
│ HealthConnect ────────┘        │                                     │
│                                ├─► ContextObjectBuilder ─► CryptoUtils (HMAC) ─► WebSocketManager
│                                ├─► LocalFallbackEngine → StressModel (MLP+LoRA)  │
│                                ├─► BurnoutLoraEngine (RoBERTa INT8 ONNX)         │
│                                └─► CrisisDetector                                │
│ RoomDatabase (plain SQLiteOpenHelper v5): events queue, baselines, ml_samples, ml_models
│ DiscoveryManager (mDNS _friday-hub._tcp) ───────────────────────────────────────┘
└──────────────────────────────────────────────────────────────────────┘
                 ║ ws://hub:8000/ws/android  (signed frames)
                 ║ ws://hub:8000/ws/voice    (signed headers)
┌──────────── Local Hub (FastAPI, 0.0.0.0:8000, Python) ───────────────┐
│ Auth gate (loopback/Host/Origin/HMAC) → main.py                      │
│ Orchestrator → Emotion/Memory/Task/Context/Wellbeing/Burnout/Notif/Decision agents
│ ml/ (features, NumPy LoRA retrain, store)   crisis.py                │
│ SQLiteStore (Fernet, WAL)  ChromaStore (vector memory)  zeroconf      │
│ Ollama (llama3.1:8b / phi3:mini)   whisper.cpp + ffmpeg (voice)       │
└──────────────────────────────────────────────────────────────────────┘
                 ║ ws://localhost:8000/ws/laptop (Origin pinned)
┌──────────── Chrome MV3 extension (src/laptop) ───────────────────────┐
│ background.js (service worker, alarms keepalive, WS)                 │
│ content.js (closed Shadow DOM sidebar, Focus Shield, handoff cards)  │
└──────────────────────────────────────────────────────────────────────┘
```

**Shared contract:** `src/shared/friday_model_spec.json` is the **single source of truth**: feature order, bands, MLP base weights, LoRA defaults and training hyperparameters. Gradle bundles it as an Android asset and Python loads it from disk. Parity tests make sure Kotlin and Python compute identical numbers.

### Repo map
| Path | What |
|---|---|
| `src/android/` | Android app (Kotlin, Jetpack Compose, minSdk 26, targetSdk 36, OkHttp 4.12, onnxruntime-android 1.18) |
| `src/backend/main.py` | ~2,000-line FastAPI app: all HTTP and WS routes |
| `src/backend/validation/orchestrator.py` | Routing, agent chain, scoring, silence |
| `src/backend/agents/`, `detection/`, `injection/` | The agents |
| `src/backend/ml/` | features, train (NumPy backprop), store, fit_defaults, ONNX export |
| `src/backend/crisis.py` | Crisis regex |
| `src/backend/database/` | `sqlite_store.py` (Fernet), `chroma_store.py` |
| `src/laptop/` | Chrome extension |
| `src/shared/` | Model spec + parity fixtures |
| `.github/workflows/ci.yml` | 3 jobs: backend unittest, `node --check` on the extension, Android unit tests |

---

## 3. One scoring window, end to end (be able to narrate this)

1. **Sensing (phone).**
   - `FRIDAYNotificationListener` counts notifications.
     - It suppresses banking, authenticator and medical apps (`[Private Notification]`).
     - It redacts OTPs and PII with regex: `[REDACTED_SECURITY_CODE]`, `[REDACTED_SENSITIVE_DATA]`.
   - `FRIDAYAccessibilityService` measures app switches and inter-keystroke delay (typing cadence).
     - It reads the browser URL bar and YouTube title **by specific View ID only**.
     - It skips password fields, incognito tabs and sensitive apps.
2. **Window** = the push interval, set by `BatteryOptimizer` mode:
   | Mode | When | Push interval |
   |---|---|---|
   | ACTIVE | charging or battery >60% | 30 s |
   | AWARE | battery 20–60% | 60 s |
   | GHOST | battery <20% (heavy sensors off) | 120 s |

   With the screen off, the interval is at least 180 s.
3. **Close the window.** `ContextObjectBuilder.buildAndReset()` does three things:
   - It updates the **Welford baselines** (mean and M2 per metric, persisted in SQLite on a single-threaded DB dispatcher so updates stay ordered).
   - It writes one `ml_samples` row.
   - It builds the `ContextObject` with `metadata`, `user_state` (stress_score, burnout_score) and `sensor_data`.
4. **On-device score.** `StressModel.assess()`:
   - extracts 14 features
   - runs the MLP+LoRA forward pass to get p
   - computes `score = round(100p)`
   - applies the flow guardrail
   - assigns a band
   - computes confidence
5. **Sign and send.**
   - `CryptoUtils.signPayload` adds `sig_ts` (corrected to the hub's clock) and `sig_nonce` (UUID).
   - It serialises **canonical JSON** (sorted keys, compact, Python-compatible float repr) and adds `hmac_signature`.
   - If the hub is offline, the frame is AES-GCM-encrypted into the Room `events` table and flushed on reconnect.
6. **Hub verifies** the HMAC (constant-time compare), the timestamp window (≤300 s old, ≤30 s in the future) and the replay cache.
7. **Orchestrator routes** by priority (see §6). It runs the agent chain, scores each candidate response, and **silences** the result if the best score is below 40.
8. **Output.**
   - A `FRIDAY_CARD` goes to the phone.
   - `SHOW_CONTINUITY` and `INTERRUPTION_SHIELD` go to the extension, which desaturates the page at stress ≥65.
   - A memory episode is stored in ChromaDB in a background task.

---

## 4. On-device stress model (the most technical part, so know it cold)

### 4.1 The 14 features (in spec order)
| # | Feature | Computation |
|---|---|---|
| 1–3 | `z_app_switches`, `z_notifications`, `z_typing_cadence` | Welford z-score vs personal baseline, clipped to ±4. Set to 0 and marked *missing* if <5 samples or std ≈ 0 |
| 4 | `raw_switches` | min(switches/15, 1). Gives a signal before any baseline exists |
| 5 | `raw_notifs` | min(notifs/10, 1) |
| 6 | `typing_fast` | 1 if cadence is 10–180 ms |
| 7 | `typing_slow` | 1 if cadence is >600 ms (fatigue) |
| 8 | `screen_on_norm` | min(sec/1800, 1) |
| 9 | `screen_long` | clamp((sec−5400)/3600, 0, 1) |
| 10–11 | `hour_sin`, `hour_cos` | Cyclic encoding of the hour, so 23:00 and 00:00 are close |
| 12–14 | `cat_work`, `cat_social`, `cat_media` | One-hot app/domain category |

### 4.2 Welford's algorithm (O(1) memory, numerically stable)
```
δ = x − μ_old ;  μ_new = μ_old + δ/n ;  M2 += δ·(x − μ_new) ;  σ = sqrt(M2/(n−1))
z = (x − μ)/σ
```
**Why:** you can't store all history on a phone. Naive Σx² variance suffers catastrophic cancellation, and Welford doesn't. Per-user baselines remove false alarms for people who naturally type fast or switch apps a lot.

### 4.3 Model: frozen base MLP + LoRA
- Architecture: **14 → 16 → 8 → 1**, tanh hidden layers, sigmoid output.
- The **base weights are frozen**. They were trained once by `ml/fit_defaults.py` to imitate the old hand-written rules (`legacy_rules.py`), so day-one behaviour matches the previous app. A test checks that the fitted model stays close to the legacy rules.
- **Trainable params (the "adapter"), 224 values:**
  | Part | Shape | Params |
  |---|---|---|
  | A1 | 4×14 | 56 |
  | B1 | 16×4 | 64 |
  | A2 | 4×16 | 64 |
  | B2 | 8×4 | 32 |
  | dW3 (output-head delta) | 8 | 8 |
  | **Total** | | **224**, plus one bias |
- Effective weights: `W1_eff = W1 + (α/r)·B1·A1`, where r = 4, α = 8, so the scale is 2. W2 works the same way.
- **Why LoRA on a tiny MLP?** It keeps personalisation low-dimensional (224 params instead of 385), and the frozen base keeps the "population prior". The L2 anchor toward the defaults keeps it from forgetting.
- B is initialised to **0**, so the adapter starts as a no-op. That is the standard LoRA trick.

### 4.4 Post-processing
- **Flow guardrail** (outside the model): it fires on a work category (DEVELOPMENT / PRODUCTIVITY / RESEARCH, or app names like github, code, notion) together with ≤5 notifications. Then `score = min(score × 0.45, 40)`, and if switches are >3 the status is `FLOW_STATE`. Rapid switching while coding is *flow*, not stress.
- **Bands:** ≥50 ELEVATED, ≥65 FOCUS_SHIELD, ≥75 CRITICAL. They are shared by Kotlin `StressBands`, Python and `content.js`, and a test asserts they are equal.
- **Confidence:** `round(100 · D · C · (0.5 + 0.5·|2p−1|))`
  - D = data sufficiency = min(1, minBaselineSamples/30)
  - C = fraction of features present
  - The last term is model certainty (p near 0.5 gives low certainty)
  - The UI shows "Learning…" while there are fewer than 5 samples
  - This replaced a fake `55 + 5×count` formula

### 4.5 Learning loop
- **Labels:** a "Does this feel right?" check-in with three buttons:
  | Button | Label |
  |---|---|
  | Calmer | 0 |
  | More stressed | 1 |
  | About right | 1 if p ≥ 0.5, else 0 |

  At most one label per 15 min, so a user can't flood the model. Card feedback is *not* a stress label.
- **On-device SGD** (`OnlineTrainer.step`) uses exact hand-written backprop through both LoRA layers:
  `w ← clip(w − lr·(∇ + λ(w − w_default)), w_default ± 1.5)`, with lr = 0.05 and λ = 0.01.
- **Hub retraining** (`ml/train.py`):
  - The same math in NumPy, full batch, 500 iterations, warm-started from the phone's current model.
  - Trigger: ≥20 labels with ≥5 new since the last run.
  - **Time-ordered holdout**: the last 20%, with a minimum of 5 samples.
- **Safe acceptance on the phone** (`ModelStore.considerHubUpdate`):
  - Reject if the spec version or size mismatches, or any value is NaN/Inf.
  - Reject replays: the version equals the active or the previous model.
  - Evaluate on the hub's holdout IDs plus any labels newer than `trained_until_ts`. These are samples the hub did *not* train on.
  - Need ≥5 evaluation samples.
  - Accept only if the candidate's log-loss is ≤ the current model's log-loss.
- **MODEL_UPDATE is HMAC-signed by the hub**, so a LAN attacker can't inject weights.
- **Reset model** clears local models and samples and sends `ML_RESET`. The hub deletes that device's data under a per-device lock and only then sends `ML_RESET_ACK`. The phone retries until it gets the ACK.
- **Parity:** `src/shared/ml_parity_cases.json` and `ml_lora_step_parity.json` are asserted by both the Kotlin `ParityTest` and Python `test_ml.py`. Kotlin and Python cannot drift.

> **Design decision worth stating:** the hub does **not** send its own stress score back (`test_no_hub_stress_assessment`). One model, one number. The dashboard never flickers between hub and phone values.

---

## 5. RoBERTa burnout model

| Item | Value |
|---|---|
| Base | `roberta-base`, PEFT LoRA r=8, α=16, dropout 0.1, on `query`/`value`, task SEQ_CLS, **regression** (num_labels=1) |
| Input | Serialised telemetry prompt: `[APP] Slack [HOUR] 09 [SESSION_MIN] 45 [NOTIF] 12 [WPM] 78 [ERRORS] 0 [TEXT] <notification text>`, max 128 tokens |
| Output | Burnout score in [0, 1], shown as a percentage |
| Export | `ml/export_roberta_lora_onnx.py`, LoRA merged and INT8 dynamic quantisation, **~125.5 MB** ONNX |
| Runtime | `BurnoutLoraEngine.kt`: ONNX Runtime Android, 2 intra-op threads, int64 `input_ids` + `attention_mask`, custom byte-level BPE `RobertaTokenizer.kt` (parity-tested against `roberta_tokenizer_cases.json`) |
| Concurrency | `ReentrantReadWriteLock`: inference takes the read lock, session swap/close takes the write lock. A session can't be closed mid-run |
| Delivery | The phone fetches `/api/models/roberta-burnout-lora.meta`, signed by HMAC. It downloads the `.onnx` to a `.part` file, hashes it with SHA-256 while streaming, compares the hash, then renames atomically. It is not bundled, which keeps the APK small |
| When it runs | On a non-suppressed notification, debounced (15 s in ACTIVE, 30 s in AWARE, never in GHOST or with the screen off) |
| Hub use | `BurnoutAgent` blends `0.65 × phone model + 0.35 × hub heuristic` (sustained stress 45%, workload 45%, recovery 10%) |
| Training data | **Synthetic**: `scripts/generate_dataset.py` (~625 templated rows), published on Hugging Face as `Rabbit-bot/burnout-telemetry` / `Rabbit-bot/FRIDAY-roberta-burnout-lora` |

⚠️ **Be honest if asked:** the labels are synthetic, so this model is a pipeline demonstration rather than a validated clinical predictor. Also, it *does* read notification text, but **only on-device**. Only the score leaves the phone, and sensitive apps are excluded before inference.

---

## 6. Hub: orchestrator and agents

### 6.1 Routing (first matching priority wins, `config.ROUTING_RULES`)
| Priority | Condition | Chain |
|---|---|---|
| 0 | `burnout_risk`: stress ≥75 **and** switches ≥20 | wellbeing → burnout → decision |
| 1 | `high_stress`: stress ≥65 or text input present | emotion → memory → wellbeing → decision |
| 2 | `notification_overload` | notif → memory → decision |
| 3 | `task_active` | task → memory → decision |
| 4 | `context_shift` (location changed) | context → memory → decision |
| 5 | default | emotion → decision |

- Agents are **lazy-loaded** via `importlib` from `AGENT_REGISTRY`.
- A failing agent is logged and skipped. It does not crash the chain.
- Offline replays (`is_offline_replay`) are **only recorded, never re-orchestrated**, so reconnecting doesn't produce a burst of stale cards.
- GHOST battery mode on the hub side skips inference entirely.

### 6.2 EmotionAgent (hub-side heuristic)
- Formula: `0.30·switches(ceiling 30) + 0.30·notifs(20) + 0.20·cadence + 0.20·screen(3 h)`.
- Cadence curve:
  | Inter-key delay | Sub-score |
  |---|---|
  | 0 (idle) | 0 |
  | ≤180 ms | 35 |
  | ≤600 ms | 0 |
  | >600 ms | ramps to 100 at 1600 ms |
- **If the phone supplied a `stress_score`, the phone's value wins.** The EmotionAgent result is only a fallback.

### 6.3 DecisionAgent and the Empathetic Silence gate
- The DecisionAgent builds rule-based candidates such as WELLBEING_NOTE, BURNOUT_WARNING, BATCH_NOTIFICATIONS, CONTEXT_ALERT, STRESS_CHECK_IN, MEMORY_PROMPT and GENERIC.
- It can add an **LLM candidate** from Ollama (`phi3:mini`, temperature 0.7, 80 tokens, "under 2 sentences, sound like a thoughtful friend"). This is skipped when a voice command holds the Ollama lock, because voice has priority.
- Each candidate is scored:
```
SCORE = 0.30·E + 0.25·T + 0.20·M + 0.10·Q + 0.15·(100 − Intrusiveness)
```

| Term | Meaning | How it is computed |
|---|---|---|
| E | Emotional relevance | Stress score, clamped to 0–100 |
| T | Timing | `50%·battery + 50%·(1 − screenMinutes/180)` |
| M | Memory alignment | From ChromaDB similarity; 50 if there are no memories |
| Q | Action quality | Per-type base + a stress bonus (≥65) + a memory bonus |
| I | Intrusiveness | Per-type base + stress factor (≤15) + notification factor (≤15) + fatigue factor (≤10) |

- **Best score < 40 → silence.** The result is logged to KPI as `[SILENCED]` and nothing is shown.
- Otherwise a `FRIDAY_CARD` is sent and mirrored to the laptop.

### 6.4 Feedback adaptation (the docs call it "RLHF")
- **helpful**: w_emotion and w_memory each +0.025
- **dismissed**: w_intrusive +0.05 (capped at 0.5)
- **ignored**: w_intrusive +0.025
- Then the weights are renormalised to sum to 1.
- ⚠️ This is **online heuristic weight adjustment from feedback**, not real RLHF (no reward model, no policy gradient). Use that wording if challenged. The weights are also global, held in process memory, and not persisted.

### 6.5 Memory
- ChromaDB stores episode summaries (`[ts] Stress=… Emotion=… Location=… Action: …`) with metadata.
- MemoryAgent queries the top-k results (`MAX_MEMORY_RESULTS=5`) and computes an alignment score.
- Writes are fire-and-forget background tasks tracked in `_bg_tasks`, so they can be cancelled on data deletion.

### 6.6 Voice
- `/ws/voice` or `POST /api/transcribe`, limited to 10 MB with a 60 s timeout.
- Audio goes through ffmpeg into whisper.cpp (`whisper-cli`, C++, so there's no Python GIL) to produce text.
- Then crisis check → Ollama (`llama3.1:8b`) with retrieved memories.
- Audio staging files are deleted after transcription.

### 6.7 Cross-device handoff
- The phone sends `active_page` / `active_media` (the YouTube id plus the playback second).
- When the phone *leaves* that page or video (or disconnects), the hub sends `SHOW_CONTINUITY` to the laptop: "Resume watching X?" with a `&t=123s` URL.
- The user must confirm. **Nothing is restored without consent.**

---

## 7. Security and privacy (expect deep questions here)

| Threat | Mitigation (code) |
|---|---|
| Forged or tampered phone frames | Per-frame **HMAC-SHA256 over canonical JSON**; `hmac.compare_digest` for constant-time comparison |
| Replay | `sig_ts` must be ≤300 s old and ≤30 s in the future. Signature cache in an `OrderedDict` (max 10k, expired entries evicted). A random `sig_nonce` lets two frames in the same second have distinct signatures |
| Phone clock skew | The phone learns `hubClockOffsetMs` from the hub's `LAPTOP_STATUS.timestamp` and only flushes or syncs after that |
| Kotlin vs Python JSON mismatch | Custom `canonicalJson` that copies Python's `json.dumps(sort_keys, separators)` exactly, **including Python float repr** (e.g. `1e-05`, `-0.0`). Tested by `CanonicalJsonFloatTest`. The hub accepts both ASCII and UTF-8 canonical forms |
| Default secret shipped in repo/APK | If `FRIDAY_HMAC_SECRET` is still the default, **all LAN clients are refused** (close code 1008, `hub_secret_not_configured`) and only loopback works. The phone's secret must be ≥16 chars |
| Malicious hub pushing model weights | `MODEL_UPDATE` and the ONNX meta are signed by the hub. The phone verifies them, plus the SHA-256 of the ONNX file |
| DNS rebinding / websites hitting localhost | `_is_local_connection`: loopback IP **and** a Host header of localhost/127.0.0.1 **and** no proxy headers (blocks ngrok and tunnels) |
| Other extensions or websites reading `/ws/laptop` | Origin must match `chrome-extension://<pinned FRIDAY_EXTENSION_ID>` |
| Data at rest (hub) | Fernet (AES-128-CBC + HMAC) with a random key file at `chmod 600`. `MultiFernet` keeps legacy data readable |
| Data at rest (phone) | AES-256-GCM with the key in **AndroidKeyStore**. Read-only PBKDF2 fallback for rows written before the migration, so no data is lost on upgrade |
| Right to erasure | `DELETE /api/my-data`: cancels background tasks, deletes rows, `PRAGMA wal_checkpoint(TRUNCATE)` + `VACUUM` (deleted rows aren't left in WAL or freelist pages), **rotates the encryption key**, wipes Chroma and ML samples |
| XSS in the extension | `escapeHtml` on every remote value, **closed** Shadow DOM, only `http`/`https` URLs are opened, sensitive hosts and query strings are stripped from continuity links |
| Notification privacy | Banking, 2FA and medical apps are fully suppressed. OTP and PII regexes redact text. Body text stays on-device |

**Known accepted gaps** (say these before they are pointed out to you):
- Traffic is **cleartext `ws://`** on the LAN. HMAC gives integrity and authenticity, *not confidentiality*. The fix is TLS/`wss://` or Noise.
- **mDNS discovery trusts any `_friday-hub._tcp` announcer.** A rogue hub can't forge HMAC without the secret, but the phone would still send it signed telemetry. The fix is hub key pinning or QR pairing.
- The **shared symmetric secret** is entered manually. Better: per-device keys through ECDH pairing (the team designed this but it is not merged).
- `_target_laptops` broadcasts to all laptops if the session id doesn't match.

---

## 8. Android engineering points

- **Foreground service** with a coroutine loop. Interval depends on battery mode and screen state, and the loop is restarted on `BATTERY_MODE_CHANGED`.
- **Battery modes** (ACTIVE / AWARE / GHOST) adapt polling, inference cooldowns and notification-layout refresh (25/45/60 s). GHOST turns off accessibility-heavy sensing and the RoBERTa model.
- **Offline-first queue**: events are encrypted in the `events` table and flushed in write order under a `Mutex` on reconnect (once per connection). Corrupt rows are logged and dropped.
- **Reconnect**: exponential backoff `5 s × 2^n`, capped at 120 s, and only while the device is interactive (saves battery).
- **DB**: `RoomDatabase.kt` is actually a hand-written `SQLiteOpenHelper` (version 5) with additive migrations. v3→v4 added `ml_samples` and `ml_models`. On the move to spec v2 (MLP), old linear models are deactivated.
- **Retention**: unlabelled samples are kept 7 days; labelled samples up to 5,000 rows.
- **UI**: Jetpack Compose. Scroll jank was fixed with in-memory caching and Compose optimisation (commits `a1ada29`, `be6bc65`).
- **APK size** stays under 50 MB: the 125 MB ONNX model is downloaded on demand with user consent (commit `9a4c4e2`).
- **Health Connect** (`HealthKitManager`) supplies physiological signals where available.
- **CrisisDetector.kt** mirrors `crisis.py`.

---

## 9. Crisis safety

- `crisis.py` / `CrisisDetector.kt` use **deterministic regex** on typed or spoken text and run **before** any network or LLM call. Crisis text is never sent to an LLM.
- Patterns include "suicid*", "self-harm", "kill myself", "want to die", "better off without me", "can't go on", and others.
- **Benign exclusions** are removed first: "this bug is killing me", "dead tired", "dying to", "no point in this meeting".
- The response points to **Tele-MANAS 14416** (India, free, 24/7) and **112** (emergency).
- **Limit:** keyword matching misses indirect phrasing. A fix would be a small on-device classifier *alongside* the regex, never replacing it. The regex is a high-recall safety floor.

---

## 10. Testing and CI

- **Backend**: about 55 `unittest` tests (`test_ml.py` 41, `test_audit_fixes.py` 14). They cover:
  - feature parity
  - training improving log-loss on separable data
  - holdout size
  - idempotent sync
  - signed, replayed, stale and expired frames
  - `ML_RESET`
  - `DELETE /api/my-data` wiping ML data
  - the ONNX endpoints
  - a bounded signature cache
- **Android**: about 45 JVM unit tests, including:
  - `ParityTest`
  - `OnlineTrainerTest`
  - `ModelStoreTest` (accept/reject logic)
  - `RepositoryContractTest`
  - `CanonicalJsonFloatTest`
  - `BandsConsistencyTest`
  - `BurnoutLoraEngineTest`
  - `CheckInMappingTest`
  - `AuditFixesTest`
- **CI** (GitHub Actions) runs on push and PR:
  - Python 3.11 unittest
  - Node 20 `node --check` on the extension JS
  - JDK 17 `./gradlew :app:testDebugUnitTest`
- **Gap:** there is no instrumented or on-device E2E test in CI, and physical-device QA on Android 13/14 is listed as open.
- Torch was removed from the runtime path (commit `b65e488`). The hub needs only NumPy for training and CI stays light.

---

## 11. Numbers cheat-sheet

| Thing | Value |
|---|---|
| Silence threshold | **40** / 100 |
| Score weights | E 0.30 · T 0.25 · M 0.20 · Q 0.10 · P 0.15 |
| Stress bands | 50 Elevated · 65 Focus Shield · 75 Critical |
| Burnout-risk route | stress ≥75 and switches ≥20 |
| Windows | 30 / 60 / 120 s (Active / Aware / Ghost); ≥180 s with the screen off |
| Battery modes | Ghost <20%, Aware 20–60%, Active >60% or charging |
| Features | 14 |
| MLP | 14→16→8→1, tanh, frozen |
| LoRA | rank 4, α 8, scale 2, **224** trainable params + bias |
| SGD | lr 0.05, L2 0.01 toward defaults, clip ±1.5 |
| Retrain trigger | ≥20 labels and ≥5 new |
| Hub training | 500 full-batch iterations, 20% time-ordered holdout (≥5) |
| Accept rule | candidate log-loss ≤ current, on ≥5 unseen samples |
| Label rate limit | 1 per 15 min |
| Flow guardrail | ×0.45, cap 40, ≤5 notifications, work category |
| Confidence | 100·D·C·(0.5+0.5·\|2p−1\|), full data at 30 samples |
| z-clip | ±4; baseline needs ≥5 samples |
| HMAC window | ≤300 s old, ≤30 s future; replay cache 10k |
| Voice limit | 10 MB, 60 s |
| RoBERTa ONNX | roberta-base, LoRA r8/α16, INT8, ~125 MB, max_len 128 |
| LLMs | llama3.1:8b (voice), phi3:mini (cards), via Ollama |
| Hub | FastAPI 0.111, uvicorn, port 8000, mDNS `_friday-hub._tcp` |
| Helplines | Tele-MANAS 14416, emergency 112 |

---

## 12. Why we chose X (design trade-offs)

| Decision | Why | Alternative rejected |
|---|---|---|
| Local hub on the laptop, not the cloud | Privacy; behavioural data never leaves hardware the user owns | Cloud API: simpler, but kills the privacy story |
| Phone is the primary brain; hub optional | The laptop isn't always reachable, and the score must exist offline | Hub-only scoring: no score when away from home |
| Tiny MLP + LoRA instead of a big NN | Microsecond inference, no ML runtime library for it, trainable on-device, stable with few labels | TFLite NN: MBs plus a runtime, and no real labels yet |
| Same model and maths in Kotlin and NumPy | Hub retraining stays compatible with the phone; parity tests guard it | Train in PyTorch and export: drift risk, heavy dependency |
| Accept hub weights only if not worse | A bad update must never make the user's experience worse | Blindly trusting the hub |
| Welford z-scores | Personalised, O(1) memory, numerically stable | Global thresholds: false alarms for power users |
| Deterministic agents + LLM as just one candidate | Predictable, testable, and works with Ollama down | Free-form LLM agent: unpredictable, slow, hard to test |
| Regex crisis check before the LLM | Safety must be deterministic and immediate | LLM-based detection: latency, hallucination, sends sensitive text |
| Silence threshold | The core UX thesis: fewer, higher-value interruptions | Always respond |
| whisper.cpp | Fast local C++ inference, no GIL | Python whisper: slower, heavier |
| HMAC instead of TLS for now | Simple to ship on a LAN demo, gives integrity | TLS needs certificate distribution to the phone (planned) |
| Closed Shadow DOM | Page CSS/JS can't touch or read our sidebar | Injecting into the page DOM |
| ONNX downloaded, not bundled | APK stays <50 MB; the user consents to the download | Bundling a 125 MB asset |

---

## 13. Honest limitations (have an answer ready for each)

1. **No real-user validation yet.** The stress model's defaults imitate heuristic rules, and the RoBERTa model was trained on synthetic data.
   - *Plan:* a user study correlating the score with self-reports (Spearman), using the check-in labels as ground truth.
2. **Cleartext LAN transport and trust-on-first-use mDNS.**
   - *Plan:* `wss://` with a pinned hub key, and QR/ECDH pairing.
3. **Crisis detection is keyword-based.**
   - *Plan:* add a small classifier, keeping the regex as the floor.
4. **The "RLHF" weight adjustment is a global heuristic** and isn't persisted.
   - *Plan:* per-user weights stored in SQLite, or a contextual bandit.
5. **`main.py` is ~2,000 lines.**
   - *Plan:* split into route modules.
6. **Physical-device QA is incomplete.** Only JVM unit tests run in CI.
7. **Accessibility service** is policy-sensitive on the Play Store. It needs a strong disclosure, and it is mitigated by ViewID-only reads.
8. **Typing cadence comes from accessibility events**, which is a proxy rather than true keystroke timing.

---

## 14. ⚠️ Docs vs code: don't get caught by these

The docs (README, `NOVALITY.md`, `TECHNICAL_DOCUMENTATION.md`, `CHANGES.md`) were written at different stages. **The code is the truth.**

| Doc claim | Reality in code |
|---|---|
| "RoBERTa-**Small**" (NOVALITY) | **roberta-base** |
| "Phi-3 Mini INT4 runs **on Android** as fallback" (NOVALITY) | Removed. The Android fallback is the MLP/Welford engine; `LocalFallbackEngine.kt` says the Phi-3 stub was legacy. Phi-3 runs only on the **hub** via Ollama |
| "Gemma 3 1B on device, QR/PIN pairing, study.py" (CHANGES.md) | **Not merged**; the file itself is marked superseded |
| "Stress = 0.20·switches + 0.20·notifs + 0.20·typo …" (TECH DOC) | Hub EmotionAgent is 30/30/20/20 with **no typo rate**; the phone uses the learned MLP |
| "Logistic regression" (design spec) | Upgraded to **MLP + LoRA** (spec_version 2) |
| "Clip default ± 3" (design spec) | The spec file uses **±1.5** |
| "Hub sends STRESS_ASSESSMENT" (design spec) | **Dropped** on purpose (single source of truth) |
| "No internet permission required" (NOVALITY) | The app uses the network: LAN WebSocket and the model download |
| "Zero content exposure" | Notification **text** is read **on-device** by RoBERTa; only the score leaves. Say "no content leaves the device" |
| "Tailscale/ZeroTier fallback", "all-MiniLM-L6-v2" | Not wired in code (Chroma uses its default embedder) |
| "Weights adjusted via RLHF, renormalised every 10 interactions" | Adjusted on **every** feedback event, heuristically |

If an interviewer quotes a doc: *"That was an earlier design. In the current code we moved to X because Y."* That answer shows how the project evolved, which is a plus.

---

## 15. Likely interview questions, with answer pointers

### A. Overview / product
1. **Walk me through the project.** → §0 pitch, then §3 end-to-end flow.
2. **What is "empathetic" about it?** → It decides *when not to speak*: the silence gate, flow-state detection, Focus Shield, crisis-first handling, consent for restores.
3. **What was your personal contribution?** → *Prepare this yourself.* Git history shows Android logic, the local-first ML design, the security hardening (HMAC, replay), the battery and UI performance work, and the RoBERTa ONNX pipeline.
4. **How do you measure success?** → Fewer interruptions at high stress, a silenced-vs-shown ratio (KPI logs with `[SILENCED]`), the helpful / dismissed rate, correlation of the score with check-in labels, and handoff completion.
5. **Who is the user, and why would they trust it?** → Local-only, data export and erase endpoints, redaction, a visible confidence value and a "Hub / On-device" source label.

### B. Machine learning
6. **Why LoRA on a 385-param MLP? Isn't that overkill?** → It's about *what* is trainable, not compute: a low-rank, anchored personalisation that can't destroy the base prior. Plus the 224 params and simple gradients match the phone exactly.
7. **Derive the gradient for the output layer.** → For a sigmoid with BCE, ∂L/∂z = p − y. Then ∂L/∂dW3 = (p − y)·h2, and backprop through tanh uses (1 − h²).
8. **How do you prevent catastrophic forgetting or overfitting with few labels?** → An L2 pull toward the defaults, per-weight clipping at ±1.5, a 15-min label rate limit, holdout-gated acceptance, and a reset button.
9. **Why a time-ordered holdout and not a random split?** → The data is temporal. A random split leaks future patterns into training, and the time order mimics deployment.
10. **Why log-loss to accept models, not accuracy?** → Log-loss is proper and sensitive to calibration, and accuracy is coarse with about 5 samples. The score is a probability shown to the user, so calibration matters.
11. **Cold start?** → Defaults fitted to legacy rules, raw-count features that work without a baseline, z-features marked missing, and confidence shows "Learning…".
12. **How do you keep Kotlin and Python identical?** → One shared JSON spec plus golden parity fixtures tested on both sides in CI, and identical round-half-up and clip logic.
13. **Explain Welford.** → §4.2. The follow-up is usually about why it's numerically stable.
14. **Why cyclic hour encoding?** → So 23h and 0h are neighbours; a linear hour feature would put them far apart.
15. **How was RoBERTa trained, and on what data?** → PEFT LoRA r=8 on query/value, regression, synthetic telemetry prompts. Be upfront that the data is synthetic.
16. **Why INT8 quantisation? What do you lose?** → About 4× smaller and faster on CPU, with a small accuracy loss. The meta file stores the torch logit vs the INT8 probe scores so the loss can be checked.
17. **How would you validate the stress score properly?** → A user study comparing against self-reports, physiological ground truth (HRV from Galaxy Watch), and an ablation of each feature.
18. **Label bias: the "About right" button confirms the model's own call.** → That's a known self-confirmation risk. It is mitigated because the label uses the *sample's* p and only acts as a weak confirmation; "Calmer" and "More stressed" give the corrective signal.

### C. Android
19. **How do you keep battery drain low?** → Battery modes, adaptive intervals, screen-off throttling, debounced ONNX inference, reconnect only while interactive, 300 ms batched accessibility events, and ONNX limited to 2 threads.
20. **How does the app keep working offline?** → On-device scoring, an encrypted event queue, ordered flush under a mutex after the clock sync, and replayed frames are only recorded on the hub.
21. **Why AccessibilityService? Isn't it a privacy risk?** → ViewID-only lookups (URL bar, YouTube title), skipping password, incognito and sensitive apps. Domain only, with query strings stripped.
22. **How did you handle thread safety around the ONNX session?** → A read-write lock: runs share the read lock, and swap/close needs the write lock. An `AtomicBoolean` prevents double downloads.
23. **How do DB migrations work without losing data?** → Additive `onUpgrade` steps (v3→v4→v5), the old encryption key kept for reading, and a guard against unreadable rows.
24. **Why OkHttp WebSocket, and how does reconnect work?** → Exponential backoff capped at 120 s, and the cache is flushed once per connection.

### D. Backend / system design
25. **Why FastAPI?** → Native async WebSockets, Pydantic validation, and it's easy to run on a laptop.
26. **How do you avoid blocking the event loop?** → DB and ML work go through `asyncio.to_thread`; memory writes are background tasks; there is an Ollama lock.
27. **How does the orchestrator choose agents?** → §6.1 priority routing, with lazy loading and fault isolation.
28. **Walk through the decision score with numbers.** Example with made-up Q and I values:
    - Inputs: stress 70, battery 80%, screen 60 min, M 50, Q 70, I 40.
    - T = 0.5·80 + 0.5·(1 − 60/180)·100 ≈ 73.3.
    - Score = 21 + 18.3 + 10 + 7 + 9 = **65.3**, which is above 40, so the card is shown.
    - Drop stress to 10 and raise I to 80: 3 + 18.3 + 10 + 7 + 3 = 41.3, which only just passes. That shows how much intrusiveness matters.
29. **How would you scale this to many users?** → It's intentionally single-user and local. For multi-device: per-device keys, a per-device ML lock (already present), and persisting the weights per user.
30. **What happens if Ollama is down?** → The LLM candidate times out or fails, and the rule-based candidates are still scored and returned.
31. **Concurrency on ML retraining?** → A per-device `threading.Lock`; sync is idempotent by sample id; reset deletes under the same lock so a concurrent retrain can't bring rows back.
32. **How does mDNS discovery work?** → zeroconf advertises `_friday-hub._tcp`, and Android NSD resolves it to the IP and port, then `ws://ip:port/ws/android`.

### E. Security
33. **Why HMAC, and what does it not give you?** → Integrity and authenticity with a shared secret. It does not give confidentiality (cleartext ws).
34. **How do you prevent replay?** → §7: a timestamp window, a nonce inside the signed body, and a seen-signature cache. The cache only needs to cover the time window, which is why it's bounded.
35. **Why canonical JSON? What went wrong without it?** → Both sides must hash identical bytes. `org.json` and Python differ in key order, escaped `/` and float formatting (Kotlin prints `1.0E-5`, Python prints `1e-05`), so we wrote a Python-compatible serialiser.
36. **What's DNS rebinding, and how did you stop it?** → A malicious site makes its domain resolve to 127.0.0.1 and then calls the local API. We check that the Host header is literally localhost/127.0.0.1 and reject proxy headers.
37. **Why use `compare_digest`?** → Constant-time comparison avoids timing side channels.
38. **How is "delete my data" actually complete?** → §7: cancel tasks, WAL truncate, VACUUM, key rotation, Chroma and ML wipe.
39. **Attack: a rogue hub on the same Wi-Fi?** → It can't forge signed MODEL_UPDATEs or the ONNX meta without the secret, but it could receive telemetry. Admit it, then give the pinning/pairing fix.
40. **Why the default-secret refusal?** → The default ships in the repo and the APK, so signatures made with it prove nothing. Fail closed for LAN clients.

### F. Chrome extension
41. **Why a closed Shadow DOM?** → Style isolation, and the host page's scripts can't read our nodes.
42. **MV3 service workers die after ~30 s idle. How do you keep the WS alive?** → A `chrome.alarms` keepalive every 0.5 min plus a reconnect timer.
43. **How is Focus Shield triggered?** → An `INTERRUPTION_SHIELD` message with stress ≥65 desaturates the host page. The threshold constant is tested against the spec.

### G. Behavioural / reflection
44. **Hardest bug?** Good candidates:
    - **Canonical JSON float mismatch** that broke HMAC verification between Kotlin and Python.
    - **Data loss on the AndroidKeyStore migration.** Old PBKDF2-encrypted rows decrypted to "" and were then deleted, so we added the legacy read fallback.
    - **Clock skew** making signatures look "expired", fixed with a hub-clock offset.
    - **The ONNX session closed while an inference was running**, fixed with the RW lock.
45. **What would you do differently?** → Keep the docs in sync with the code (three conflicting versions existed), build the pairing/TLS design earlier, collect real labels early, and split `main.py`.
46. **How did you work as a team of two?** → Split by tier (prepare specifics), PRs, a review audit (`docs/reviews/ISSUES.md` with blockers B1–B13 tracked and fixed).
47. **If you had 3 more months?** → A Galaxy Watch HRV/sleep integration, a user study, TLS plus pairing, a per-user decision policy (bandit), and Samsung Health APIs.

### H. Curveballs
- *"Isn't monitoring typing and app usage itself stressful or creepy?"* → Opt-in onboarding with per-permission explanations, metadata only, local only, a visible Ghost mode, and erase-everything endpoints.
- *"Medical or legal liability?"* → FRIDAY is a wellbeing nudge, not a diagnosis. Crisis handling escalates to professionals rather than counselling.
- *"Why not just use Android Digital Wellbeing?"* → That gives static usage stats. FRIDAY gives a personalised real-time load estimate, decides whether to intervene, and adds cross-device continuity.
- *"How do you know 40 is the right threshold?"* → Honestly: it's a heuristic and configurable (`SCORE_THRESHOLD`). It would be tuned from dismissed/helpful rates in a study.

---

## 16. Last-minute checklist
- [ ] Can I draw the 3-tier diagram from memory?
- [ ] Can I recite the silence formula and threshold (0.30/0.25/0.20/0.10/0.15, 40)?
- [ ] Can I explain Welford and z-scores?
- [ ] Can I explain MLP+LoRA, the 224 params and the acceptance rule?
- [ ] Can I explain HMAC + canonical JSON + replay protection?
- [ ] Do I know the bands (50/65/75) and the battery modes?
- [ ] Have I prepared *my personal contributions* and one bug story?
- [ ] Can I name the limitations before the interviewer does?
- [ ] Do I avoid the outdated doc claims (§14)?
- [ ] Have the demo video ready: https://www.youtube.com/watch?v=_jL1IqCfOOw
