# FRIDAY — Summary of Changes

> **Superseded — not implemented in this repository.** This file describes a planned architecture (on-device Gemma, QR/PIN pairing, `/pair`, `/study`, `MainViewModel`) that was never merged; commit `399d1bd` is not in this history. For the current state see [ISSUES.md](./ISSUES.md) (section 6, Local-first ML) and [project_architecture.md](../architecture/project_architecture.md). The hub **requires** `FRIDAY_HMAC_SECRET` for any phone on Wi-Fi.

As of 2026-11-28 · commit `399d1bd`

FRIDAY is now local-first: the phone makes every decision and writes all generated text with on-device Gemma, while the laptop hub only stores, relays, transcribes and runs the user study. All 6 hub test suites and 27 Android unit tests pass. Nothing has been tested on a physical phone yet.

## Architecture now

| Part | Role |
| --- | --- |
| **Phone (the brain)** | Decides every card with the ported rules, writes text with Gemma 3 1B, checks for crisis language before any network call, does speech-to-text on the device, works with no hub |
| **Laptop hub** | Stores encrypted snapshots, logs cards for the study KPIs, relays cards to the laptop, transcribes with whisper, handles pairing and device keys |
| **Chrome extension** | Shows the phone's cards, page and video handoff, focus shield when stressed; talks to localhost only |

Phone → hub: signed snapshots and card events. Hub → phone: transcripts and crisis cards. Hub → extension: cards, handoffs and the focus shield.

## Timeline of changes (newest first)

| Round | What changed | Key files |
| --- | --- | --- |
| 8. Architecture fixes | Hub tests moved into the repo with CI; one stress score from real signals only; a shared message schema; the phone became the only decision-maker; the hub's 1,800-line `main.py` split into small modules; QR + PIN pairing with per-device keys; an in-process event bus and a ViewModel on Android | `.github/workflows/ci.yml`, `src/schema/`, `src/backend/pairing.py`, `routes_*.py`, `AppEvents.kt`, `MainViewModel.kt` |
| 7. Rules on the phone | The hub's deterministic pipeline ported to Kotlin and checked against 1,500 cases produced by the Python code; an LLM time budget (first-token and total limits); cards show rule text instantly and swap in the AI rewording; 7 review findings and 9 smaller issues fixed | `rules/LocalRules.kt`, `LocalSession.kt`, `LlmBudget.kt`, `LlmOutputGuard.kt` |
| 6. Speed | Stopped Gemma running every 15 s while offline; offline replays no longer re-run the pipeline; GPU first with CPU fallback, warm-up and streaming; on-device speech-to-text; a sideloadable release build | `LocalFallbackEngine.kt`, `VoiceAssistantManager.kt`, `build.gradle.kts` |
| 5. Local-first LLM | Every server-side LLM call removed; Gemma 3 1B runs on the phone via MediaPipe, replacing a fake Phi-3 engine that could not work | `LocalFallbackEngine.kt`, `routes_voice.py` |
| 4. Empathy, safety, privacy | 12 issues fixed: crisis detection that never fired, crisis cards that only showed with the app open, a 10-minute card cooldown, a stress baseline that can go down, lock-screen privacy, encrypted browsing history, a delete-my-data endpoint | `crisis.py`, `WebSocketManager.kt`, `sqlite_store.py` |
| 3. Study mode | A facilitator console with KPI targets and CSV export; fake replies and placeholder data removed | `study.py`, `static/study.html` |
| 2. Critical-error review | 16 bugs fixed (broken Wi-Fi connection, unsigned messages, dropped crisis notes, inverted learning, leaky CORS and more), plus an XSS hole in the Chrome extension | hub, `AndroidManifest.xml`, `content.js` |
| 1. Setup | `CLAUDE.md` gitignored; a standing rule that the assistant never commits | `.gitignore` |

## Safety and privacy

**Crisis handling**
- Every typed or spoken query is checked for crisis language first, on the phone and on the hub, before the network, commands or the LLM.
- The helpline is Tele-MANAS 14416 (free, 24/7), with 112 for immediate danger. The notification has a Call button.
- Crisis notifications appear even when the app is closed, and lift FRIDAY's own Do Not Disturb. A Do Not Disturb the user set themselves is left alone.
- The phrase list catches "self-harming" and "better off without me", and ignores "no point in this meeting" and "this bug is killing me". It is still keyword matching.
- The LLM never rewrites crisis text.

