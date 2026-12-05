# FRIDAY local-first ML: design

- **Date:** 2026-12-05
- **Status:** draft (builder check done), awaiting approval
- **Chosen approach:** B. The phone scores offline and learns from feedback; the hub, when reachable, computes, retrains and sends back weights.

## 1. Intent

FRIDAY has no cloud server. The Python hub runs on the user's laptop, so the phone can reach it only some of the time. The Android app therefore has to be the main brain:

- It computes stress, its band and a real confidence value fully offline.
- It improves over time from the user's own feedback.

The hub is optional. When it is reachable:

- The phone uploads what it buffered.
- The hub runs its heavier pipeline (agents plus Ollama) and returns its assessment.
- The hub retrains the phone's model in Python on the user's real history and sends back better weights.

**Hard rule from the user: don't break anything that works today.**

## 2. What exists today

These are the facts this design builds on.

- **Android already scores offline, but only as a backup.**
  - `utils/LocalFallbackEngine.kt` applies fixed rules plus Welford personal-baseline z-scores, kept in Room `personal_baseline`.
  - Callers: `MainActivity.kt:607-620`, the dashboard score, and `ContextObjectBuilder.kt:226`, which writes `user_state.stress_score` into every upload.
- **The on-screen score is always the local one.**
  - The hub computes its own score (`EmotionAgent`, which overwrites inside `Orchestrator`) but never sends it back.
  - `FRIDAY_CARD` carries only the card's `score`, not a stress assessment.
- **Confidence is not real.** It is computed as `55 + 5 × baselineSampleCount` (`MainActivity.kt:623`).
- **Feedback already flows.**
  - `WebSocketManager.kt:327-344` buffers `{"type":"feedback","action_id","user_reaction"}` in Room `events` while offline and flushes it later.
  - The hub applies it in `main.py:1098-1105`.
  - It rates *cards*, not *stress*, so it is not a stress label.
- **The Python ML side today is not usable for this.**
  - `scripts/train_model.py` is a RoBERTa+LoRA regressor, and `scripts/generate_dataset.py` produces synthetic labels.
  - Both are gitignored, unused at runtime, and trained on made-up labels.
- **Stress bands** were unified today to ≥50 Elevated, ≥65 Focus Shield, ≥75 Critical. They are still written as literals in about 12 places.

## 3. Goals, non-goals, anti-goals

**Goals**
1. The phone produces `{score 0–100, band, confidence 0–100, source}` every scoring window with no network access.
2. The phone model learns on-device from explicit user labels.
3. When the hub is connected, all of the following happen:
   - Buffered samples and labels upload automatically.
   - The hub's assessment is shown while it is fresh.
   - The hub retrains the model and pushes new weights.
   - The phone adopts the new weights only if they are not worse on the user's own labels.
4. A single model spec is shared by Kotlin and Python, with a parity test, so the two implementations can never drift.

**Non-goals**
- On-device LLM (Gemma/MediaPipe).
- TFLite/ONNX neural nets. These may come later, once real labels exist.
- Cloud sync.
- QR pairing.
- Splitting `main.py`.
- `MainViewModel` refactor.

**Anti-goals**: it is a failure if any of these happens, even if it otherwise works.
- APK size grows by more than about 100 KB, or a new ML runtime library is added.
- A hub update makes on-device predictions worse on the user's labelled data.
- Buffered events, baselines or saved items are lost on upgrade.
- An existing WebSocket message type, endpoint or UI path stops working with an un-upgraded hub or phone.
- The dashboard number flickers between hub and local values.

## 4. Approaches considered

| Option | Summary | Verdict |
|---|---|---|
| A | Kotlin features plus an on-device linear model updated from feedback; Python mirrors the formula | Sound, but never benefits from the hub |
| **B (chosen)** | A, plus hub-side Python retraining on uploaded history; weights returned as JSON and accepted only if not worse | Offline from day one, improves when the hub is present, safe against bad updates |
| C | Python-trained neural net shipped via TFLite/ONNX | Adds 2–5 MB plus a runtime, and there are no real labels yet. Possible future layer on top of B |

## 5. Design

### 5.1 Shared model spec: one source of truth

