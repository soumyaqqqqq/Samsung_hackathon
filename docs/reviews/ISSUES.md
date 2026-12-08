# FRIDAY — Complete Issue Inventory & Production-Readiness Status

Consolidated audit of this repository (branch `fix/critical-bugs`, base commit `a1ada29`, plus working-tree changes), updated after Track A production-hardening implementation.

---

## Track A Remediation Summary

All core Blockers (B1–B13), Major issues (1–15), CI/signing setup, and hygiene Nits under Track A (Hub + Android + Chrome architecture) have been addressed:
- **Security & Privacy:** Added HTTP `Host` DNS-rebinding checks, `::ffff:127.0.0.1` loopback handling, strict WebSocket `Origin` enforcement on `/ws/laptop`, LAN HMAC auth + 10 MB payload & 60s timeout limits on `/ws/voice` and `/api/transcribe`, full pre-handler HMAC enforcement on `/ws/android`, canonical JSON HMAC-SHA256 signing + `X-Friday-Signature` headers on Android, WAL `TRUNCATE` + `VACUUM` + owner key rotation + `_bg_tasks` cancellation in `DELETE /api/my-data`, `DEBUG`-gated simulation endpoint, `network_security_config.xml`, and sensitive host + query stripping in the Chrome extension.
- **Data Integrity & Upgrades:** Restored legacy PBKDF2 decryption fallback in `CryptoUtils`, migrated `"friday_prefs"` -> `"friday_settings"` cleanly, guarded unreadable rows in `RoomDatabase`, fixed Android cache `metadata` extraction & mutex-guarded flush replay, and persisted `FRIDAY Memories` & `Synced Devices` in SQLite (`app_items` v3).
- **Runtime Correctness & Safety:** Fixed `EmotionAgent` ms-delay `typing_cadence` curve, unified stress thresholds (`65` Focus Shield / `75` Critical Overload / `50` Elevated), eliminated explicit JSON `null` crashes via shared `as_float`/`as_int`, propagated `EmotionAgent` scores mid-chain, removed heavy unused PyTorch/LoRA/ONNX runtime loaders, stopped `FRIDAYForegroundService.onStartCommand` starvation/corruption loops on live notifications, fixed `FRIDAYAccessibilityService` `<5s` & Ghost exit clearing + native YouTube URLs, fixed Chrome Shadow DOM desaturation & MV3 `chrome.alarms` keepalive + multi-tab sync, fixed `OnboardingScreen` dark mode + Back/Retry + `POST_NOTIFICATIONS` + `OnboardingPermissionHandler` intent stacking, and expanded crisis detection patterns + benign exclusions.
- **Remaining Operational / Release Steps (External to Code):**
  - Provide production `FRIDAY_KEYSTORE_PATH` / credentials in CI/release builds and pin `FRIDAY_EXTENSION_ID` + strong random `FRIDAY_HMAC_SECRET` in deployment `.env`.
  - Optionally remove `src/backend/phi3-mini-onnx/`: 2.6 GB of ignored model weights on disk, plus 7 small config/tokenizer files that are tracked in git.
  - Perform physical-device end-to-end QA across Android 13/14+ (Health Connect + Accessibility + Notification Listener + Voice + Chrome Extension) against a live Ollama/whisper.cpp hub.

---

## Executive Summary

Three incompatible versions of FRIDAY currently exist in the repository:
1. [README.md](../../README.md) describes an earlier hackathon pitch (on-device RoBERTa ONNX, 2.3 GB Phi-3 download, LangGraph, Llama 3.1 8B, Coqui TTS).
2. [CHANGES.md](CHANGES.md) describes an unmerged local-first rewrite (MediaPipe Gemma 3 1B on Android, split backend route modules, QR+PIN ECDH pairing, `MainViewModel`, `study.py`, CI).
3. **The code on disk** is still the hub-centric [main.py](../../src/backend/main.py) (1,674 lines) + [Orchestrator](../../src/backend/validation/orchestrator.py) + Ollama backend with partial security, privacy, and fallback edits stitched in.

To become production-ready, the codebase requires resolving all **Blockers**, **Major issues**, **Production/Release gaps**, and **Nits** listed below.

---

## 1. Blockers (Must Fix Before Any Release)