**Who can talk to the hub**
- Phones pair once with a QR code or a 6-digit PIN from `http://<hub>:8000/pair`. Both sides derive a per-device key (ECDH P-256 + HKDF), so the key never crosses the network. QR pairing also pins the hub's key fingerprint.
- Every phone message is signed with its own device key, and devices can be revoked. No secret is built into the APK any more.
- Telemetry, logs, study data, the laptop socket and device admin answer only on the hub machine itself, and refuse requests tunnelled through ngrok.
- CORS and WebSocket origins allow only the Chrome extension, so websites can't read stress data.

**Data at rest and in transit**
- Snapshots and browsing history are encrypted with a random key stored owner-only, separate from any signing key. Older data stays readable.
- `GET /api/my-data` shows what is stored, and `DELETE /api/my-data` erases it.
- Notification text never leaves the phone: the digest is summarised on the device, and the lock screen hides message content.
- In-app events moved from Android broadcasts to an in-process bus, so other apps can't read or forge them. One receiver had been exported to every app.
- Logs no longer contain voice transcripts or page titles, and audio files are deleted after transcription.
- The Chrome extension escapes every remote value and opens only http/https links.

## Local-first and speed

- **On-device model:** Gemma 3 1B (int4, about 550 MB) runs through Google's MediaPipe. The old Phi-3 engine could not work: it had a hand-written 80-word tokenizer and no real generation.
- **Rules ported:** the whole decision pipeline is now plain Kotlin in `LocalRules.kt`: routing, seven agents, scoring, the silence threshold and the 10-minute cooldown. It matches the old Python on all 1,500 recorded test cases.
- **One stress score,** from signals the phone really measures: app switches 30%, notifications 30%, typing cadence 20%, screen time 20%. A fabricated typo rate and two other dead inputs were removed.
- **Checked AI output:** Gemma only rewords rule cards, and its output is checked first. Text that claims FRIDAY did something, adds links or invents numbers is replaced with the rule text, and AI-written text is labelled.

| Use | First word within | Whole reply within | If missed |
| --- | --- | --- | --- |
| Card rewording | 2 s | 3 s | Rule text, already on screen |
| Notification digest | 3 s | 6 s | Rule-based count per app |
| Voice / typed answer | 3 s | 15 s, streamed | Words written so far, else rule text |

A busy model never makes the user wait: the call falls back at once, and two generations never run together.

**Lag removed**
- Gemma was running every 15 seconds while the hub was offline; cards now follow the 10-minute cooldown.
- Reconnecting used to replay every buffered snapshot through the full pipeline; replays are now only recorded.
- GPU first with CPU fallback, a warm-up after loading, streamed answers and a smaller context window.
- On-device speech-to-text on Android 12+ phones that support it, skipping the upload and whisper on the laptop.
- The accessibility service batches events every 300 ms instead of waking 10 times a second.
- A release build, signed with the debug key for sideloading. Compose runs noticeably faster than in debug.

## User study instrumentation

- **Console:** at `http://localhost:8000/study`, on the hub machine only. It has a participant ID, a Baseline / With FRIDAY toggle, a task picker, and Start / Step / Done / Fail buttons (keys S, Space, D, F) timed on the server clock, with undo.
- **Ratings:** stress before and after (1–5), satisfaction (1–5) and willingness to pay, for each condition.
- **Tasks:** resume a phone video on the laptop, resume a phone page on the laptop, and catch up on missed notifications. Edit `TASKS` in `study.py` to change them.
- **KPI targets:** effort reduction ≥ 30%, task completion ≥ 90%, AI suggestion relevance ≥ 85%, satisfaction ≥ 4.5, willingness to pay ≥ 60%. A KPI without data shows "no data", never a number.
- **Stress validity:** the Spearman correlation between the phone's stress score and self-reports in the 10 minutes before each rating.
- **Evidence:** a raw CSV export of every event with timestamps.
- **Honest replies:** fake voice responses, a made-up evening brief, a hard-coded 50% progress bar and a generated task checklist were removed. Focus mode is now real (priority-only notifications), and the brief is built from logged data.