A versioned JSON file at `src/shared/friday_model_spec.json` contains:
- `spec_version`
- the ordered list of features and how each is normalised
- band thresholds (50/65/75)
- default weights and bias
- confidence parameters
- learning-rate and clipping bounds

The file is used in two places:
- **Android** bundles it as an asset. Gradle adds `src/shared` as an extra assets directory, so there is no copy to keep in sync.
- **Python** loads it from the same path.

Kotlin band checks and the extension's `content.js` thresholds read from this spec, or from constants generated from it, instead of literals. The extension may keep a constant, provided a test asserts it equals the spec.

### 5.2 Features (computed per scoring window)

**One meaning of "window" (my call).** A window is the service push interval (30, 60 or 120 s, depending on battery mode). Every counter is per window:
- The service's `buildAndReset` closes a window. That event writes one `ml_samples` row and updates the Welford baselines.
- The dashboard still recomputes live, but on the **current window so far**, using the counters `ContextObjectBuilder` will reset, instead of session-cumulative counts.
- Visible effect: the score no longer creeps upward over a long session.


| Feature | Computation |
|---|---|
| `z_app_switches` | Welford z-score against the personal baseline (existing), clipped to ±4 |
| `z_notifications` | Same method |
| `z_typing_cadence` | Same method. Cadence is in ms, so higher means slower; the model learns the sign |
| `screen_on_norm` | `min(screen_on_sec / 1800, 1)` |
| `hour_sin`, `hour_cos` | Local hour on a 24 h circle |
| `cat_work`, `cat_social`, `cat_media` | One-hot of the existing `domainCategory` / focused-app category; all zero means "other" |
| `raw_switches` | `min(app_switches / 15, 1)`. Works with no baseline |
| `raw_notifs` | `min(notifications / 10, 1)` |
| `typing_fast`, `typing_slow` | 1 if cadence is 10–180 ms, or above 600 ms, respectively (today's thresholds) |
| `screen_long` | `clamp((screen_on_sec − 5400) / 3600, 0, 1)` (today's 5400 s threshold) |

The raw-count features give the model a signal on a fresh install, before any baselines exist (my call).

**Missing values:**
- If a z-score has no baseline yet (fewer than 5 samples), its value is 0 and it is marked missing for confidence purposes.
- Any feature whose input was absent this window is also marked missing.

### 5.3 Model

- **Type:** logistic regression. `p = σ(b + Σ wᵢ·xᵢ)`.
- **Outputs:**
  - `score = round(100·p)`
  - `band` is taken from the spec thresholds
  - `source = "device"`

**Flow rule: a guardrail outside the model (my call).** Today's rule is kept unchanged and applied to the model's output: when it fires, `score = min(score × 0.45, 40)` and the status is `FLOW_STATE`. A linear model cannot reproduce that cap, so it is not asked to.

**Day-one weights.**
- The default weights in the spec are fitted in Python, by `ml/fit_defaults.py`, to the outputs of the current `LocalFallbackEngine` rules over a grid of inputs.
- A fresh install should therefore behave about the same as today. The target is a mean absolute difference of 8 points or less on the grid, checked by a test. This is measured *after* the flow guardrail is applied. If the fit misses the target, the builder changes the features or their normalisation (and updates the spec and the parity fixture). The test does not get loosened.
- This is how "don't break" holds for the score.

### 5.4 Confidence (replaces `55 + 5·count`)

`confidence = round(100 · D · C · (0.5 + 0.5·M))`, where:

- **D (data sufficiency):** `min(1, minSamples / 30)`. `minSamples` is the smallest Welford sample count among the three z-features.
- **C (coverage):** the fraction of features present this window.
- **M (model certainty):** `|2p − 1|`. A score near 50 means low certainty.

Display rules:
- While `D < 5/30`, the UI shows "Learning…" instead of a number (today's wording).
- When a hub assessment is shown, the UI uses the hub's confidence if it sends one. Otherwise it applies the same formula with `p` taken from the hub score.

### 5.5 Labels (where learning comes from)

**This is a new UI element and my proposal.** Add a small optional check-in on the dashboard stress card: "Does this feel right?" with three buttons:

| Button | Label recorded |
|---|---|
| 😌 Calmer | `y = 0` |
| 👍 About right | `y = 1` if `score ≥ 50`, otherwise `y = 0` |
| 😣 More stressed | `y = 1` |

- **Snapshot (my call):** each tap always stores the **device's** feature vector and device `p` for the current window, even while a hub score is on screen. Under 5.8 step 3 both come from the same model and the same features, so the label stays consistent.
- **Rate limit:** at most one label per 15-minute window, so a user cannot flood the model.
- **Card feedback:** existing feedback (helpful / not helpful) stays exactly as it is and is **not** used as a stress label.

### 5.6 On-device learning

On each new label, run one stochastic gradient descent step:

- learning rate: `lr = 0.05`
- L2 regularisation towards the *default* weights: `λ = 0.01`
- each weight is clipped to `default ± 3`

The learned weights are saved as a local model version (`source = "local"`). This step takes microseconds and runs in the existing coroutine scope.

### 5.7 Storage (Android `RoomDatabase.kt`)

`RoomDatabase.kt` is a plain `SQLiteOpenHelper` (version 3), not the Room library. Add two tables in a hand-written `onUpgrade` step from version 3 to 4; the migration is additive only. Existing tables and rows are untouched.

| Table | Columns |
|---|---|
| `ml_samples` | `id` (UUID), `ts`, `features_json`, `missing_mask`, `p`, `label` (nullable), `label_source`, `uploaded` (0/1) |
| `ml_models` | `version`, `spec_version`, `weights_json`, `source` (`default` / `local` / `hub`), `created_at`, `eval_logloss`, `active` (0/1) |

**Retention:**
- Unlabelled samples are kept for 7 days.
- Labelled samples are kept indefinitely, up to 5,000 rows, oldest deleted first.
- The previous active model is kept for rollback.

### 5.8 When the hub connects

All new message types are additive. An old hub ignores unknown types, and the phone treats a missing reply as "stay local".

1. **Upload.**
   - The phone sends `ML_SAMPLES_SYNC {device_id, spec_version, current_model:{version, weights, bias}, samples:[…]}` in batches of 200 or fewer.
   - It uses the existing HMAC `signPayload` path, and marks samples `uploaded = 1` on `ML_SAMPLES_ACK`.
   - Existing buffered-event flushing is unchanged.
2. **Hub storage.** Python stores the samples in a new SQLite table, `ml_samples`, keyed by `device_id + id`, so re-sends are idempotent. The table is encrypted like the other payloads and is wiped by `DELETE /api/my-data`.
3. **Hub assessment (user's decision, option a).**
   - After each `ContextObject`, the hub scores it with the **same shared-spec model**: the same features, flow guardrail and confidence formula. It uses the newest weights it has for that device: the retrained weights if any exist, otherwise the device's uploaded `current_model`, otherwise the defaults.
   - It sends `STRESS_ASSESSMENT {score, band, confidence, source:"hub", model_version, ts}`.
   - `EmotionAgent` and the rest of the hub pipeline (memory, Ollama, cards) keep running exactly as today, for card selection and suggestions. Their score is **not** shown as the user's stress number.
   - The phone shows the hub value while it is less than 2 minutes old, labelled "Hub". Otherwise it shows the device value, labelled "On-device".
   - Because both sides run the same model, the two values differ only when the weights or the hub's baseline view differ. A one-window smoothing step is enough to avoid visible jumps.
4. **Retrain.**
   - **Trigger:** the device has 20 or more labelled samples, at least 5 of them new since the last training run.
   - **Training (my call):** Python `ml/train.py` implements logistic regression in **numpy** with the phone's exact rule: L2 regularisation towards the *default* weights (λ from the spec), and each weight clipped to `default ± 3`. It warm-starts from the uploaded `current_model`. Phone and hub therefore optimise the same objective. scikit-learn is not needed.
   - **Evaluation:** time-ordered hold-out; the last 20 % is held out.
   - **Output:** `MODEL_UPDATE {version, spec_version, weights, bias, holdout_ids:[…], holdout_logloss, trained_until_ts}`.
5. **Accept or reject on the phone.**
   - **Out-of-sample check (my call):** the phone scores the samples named in `holdout_ids`, plus any labels newer than `trained_until_ts`, once with the candidate weights and once with its current weights.
   - It activates the candidate only if `spec_version` matches and the candidate's log-loss is less than or equal to the current log-loss.
   - If fewer than 5 such samples exist on the phone, it rejects the update and waits for more labels.
   - Otherwise it keeps the current model and logs the reason.
   - Settings gets a "Reset model" action that reverts to the defaults.

### 5.9 Code layout

**Android:** a new package `com.friday.node.ml`.

| Class | Responsibility |
|---|---|
| `ModelSpec` | Loads the asset |
| `FeatureExtractor` | Builds features from the existing inputs and Welford baselines |
| `StressModel` | Score and band |
| `ConfidenceCalculator` | Confidence formula from 5.4 |
| `OnlineTrainer` | SGD update from 5.6 |
| `ModelStore` | Room access and accept/reject logic |

`LocalFallbackEngine.evaluateOfflineContext` / `processOfflineContext` **keep their signatures and return types**. They delegate to `StressModel`, and their results gain `confidence`/`band` fields. Callers do not change, except for MainActivity's confidence line, which uses the real value.

**Python:** a new package `src/backend/ml/`.

| Module | Responsibility |
|---|---|
| `spec.py` | Loads the shared spec |
| `features.py` | Reference featurise and score |
| `train.py` | Retraining from 5.8 |
| `fit_defaults.py` | One-off script that fits the day-one weights |

`main.py` handles `ML_SAMPLES_SYNC` and sends `STRESS_ASSESSMENT` / `MODEL_UPDATE` inside the existing `/ws/android` loop, after the HMAC check. Training is plain numpy, so no new dependency is needed; numpy already comes in through chromadb.

### 5.10 Testing

1. **Parity fixture.** `src/shared/ml_parity_cases.json` holds inputs and expected features, score, band and confidence. It is asserted by both a Kotlin unit test and a Python `unittest`.
2. **Default-fit test.** The new defaults stay within 8 points mean absolute difference of the old rules on the grid.
3. **Kotlin tests:**
   - SGD moves `p` towards the label.
   - Clipping holds.
   - Accept/reject logic works.
   - The Room migration preserves `events` and `personal_baseline` rows.
4. **Python tests:**
   - Sync is idempotent.
   - Retraining improves or holds log-loss on a synthetic separable set.
   - `DELETE /api/my-data` wipes `ml_samples`.
   - An old-protocol phone (no ML messages) still works.
5. **Existing suites still pass:** `python -m unittest discover -s src/backend/test`, `./gradlew :app:testDebugUnitTest`, `node --check`.

### 5.11 Phases (each ends green and shippable)

1. Shared spec, features, model and confidence on the phone, with defaults fitted to today's rules. The phone shows real confidence; nothing else changes.
2. Labels: check-in UI, `ml_samples`, on-device SGD, and the "Reset model" action.
3. Hub sync and `STRESS_ASSESSMENT` display with source label.
4. Hub retraining, `MODEL_UPDATE`, and accept/reject on the phone.

## 6. Calls made during design (check these)

| # | Decision | Section |
|---|---|---|
| 1 | Hub score uses the same shared-spec model; `EmotionAgent` keeps working but is not shown as the stress number | 5.8 step 3 (**user's decision: option a**) |
| 2 | A window is the service push interval, and the dashboard scores the current window so far | 5.2 |
| 3 | Raw-count features are added for fresh installs, and the flow rule is kept as a guardrail outside the model | 5.2, 5.3 |
| 4 | Check-in labels always store device features and device `p` | 5.5 |
| 5 | Updates are accepted on hub hold-out IDs and newer labels only, with at least 5 samples required | 5.8 step 5 |
| 6 | Device weights ride on `ML_SAMPLES_SYNC`; the hub trains in numpy with the same "pull towards defaults, clip to ±3" objective as the phone | 5.8 |
| 7 | The check-in UI (3 buttons, at most 1 per 15 min) is the only label source; card feedback is not used | 5.5 |
| 8 | Hand-written `SQLiteOpenHelper` upgrade from version 3 to 4 | 5.7 |

## 7. Left to the builder

- Exact UI styling of the check-in and source label.
- Gradle wiring for the shared assets directory.
- Batch and retry details.
- Logging.
- Category mapping for apps without a `domainCategory`.
- Exact grid for `fit_defaults.py`.
- Whether `content.js` reads a generated constant or keeps a tested literal.