### B1. Architecture Split Across Code, `CHANGES.md`, and `README.md`
- Files claimed complete in [CHANGES.md](CHANGES.md#L21-L58) do not exist on disk: `src/backend/routes_voice.py`, `src/backend/pairing.py`, `src/backend/study.py`, `src/backend/static/study.html`, `.github/workflows/ci.yml`, `src/android/app/src/main/java/com/friday/node/MainViewModel.kt`, and `src/android/app/src/main/java/com/friday/node/rules/LocalRules.kt`.
- [src/android/app/build.gradle.kts](../../src/android/app/build.gradle.kts#L46-L66) and [src/android/gradle/libs.versions.toml](../../src/android/gradle/libs.versions.toml#L1-L37) contain no MediaPipe or on-device LLM dependency.
- Server LLM calls (`llama3.1:8b`, `phi3:mini` in [src/backend/config.py](../../src/backend/config.py#L50-L51)) are still active in [src/backend/main.py](../../src/backend/main.py#L876-L908) and [src/backend/injection/decision.py](../../src/backend/injection/decision.py#L341-L417).

### B2. Cleartext Android Network Traffic + Unauthenticated mDNS + Unimplemented Android HMAC
- [AndroidManifest.xml](../../src/android/app/src/main/AndroidManifest.xml#L32) enables `android:usesCleartextTraffic="true"` app-wide instead of using a scoped `network_security_config.xml` or TLS (`wss://` / `https://`).
- [DiscoveryManager.kt](../../src/android/app/src/main/java/com/friday/node/utils/DiscoveryManager.kt#L80) connects via `ws://$ip:$port/ws/android` to any `_friday-hub._tcp` mDNS announcement on the Wi-Fi network without hub identity pinning or verification. An attacker on the LAN can intercept telemetry/audio and inject `PAGE_HANDOFF`/`MEDIA_HANDOFF` URLs.
- [src/backend/config.py](../../src/backend/config.py#L32) defaults `ENFORCE_HMAC` to `false`. Android (`ContextObjectBuilder.kt`, `WebSocketManager.kt`, `CryptoUtils.kt`) never computes or attaches `hmac_signature`, so enabling `ENFORCE_HMAC=true` breaks 100% of Android `ContextObject` ingestion at [src/backend/main.py](../../src/backend/main.py#L1108-L1118) (and `org.json.JSONObject.toString()` would not match Python's `json.dumps(data, sort_keys=True, separators=(",", ":"))`).
- Even with `ENFORCE_HMAC=true`, `/ws/android` ([src/backend/main.py](../../src/backend/main.py#L936-L1105)) pushes `LAPTOP_STATUS` and `recent_tabs` immediately on connect and processes `feedback`, `LIVE_TRACKER_SIGNAL`, `BATCH_SUMMARY_REQUEST`, `sync_request`, and `AMBIENT_CONTEXT_UPDATE` before reaching the HMAC check.

### B3. Unauthenticated & Unbounded `/ws/voice` and `POST /api/transcribe` on `0.0.0.0:8000`
- `/ws/voice` ([src/backend/main.py](../../src/backend/main.py#L1394-L1481)) has no `_is_local_connection`, `_is_allowed_ws_origin`, HMAC/token check, `asyncio.wait_for` receive timeout, or `audio_buffer` byte limit. Sending `voice_start` (`format="text"`) + `voice_end` triggers `generate_voice_response` even when `voice_agent is None`, leaking `latest_contexts`, `chroma.query_memories`, and `db.export_logs(limit=50)` ([src/backend/main.py](../../src/backend/main.py#L1496-L1632)) to anyone who can reach port `8000`.
- `POST /api/transcribe` ([src/backend/main.py](../../src/backend/main.py#L1645-L1664)) has no `_require_local_http` guard and calls `await file.read()` with zero size limit before spawning `ffmpeg` / `whisper-cli`.

### B4. DNS Rebinding, Untrusted WebSocket Origins, and Incomplete Data Erasure
- `_is_local_connection` ([src/backend/main.py](../../src/backend/main.py#L66-L80)) never checks the HTTP `Host` header. A malicious site using DNS rebinding (`evil.example:8000` resolving to `127.0.0.1`) passes same-origin and local-IP checks, allowing it to read `/api/my-data`, `/api/logs`, `/api/telemetry`, trigger `/api/handoff/simulate_disconnect`, or wipe data via `DELETE /api/my-data`. Any unprivileged local process also has full access.
- `_is_allowed_ws_origin` ([src/backend/main.py](../../src/backend/main.py#L83-L86)) returns `True` when `Origin` is omitted (`if not origin: return True`), and `_ORIGIN_RE` ([src/backend/main.py](../../src/backend/main.py#L61-L63)) permits any `chrome-extension://<32>` extension ID rather than pinning FRIDAY's extension ID.
- `DELETE /api/my-data` ([src/backend/main.py](../../src/backend/main.py#L570-L592), [sqlite_store.py](../../src/backend/database/sqlite_store.py#L532-L549)):
  - Does not cancel/await in-flight `Orchestrator._bg_tasks` (`_store_memory` can re-insert into ChromaDB after `clear_all()`).
  - Does not clear `orchestrator._pending_actions` or Android `friday_local.db`.
  - Does not rotate `.friday_enc.key`.
  - Deletes under `PRAGMA journal_mode=WAL` without `PRAGMA wal_checkpoint(TRUNCATE)` or `VACUUM`, leaving deleted plaintext rows recoverable in SQLite WAL/freelist pages.

### B5. Silent Data Loss on Android `CryptoUtils` Key Migration + `SharedPreferences` Rename
- [CryptoUtils.kt](../../src/android/app/src/main/java/com/friday/node/utils/CryptoUtils.kt#L15-L80) switched from the legacy PBKDF2 key to an `AndroidKeyStore` AES-256-GCM key without a legacy PBKDF2 read fallback.
- [RoomDatabase.kt](../../src/android/app/src/main/java/com/friday/node/data/local/RoomDatabase.kt#L125-L134) turns `CryptoUtils.decryptOrNull` failure into `""`, and [WebSocketManager.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/WebSocketManager.kt#L405-L408) deletes any blank payload (`removeIds.add(event.messageId)`), permanently wiping all pre-upgrade buffered events on first reconnect without logging or replay.
- [RoomDatabase.kt](../../src/android/app/src/main/java/com/friday/node/data/local/RoomDatabase.kt#L88) renamed `SharedPreferences` from `"friday_prefs"` to `"friday_settings"`, disconnecting existing saved preferences.

### B6. Split-Brain Stress Scoring & Inverted `typing_cadence` Unit Conversion
> **Status (2026-12-05): resolved for the displayed stress score.** Phone and hub now score with one shared model: the spec is `src/shared/friday_model_spec.json`, Kotlin lives in `com.friday.node.ml`, and Python in `src/backend/ml`. `ml_parity_cases.json` keeps the two in step. The displayed score is always the phone's own; the hub only retrains the shared model. Bands are 50/65/75 with `>=` everywhere. **Still open:** hub `EmotionAgent` still computes its own internal score for card selection. Its `typing_cadence` is now read correctly as milliseconds.
- Three independent scorers disagree: Android `LocalFallbackEngine.kt` (Welford Z-score + `FLOW_STATE`), hub `EmotionAgent` ([emotion.py](../../src/backend/agents/emotion.py#L28-L85), overwriting Android's score in `Orchestrator.process`), and hub `BurnoutAgent` ([burnout.py](../../src/backend/detection/burnout.py#L81-L191), reading fields Android never sends).
- [ContextObjectBuilder.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/ContextObjectBuilder.kt#L211) sends `typing_cadence` as average inter-keystroke delay in **ms** (`10..2000`, higher = slower), whereas [emotion.py](../../src/backend/agents/emotion.py#L40) treats it as **chars/min** (`1.0 - raw_cadence / 60`). Every normal delay `>= 60 ms` produces `0.0` cadence stress (zeroing 20% of the score), while fast `< 60 ms` bursts spike stress.
- Alert thresholds diverge across layers: Hub `>= 65` ([config.py](../../src/backend/config.py#L193) / `orchestrator.py:207`), Chrome extension `>= 70` (`content.js:935-999`), and Android `> 75` / `> 50` (`LocalFallbackEngine.kt`) vs `>= 75` / `>= 50` (`MainScreens.kt`, `FRIDAYForegroundService.kt`). Hub `ScoringWeights` ([orchestrator.py](../../src/backend/validation/orchestrator.py#L165-L185)) also remains active.

### B7. Explicit JSON `null` (`None`) Fields Crash `/api/telemetry`, WebSocket Handlers, and Agents
- Python `dict.get("key", 0)` returns `None` when JSON explicitly sends `"key": null`, causing unhandled `TypeError` / `AttributeError` crashes in:
  - `/api/telemetry` ([src/backend/main.py](../../src/backend/main.py#L763-L791)): `app_switches / 15`, `notif_count / 10`, `progress * 100`.
  - WebSocket loops ([src/backend/main.py](../../src/backend/main.py#L992-L1010)): non-string `action_id.startswith(...)` and `len(raw_payload)` when `None`/non-string.
  - [orchestrator.py](../../src/backend/validation/orchestrator.py#L206-L325), [emotion.py](../../src/backend/agents/emotion.py#L56-L77), [burnout.py](../../src/backend/detection/burnout.py#L116-L132), [task.py](../../src/backend/injection/task.py#L43-L64), [wellbeing.py](../../src/backend/injection/wellbeing.py#L46-L110), and [memory.py](../../src/backend/agents/memory.py#L70) (`int(stress)`).

### B8. `FRIDAYForegroundService.onStartCommand` Starves Context Pushes & Corrupts Stress History
- [FRIDAYNotificationListener.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYNotificationListener.kt#L179-L199) calls `startForegroundService` (`ACTION_STREAM_LIVE_NOTIF`) on every notification. Each delivery runs `onStartCommand` ([FRIDAYForegroundService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYForegroundService.kt#L189-L208)), which:
  - Cancels and restarts `contextPushJob` (`startContextPushLoop()`), starving periodic uploads whenever notifications arrive faster than the 30s/60s/120s push interval.
  - Evaluates `evaluateOfflineContext(0, 0L, 0)`, pushing a synthetic `30` into `stressHistory` and overwriting the persistent notification with `"Optimal Flow"`.
  - Restarts `discoveryManager.startSearching()` and constructs `HealthKitManager` + `sampleBiometricBaseline()` repeatedly.
  - Throws `ForegroundServiceStartNotAllowedException` (caught and dropped) on Android 12+ if the foreground service is not already running.

### B9. Missing `POST_NOTIFICATIONS` After Onboarding + Channel Creation Coupled to Service Startup
- [MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L333-L376) requests `POST_NOTIFICATIONS` only in `onCreate()` when onboarding is already complete; `onOnboardingFinished` starts services without asking for `POST_NOTIFICATIONS`, causing Android 13+ to silently drop handoff and crisis helpline alerts on fresh installs until restart.
- [WebSocketManager.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/WebSocketManager.kt#L247-L259) posts to channel `"FRIDAY_CORE_TELEMETRY"`, which is only created in `FRIDAYForegroundService.onCreate()`.

### B10. Onboarding `PermissionsStepContent` Traps Users with Default-Off Modules & Stacked Intents
- All `SensorModule`s default to `isEnabled = false` ([OnboardingModel.kt](../../src/android/app/src/main/java/com/friday/node/onboarding/model/OnboardingModel.kt#L11)), while `allGranted` ([OnboardingScreen.kt](../../src/android/app/src/main/java/com/friday/node/onboarding/ui/screens/OnboardingScreen.kt#L664)) requires at least one enabled granted module; tapping `"GRANT SENSES"` returns early with zero feedback ([OnboardingPermissionHandler.kt](../../src/android/app/src/main/java/com/friday/node/permissions/OnboardingPermissionHandler.kt#L31-L34)).
- Enabling multiple modules launches `ACTION_ACCESSIBILITY_SETTINGS`, `ACTION_NOTIFICATION_LISTENER_SETTINGS`, and `ActivityCompat.requestPermissions` simultaneously ([OnboardingPermissionHandler.kt](../../src/android/app/src/main/java/com/friday/node/permissions/OnboardingPermissionHandler.kt#L38-L69)).
- In `InitializationStepContent`, when `error != null` there is no Back or Retry button ([OnboardingScreen.kt](../../src/android/app/src/main/java/com/friday/node/onboarding/ui/screens/OnboardingScreen.kt#L1164-L1195)).

### B11. `FRIDAYAccessibilityService` 5s Throttle Skips Clearing `activePage`/`activeMedia` on App Exit
- Ghost mode early return ([FRIDAYAccessibilityService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYAccessibilityService.kt#L54)) and `now - lastTrackTime < 5000L` ([lines 148-167](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYAccessibilityService.kt#L148-L167)) execute before `!isTargetBrowserOrMediaApp(packageName)`, leaving stale handoff state active when leaving Chrome/YouTube within 5s or entering Ghost mode.

### B12. Chrome Extension Focus Desaturation CSS Broken Inside Closed Shadow DOM
- [manifest.json](../../src/laptop/manifest.json#L17-L27) removed `"css": ["styles.css"]` from `content_scripts`, restricting [styles.css](../../src/laptop/styles.css#L999-L1002) to `shadowRoot` ([content.js](../../src/laptop/content.js#L111-L114)). `toggleFocusShield` still adds `.friday-desaturate-mode` to `document.body` ([content.js](../../src/laptop/content.js#L946-L999)), which has no effect on the host page.

### B13. Crisis Detection Regex Gaps + Disconnected Notification Crisis Path
- [crisis.py](../../src/backend/crisis.py#L23-L36) and [CrisisDetector.kt](../../src/android/app/src/main/java/com/friday/node/utils/CrisisDetector.kt#L28-L31) miss high-risk phrases including `"I want to die"`, `"wish I was dead"`, `"take my own life"`, `"end my own life"`, `"not worth living"`, `"overdose"`, `"hang myself"`, and `"cutting myself"`.
- Removing `BATCH_SUMMARY_REQUEST` from [FRIDAYNotificationListener.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYNotificationListener.kt#L201-L219) orphaned `execute_hub_context_summary_generation` ([src/backend/main.py](../../src/backend/main.py#L876-L928)) and `INACTIVITY_DIGEST_RESPONSE` crisis notifications ([WebSocketManager.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/WebSocketManager.kt#L262-L266)); hub `WellbeingAgent` crisis checking ([wellbeing.py](../../src/backend/injection/wellbeing.py#L60-L68)) inspects `ctx["text_input"]`, which Android never sends outside voice/text assistant queries.

---

## 2. Major Issues (Functional, Concurrency, Privacy & UX)

1. **Cross-session/cross-user leaks via `_target_laptops` mismatch & global singletons**
   - [orchestrator.py](../../src/backend/validation/orchestrator.py#L40-L44) looks up Android `session_id` (`android_*`) inside `laptop_connections` (`laptop_*`), always falling back to broadcasting `INTERRUPTION_SHIELD`, `MEDIA_HANDOFF`, `PAGE_HANDOFF`, and `SHOW_CONTINUITY` to all connected laptops. `last_phone_page` / `last_phone_media` / `last_laptop_page` / `last_laptop_media` ([src/backend/main.py](../../src/backend/main.py#L421-L424)), `/api/telemetry` fallbacks, and `generate_voice_response` are global singletons across users/sessions.
2. **Disconnect handoff race, ignored card actions, & resurrecting dismissed handoffs**
   - `android_ws`'s `finally` block ([src/backend/main.py](../../src/backend/main.py#L1249-L1252)) calls `handle_device_disconnect` before checking `expected_ws=websocket` inside `remove_android`.
   - `conn_mgr.last_notified_laptop_url` ([src/backend/main.py](../../src/backend/main.py#L275-L278)) suppresses repeat handoffs across reconnects if the laptop URL did not change.
   - `laptop_ws` ([src/backend/main.py](../../src/backend/main.py#L1317-L1360)) ignores `HANDOFF_ITEM_RESTORED`, `HANDOFF_ALL_RESTORED`, `HANDOFF_DISMISSED`, and `HANDOFF_IGNORED` from `content.js`, never marking `handoff_states` as `RESOLVED`.
   - Dismissing handoffs ([src/backend/main.py](../../src/backend/main.py#L992-L1001)) clears in-memory `latest_contexts` without updating SQLite `context_snapshots`, causing dismissed items to resurrect after restart/disconnect.
3. **Chrome extension multi-tab routing, 120s idle WebSocket timeout, & periodic sidebar reset**
   - [background.js](../../src/laptop/background.js#L55-L67) broadcasts `PENDING_HANDOFF` to all tabs without cross-tab dismissal/timer cancellation, while `INTERRUPTION_SHIELD` only targets the active tab (leaving previously active tabs stuck shielded/desaturated on tab switch).
   - [background.js](../../src/laptop/background.js#L32-L90) sends no heartbeat while [src/backend/main.py](../../src/backend/main.py#L1294) times out idle `/ws/laptop` sockets at 120s, and MV3 worker suspension can drop `setTimeout` reconnects.
   - Receiving `INTERRUPTION_SHIELD` every 30s triggers `switchTab(FRIDAY_STATE.activeTab)` ([content.js](../../src/laptop/content.js#L931-L933)), wiping and reloading the open sidebar on top of the 5s refresh timer.
4. **Chrome extension leaks sensitive `<all_urls>` URLs with query strings**
   - `trackPageContinuity` ([content.js](../../src/laptop/content.js#L1120-L1141)) sends raw `window.location.href` (including OAuth tokens, query params, and private URLs) and `document.title` across `<all_urls>` with no sensitive-domain blocklist, incognito check, or query stripping.
5. **Native YouTube app handoff emits empty `video_id`, breaking restore actions**
   - [FRIDAYAccessibilityService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYAccessibilityService.kt#L259-L265) sends `video_id = ""` for `com.google.android.youtube`. On the laptop extension ([content.js](../../src/laptop/content.js#L577-L598)), `buildYoutubeUrl("", ts)` returns `null` (dead button); on Android ([MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L643-L645), [WebSocketManager.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/WebSocketManager.kt#L204-L207)), it opens `https://www.youtube.com/watch?v=&t=0s`.
6. **Event-loop blocking on synchronous SQLite + inconsistent agent error/state handling**
   - Async FastAPI endpoints execute blocking `SQLiteStore` calls and multi-row Fernet decryption under `self._lock` on the asyncio loop; Android `recordMetricSample` launches coroutines onto `@Synchronized` `RoomDatabase`.
   - `wellbeing.py:58`, `burnout.py:107`, and `memory.py:35-39` omit `None` guards on `db`/`chroma`.
   - `Orchestrator` ([orchestrator.py](../../src/backend/validation/orchestrator.py#L94-L106)) propagates `EmotionAgent`'s `stress_score` to `effective_ctx` only after the chain finishes, so `MemoryAgent` and `WellbeingAgent` read the raw incoming score.
   - `decision.py:122-124` defaults `memory_alignment` to `50.0` when skipped, whereas [memory.py](../../src/backend/agents/memory.py#L82-L83) returns `0.0` on an empty ChromaDB.
   - `_decrypt_payload` ([sqlite_store.py](../../src/backend/database/sqlite_store.py#L156-L179)) retains a legacy `MultiFernet` key derived from default `HMAC_SECRET` and passes non-`[ENC]` values through unverified.
7. **Android local cache metadata mismatch + UI/telemetry stress divergence**
   - [WebSocketManager.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/WebSocketManager.kt#L343-L346) reads top-level `message_id`, `type`, and `timestamp`, whereas [ContextObjectBuilder.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/ContextObjectBuilder.kt#L190-L198) puts `message_id`/`timestamp` under `metadata` and omits `type`.
   - [MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L538-L574) evaluates stress on cumulative counters without `screenOnTimeSec`, `focusedApp`, or `domainCategory`; [ContextObjectBuilder.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/ContextObjectBuilder.kt#L144-L168) hardcodes a `15_000L` usage-stats window and measures service uptime instead of actual screen-on duration; `triggerImmediatePush()` ([FRIDAYForegroundService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYForegroundService.kt#L417-L430)) feeds short partial windows into the Welford baseline; [LocalFallbackEngine.kt](../../src/android/app/src/main/java/com/friday/node/utils/LocalFallbackEngine.kt#L107-L123) sets `hasBaseline` solely on `app_switches >= 5`.
8. **`DiscoveryManager` & `WebSocketManager` reconnection races & dead `FRIDAY_NGROK_URL`**
   - [DiscoveryManager.kt](../../src/android/app/src/main/java/com/friday/node/utils/DiscoveryManager.kt#L29-L86) reads `System.getenv("FRIDAY_NGROK_URL")` (always `null` on stock Android) and has no `isResolving` timeout if `NsdManager` drops a callback.
   - Failed reconnects emit `CONNECTION_STATE_CHANGED(false)`, causing [FRIDAYForegroundService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYForegroundService.kt#L73-L77) to restart mDNS discovery every 5s.
   - Concurrent `connect(url)` vs pending `attemptReconnection()` ([WebSocketManager.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/WebSocketManager.kt#L89-L95)) can close an in-flight socket, and `flushLocalCache()` ([lines 394-436](../../src/android/app/src/main/java/com/friday/node/data/remote/WebSocketManager.kt#L394-L436)) can replay duplicates across overlapping reconnects.
9. **`VoiceAssistantManager` hangs on unknown frames, races `cancel()`, and leaks recording**
   - [VoiceAssistantManager.kt](../../src/android/app/src/main/java/com/friday/node/data/remote/VoiceAssistantManager.kt#L165-L273) closes the socket in `onMessage`'s `finally` block on unrecognized frames (sticking in `VoiceState.TRANSCRIBING`) and lets `onFailure` overwrite `IDLE` with `ERROR` after `cancel()`. Closing `ProactiveOverlayScreen` or changing tabs in [MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L676-L844) does not invoke `voiceAssistantManager.cancel()`, leaving `MediaRecorder` active.
10. **Non-persisting Settings dialogs, dead controls, and missing Health Connect / Usage Stats permissions**
    - `localMemories` and `localDevices` in [MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L168-L176) are Activity-only `mutableStateListOf` lists with no Room or backend persistence; `hubIp` is never populated from `DiscoveryManager.getResolvedHubIp()`; `"Start Focus"` / `"Reduce Interrupt"` only show Toasts; `"Prioritize Automatically"` is immediately overwritten by timestamp sorting in [MainScreens.kt](../../src/android/app/src/main/java/com/friday/node/MainScreens.kt#L181-L201).
    - No UI or manifest rationale (`ACTION_SHOW_PERMISSIONS_RATIONALE` / `VIEW_PERMISSION_USAGE`) requests Health Connect permissions ([HealthKitManager.kt](../../src/android/app/src/main/java/com/friday/node/utils/HealthKitManager.kt#L45-L51)), sampling is gated behind `"Location & Environment"` ([FRIDAYForegroundService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYForegroundService.kt#L204)), and `PACKAGE_USAGE_STATS` is never requested in onboarding or Settings.
11. **Incomplete Android state architecture & mismatched UI copy**
    - No `MainViewModel` exists; components still pass state via global `BroadcastReceiver` intents inside a 971-line `MainActivity.kt`. The `"Stress Analysis"` dialog ([MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L959-L962)) claims 3 signals while scorers use 4 (`screen_on_time`), and `ContextObjectBuilder.kt:28-30` docstring still references `typo_rate`.
12. **Extension Sense pane diverges from `CHANGES.md`**
    - `renderSensePane` ([content.js](../../src/laptop/content.js#L322-L415)) displays `Focus Efficiency` and `Active Task Pipeline` from [src/backend/main.py](../../src/backend/main.py#L760-L795), contradicting `CHANGES.md:93`.
13. **Dark mode contrast failures in `OnboardingScreen.kt`**
    - [OnboardingScreen.kt](../../src/android/app/src/main/java/com/friday/node/onboarding/ui/screens/OnboardingScreen.kt#L197) (`Color(0xFFF0F0F0)`), [lines 407-492](../../src/android/app/src/main/java/com/friday/node/onboarding/ui/screens/OnboardingScreen.kt#L407-L492) (`Color(0xFFF3F3F3)`), and [lines 288 & 647](../../src/android/app/src/main/java/com/friday/node/onboarding/ui/screens/OnboardingScreen.kt#L288) pair hardcoded light fills with theme-adaptive `FigmaTextPrimary` (`#F1F1F1` in dark mode) or `Color.White` icons on themed buttons.
14. **Heavy unused ML dependencies + untracked multi-GB artifacts**
    - [src/backend/requirements.txt](../../src/backend/requirements.txt#L5-L17) still pulls `torch==2.3.0`, `transformers`, `peft`, `optimum`, `onnxruntime`, `huggingface-hub`, `sentence-transformers==3.0.1`, and `chromadb==0.5.0`. `.gitignore` hides `src/backend/phi3-mini-onnx/` (still on disk) and `models/` without ignoring `.task` bundles.
15. **Unbounded lists & main-thread accessibility tree walks**
    - `findAccessibilityNodeInfosByText` walks the accessibility tree twice on the main thread every 5s ([FRIDAYAccessibilityService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYAccessibilityService.kt#L38-L45)); `attentionTasks`, `timelineEvents`, and `missedBuffer` grow without bounds.

---

## 3. Production Infrastructure, Release & Testing Gaps

1. **No CI/CD pipeline:** `.github/workflows/ci.yml` does not exist; backend tests, Android builds/lint/tests, and extension syntax checks are not enforced automatically.
2. **Weak and incomplete test suites:**
   - [test_audit_fixes.py](../../src/backend/test/test_audit_fixes.py#L173-L282) skips DB/orchestrator side-effect assertions on telemetry, mutates global `scoring_weights` without restoring it, uses a no-op `DummyChroma`, and omits `/ws/laptop`, `/api/status`, `/api/logs`, `/api/transcribe`, proxy headers on `DELETE /api/my-data`, `BurnoutAgent`, `NotifAgent`, and `MemoryAgent`.
   - [AuditFixesTest.kt](../../src/android/app/src/test/java/com/friday/node/AuditFixesTest.kt#L1-L54) checks only 3 cases and omits `CryptoUtils`, `RoomDatabase` (Welford/chunked delete), `LocalFallbackEngine.processOfflineContext`, OTP/PII redaction, URL sanitization, `BatteryOptimizer`, and `WebSocketManager`.
   - Zero end-to-end tests exercise Android -> Hub -> Chrome Extension or TLS/pairing flows.
3. **No Android release signing config:** [src/android/app/build.gradle.kts](../../src/android/app/build.gradle.kts#L28-L36) has no release `signingConfig` or verified ProGuard/R8 keep rules for OkHttp/AndroidKeyStore/Room/Health Connect.
4. **No secret lifecycle or device revocation UX:** No first-run pairing/token rotation flow, no real device revocation list, and `.friday_enc.key` / `FRIDAY_HMAC_SECRET` lack rotation/management tooling.
5. **No structured health probes / graceful shutdown cleanup for production deployment:** Backend lacks dependency readiness checks (Chroma/Ollama/whisper-cli availability reporting), rate limiting, and cancellation/draining of `_bg_tasks` on shutdown.

---

## 4. Nits & Dead Code

1. **Stuck `"No data"` telemetry fields:** `productivityPercentage`, `peakFocusTime`, `focusPercentage`, `confidencePercentage`, and `memoryMatchPercentage` in [MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L143-L148) / [MainScreens.kt](../../src/android/app/src/main/java/com/friday/node/MainScreens.kt#L664-L685) never update.
2. **Legacy Phi-3 / ONNX cleanup remnants:** [LocalFallbackEngine.kt](../../src/android/app/src/main/java/com/friday/node/utils/LocalFallbackEngine.kt#L16-L42), [MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L801-L806), [MainScreens.kt](../../src/android/app/src/main/java/com/friday/node/MainScreens.kt#L1171) (`"Trigger ONNX Fallback"`), and [build.gradle.kts](../../src/android/app/build.gradle.kts#L23-L25) (`abiFilters += listOf("arm64-v8a")`).
3. **Unreachable Android code:** `sensitiveApps` in [FRIDAYAccessibilityService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYAccessibilityService.kt#L18-L23) and `INACTIVITY_DIGEST_RESPONSE` / `digestReceiver` in [FRIDAYForegroundService.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYForegroundService.kt#L128-L135).
4. **Unguarded demo/sim endpoints:** `/api/handoff/simulate_disconnect` ([src/backend/main.py](../../src/backend/main.py#L685-L739)) and `onSimulateJourney` ([MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L755-L768)) run without a `DEBUG` guard.
5. **Android notification title & timestamp bugs:** [FRIDAYNotificationListener.kt](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYNotificationListener.kt#L114) uses `getString("android.title")` instead of `getCharSequence`; [line 196](../../src/android/app/src/main/java/com/friday/node/service/FRIDAYNotificationListener.kt#L196) sends `timestamp` in seconds instead of ms.
6. **Android API hygiene:** [BatteryOptimizer.kt](../../src/android/app/src/main/java/com/friday/node/utils/BatteryOptimizer.kt#L44) omits `RECEIVER_NOT_EXPORTED` on Android 13+; [MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L423-L435) uses deprecated `onRequestPermissionsResult` and ignores request code `100`; notification listener checks ([MainActivity.kt](../../src/android/app/src/main/java/com/friday/node/MainActivity.kt#L523), [OnboardingPermissionHandler.kt](../../src/android/app/src/main/java/com/friday/node/permissions/OnboardingPermissionHandler.kt#L139)) use substring `contains(packageName)` instead of `ComponentName`.
7. **`DiscoveryManager` scope leak & `CrisisDetector` edge cases:** `DiscoveryManager.kt:99` never cancels `scope`; [CrisisDetector.kt](../../src/android/app/src/main/java/com/friday/node/utils/CrisisDetector.kt#L29-L42) optional `(?: in living| anymore)?` matches `"no point in arguing"`, and `java.net.URI` rejects valid HTTP URLs with spaces/brackets in query params.
8. **Unused extension keyframe CSS:** `@keyframes fridayHandoffSlideIn` in [styles.css](../../src/laptop/styles.css#L1044-L1053).
9. **Extension tab-switch / DOM / UI edge cases:** [content.js](../../src/laptop/content.js#L1120-L1138) does not re-emit `LAPTOP_PAGE_UPDATE` on tab switch; `initShadowDOM()` ([line 639](../../src/laptop/content.js#L639)) assumes non-null `document.body`; `line 536` leaves `href="#"` when `sanitizeHttpUrl` returns `null`; `line 972` claims `"Activating Interruption Shield"` without muting notifications.
10. **IPv4-mapped IPv6 loopback omission:** `_LOCAL_HOSTS` ([src/backend/main.py](../../src/backend/main.py#L53)) omits `::ffff:127.0.0.1`.
11. **Backend duplication / deferred imports / unclamped score:** `_ORIGIN_RE` and `CORSMiddleware` `allow_origin_regex` ([src/backend/main.py](../../src/backend/main.py#L61-L468)) duplicate the same regex; `import httpx` is deferred inside functions ([lines 881, 1488](../../src/backend/main.py#L881)); [burnout.py](../../src/backend/detection/burnout.py#L58-L188) reads unset fields and does not clamp `model_score` to `[0, 100]`.
12. **`.env.example` and `CHANGES.md` inaccuracies:** [src/backend/.env.example](../../src/backend/.env.example#L12-L15) still lists Ollama vars; [CHANGES.md](CHANGES.md#L111) misquotes `README.md` (`Llama 3.1 8B`, not Gemma 4).
13. **`README.md` and `.gitignore` hygiene:** [README.md](../../README.md#L1-L58) contains `"Intelliegence"`, a bare `https://huggingface.co/` link, and an unedited template placeholder; [.gitignore](../../.gitignore#L30-L102) duplicates `*.db-shm`, `*.db-wal`, `backend/whisper.cpp/build/`, and `.DS_Store`.

---

## 5. Recommended Production Remediation Order

1. **Choose the canonical architecture before refactoring:**
   - **Track A (Harden the current Hub + Android + Chrome app):** Keep Hub Ollama/Orchestrator/SQLite/Chroma, remove dead LoRA/ONNX/dialog stubs, fix auth/HMAC/TLS/WAL/crash bugs, fix Android foreground service + stress parity + UI persistence, fix Chrome Shadow DOM + MV3 + privacy filters, sync docs.
   - **Track B (Complete the `CHANGES.md` local-first architecture):** Move intelligence onto Android (MediaPipe Gemma + Kotlin rules), strip hub LLMs/`Orchestrator` decision routing, split `main.py`, implement QR+PIN ECDH pairing, migrate Android UI to `MainViewModel`.
2. **Fix P0 security, data-loss, and crash defects** (B2–B13).
3. **Fix state/routing/UX correctness** (Majors 1–15).
4. **Add automated CI, comprehensive unit/integration tests, release signing, and synced docs** (Section 3 + Nits 1–13).

## 6. Local-first ML (2026-12-05)

The phone now scores stress offline with an on-device logistic model. The model starts from weights fitted to the old rules and learns from the dashboard check-ins through online SGD. When the hub is connected, the phone uploads its labelled windows (`ML_SAMPLES_SYNC` / `ML_SAMPLES_ACK`). The hub retrains with numpy and sends a signed `MODEL_UPDATE`; the phone accepts it only if it is no worse on samples the hub did not train on. "Reset model" sends `ML_RESET`, and the hub deletes that phone's samples and models (`ML_RESET_ACK`). Every phone frame is signed with a `sig_ts` (hub clock, learned from `LAPTOP_STATUS`) and the hub rejects stale, future or repeated signatures. Design: `docs/superpowers/specs/2026-12-05-local-first-ml-design.md`.