## Decisions made on your behalf

| Decision | Why | Cost if wrong |
| --- | --- | --- |
| Hub decision pipeline deleted; golden test vectors frozen as the spec | You chose "phone is the brain" | Changing a rule means hand-editing the vectors |
| Typo rate removed everywhere | The phone invented it from typing delay | One less stress signal |
| Stress weights 30 / 30 / 20 / 20 | The old weights, rebalanced after dropping two inputs | Scores shift; check with the study's stress validity |
| Task-deadline route deleted; batch, focus and break suggestions kept in other chains | No task source on the phone | Chain contents differ from before |
| Crisis detection only for typed and spoken text | Snapshots carry no user text | None (that field was never sent) |
| Feedback-driven weight learning removed | It tuned hub weights the phone never used | No per-user adaptation |
| Only delivered cards reported to the hub | Keeps traffic small | The daily brief no longer counts silenced cards |
| PIN pairing kept alongside QR | You asked for both | PIN pairing is open to an active attacker on the same Wi-Fi; use QR on untrusted networks |
| Old shared secret kept only to read old data | Existing snapshots stay readable | None new |
| In-app events keep their Intent shape on the bus | Handler code unchanged; no device to test a rewrite | Events are not typed at compile time |
| No commits by the assistant | Your standing rule | You committed the work yourself (`399d1bd`) |

## Still open

Nothing has run on a physical phone yet, so every Android behaviour is verified only by the compiler and the JVM unit tests.

**Unfinished work**
- [ ] Safe sensing: skip incognito/private tabs and sensitive sites in the accessibility service (architecture task 7, not started).
- [ ] Replace the 10 ad-hoc background scopes on Android with owned ones (the rest of task 6).
- [ ] Delete `src/backend/phi3-mini-onnx/` (unused: 7 small config/tokenizer files are tracked in git; the 2.6 GB of model weights on disk are ignored).
- [ ] Remove the hard-coded "user memories" shown in settings and the counter-based productivity, confidence and memory-match percentages, which are made up.
- [ ] Update `README.md`: it still describes Gemma 4 on the laptop via Ollama in about 20 places.
- [ ] Optional: tell users in onboarding that the ngrok fallback sends data through ngrok's servers.

**Needs a device to confirm**
- [ ] Pairing end to end: QR scan, PIN entry, signed messages accepted by the hub.
- [ ] Gemma loads (GPU or CPU) on a mid-range phone and stays within the time budgets.
- [ ] The crisis notification shows with the app closed and during FRIDAY's focus mode.
- [ ] On-device speech-to-text exists on your phone (otherwise voice needs whisper.cpp built on the hub).
- [ ] The ViewModel keeps screen state across rotation.

**Known limits**
- Crisis detection is keyword matching and will miss indirect phrasing.
- The phone has no vector memory, so memory recall works only through the hub.
- The stress weights are heuristics until the study's stress-validity number backs them.

## How to run and verify

1. Hub: `cd src/backend && pip install -r requirements.txt && uvicorn main:app --host 0.0.0.0 --port 8000`.
2. Tests: `python -m unittest discover -s backend/test` in `src` and `./gradlew :app:testDebugUnitTest` in `src/android`. CI runs both on every push.
3. App: `./gradlew :app:assembleRelease`, then `adb install -r app/build/outputs/apk/release/app-release.apk`.
4. Model: accept the Gemma licence on Hugging Face (`litert-community/Gemma3-1B-IT`), `adb push` the int4 `.task` file to `/sdcard/Android/data/com.friday.node/files/`, then restart the app.
5. Pair: open `http://localhost:8000/pair` on the hub machine, then in the app choose **Scan pairing QR** (or type the PIN and hub IP).
6. Study: run sessions at `http://localhost:8000/study` and export the raw CSV at the end.

`FRIDAY_HMAC_SECRET` **is required**: set it in `src/backend/.env` and enter the same value in the app under Settings › Hub secret. Without it the hub refuses every phone on the LAN.
