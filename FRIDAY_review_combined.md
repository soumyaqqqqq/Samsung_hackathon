# FRIDAY: Combined Review of `ISSUES.md` and the Codebase

- **Date:** 2026-12-05
- **Branch:** `fix/critical-bugs` (commit `a1ada29` plus uncommitted working-tree changes)
- **Method:** EGM interactive review, Stages 5–9. Each reviewer ran in a fresh context against the 43 workspace files linked from `ISSUES.md`. The main session re-checked every security finding against the code.

**Contents**
1. Summary
2. Prioritized action list
3. What is already fixed
4. Do not do
5. Project architecture (Mermaid)
6. Appendix A: Stage 5, Initial Zoom Out
7. Appendix B: Stage 6, Comprehension Test
8. Appendix C: Stage 7, Critic Review
9. Appendix D: Stage 8, Intermediate Zoom Out
10. Appendix E: Stage 9, Implementation Readiness

---

## 1. Summary

**Verdict:** `ISSUES.md` cannot be trusted as a release document in its current form, and the codebase has two security gaps that the document reports as fixed.

1. **The document contradicts itself.** Lines 7–16 say every Blocker, Major, CI and signing item is fixed. Sections 1–5 still describe all of them as open and cite line numbers from before the fixes. The code shows most of them are in fact fixed.
2. **The HMAC check does not work.** The Android app never calls `CryptoUtils.setHubHmacSecret`, so it always signs with the public default secret `friday-dev-secret-change-in-prod`. That leaves two bad outcomes:
   - Set a strong secret on the hub and every phone connection is rejected.
   - Keep the default and anyone can forge a signature.
3. **The hub is open to the whole LAN.**
   - The hub binds `0.0.0.0` and `ENFORCE_HMAC` defaults to `false`.
   - Cleartext traffic is allowed app-wide (`network_security_config.xml:4`).
   - The phone trusts any mDNS responder (`DiscoveryManager.kt:91`).
   - As a result, any device on the same Wi-Fi can reach `/ws/voice` and `/api/transcribe`, which return memories and logs, and `/ws/android`, which returns the laptop's current page and media.
4. **The architecture decision was never written down.** Track A is built and Track B was never started. Even so, §5 still offers the choice, and `CHANGES.md` still describes Track B as shipped.
5. **Section 5 is not an executable plan.** It lists work that is already done and has no file lists, acceptance criteria or verification commands.

**Scope ruling (Stage 8):** the target is assumed to be a single-user demo on trusted home Wi-Fi. On that basis, QR pairing and pinned TLS, a pydantic contract, a versioned scoring spec, a `SharedFlow` event bus, rotation and revocation tooling, a glossary, and feature-spec sections are all **deferred**. They cost more than they return for that target.

---

## 2. Prioritized action list

### 🔴 Blockers

| # | Action | Files | Verify | Source findings |
|---|---|---|---|---|
| A1 | Add a "Hub secret" field in Android Settings that calls the existing `CryptoUtils.setHubHmacSecret` | `CryptoUtils.kt:111`, `MainScreens.kt` / `MainActivity.kt` | Pair a device with a non-default secret; frames are accepted | CR-2, R-6, S-5, IR-3, cd-1 |
| A2 | Make the hub refuse non-loopback authentication while the secret is still the default, and default `ENFORCE_HMAC` to on. **Ship together with A1**, or every phone connection breaks. | `config.py:50-53`, `main.py:108-127, 998` | New test: default secret plus a non-loopback client returns 401/403; `python -m unittest discover -s src/backend/test -v` | IC-3, CR-6, R-7, S-4, IR-4, cd-3 |
| A3 | Remove `/home/nirvik/...` (line 3) and the `file:///` link (line 132) from `ISSUES.md`. `README.md:23` publishes the file. | `ISSUES.md` | `grep -n '/home/' ISSUES.md` returns nothing | S-1, C-8, structural-1-11 |
| A4 | Rewrite the top of `ISSUES.md`: one sentence on what FRIDAY is, a link to `project_architecture.md`, a three-line decision record (Track A chosen, Track B deferred), and the threat model ("single user, trusted home Wi-Fi") | `ISSUES.md:1-27` | A new reader can say what is open | ZO-1, ZO-3, C-1, C-2, CR-1, S-2 |
| A5 | Restructure `ISSUES.md`:<br>• The body lists **only open items**, grouped by component, with stable IDs (B#, M#, R#, N#) and symbol references instead of line numbers.<br>• Fixed items move to a single "Resolved" table, one evidence pointer each.<br>• Statuses: Open / Fixed / Accepted for demo. | `ISSUES.md` | Every item has a status | ZO-1/2/5, IC-4, structural-1-1/1-5, R-1, S-3 |
| A6 | Replace §5 with the open-work plan (Appendix E, "Proposed replacement for Section 5"), giving each step its files and verification command | `ISSUES.md:180-188` | Each step names a test or command | IR-1, IR-2, IR-5 |

### 🟡 Majors

| # | Action | Files | Source findings |
|---|---|---|---|
| A7 | Add a banner to `CHANGES.md`: "Describes the unmerged local-first branch; not the current code" | `CHANGES.md` | B1, CR-7, S-6, X-1 |
| A8 | Make the stress thresholds match (65 Shield / 75 Critical / 50 Elevated, with operators stated), or drop the "unified" claim | `content.js:331`, `MainScreens.kt:585, 878, 1410` | IC-2, R-5, S-7, CR-15 |
| A9 | Delete the LoRA/ONNX leftovers: `scripts/train_model.py`, `models/roberta-burnout-lora/`, and `MODEL_FILENAME` plus its loader in `LocalFallbackEngine.kt:22-35` | backend, Android | IR-11, cd-5 |
| A10 | Put `onSimulateJourney` behind `BuildConfig.DEBUG` | `MainActivity.kt:847-859` | IR-15, cd-10 |
| A11 | Release build: fail `assembleRelease` when `FRIDAY_KEYSTORE_PATH` is unset (or document that the demo APK is debug-signed); add ProGuard keep rules for Health Connect and AndroidKeyStore; add lint and `assembleRelease` to CI | `build.gradle.kts:40`, `proguard-rules.pro`, `.github/workflows/ci.yml` | CR-6, IR-12, cd-6/7 |
| A12 | Finish M10: stop gating Health Connect behind "Location & Environment", and launch the `PACKAGE_USAGE_STATS` intent from onboarding | `FRIDAYForegroundService.kt:219-221`, onboarding | IR-14, cd-9 |
| A13 | Add the missing tests: BurnoutAgent, NotifAgent, MemoryAgent, the `/api/transcribe` size limit, and Kotlin↔Python `canonicalJson` parity | `test_audit_fixes.py`, `AuditFixesTest.kt` | IR-16, IR-18 |
| A14 | Narrow M14 to the packages that were removed (Track A keeps `chromadb`) | `ISSUES.md:143` | IR-9 |
| A15 | Record as **Accepted for demo**:<br>• B2 remainder (cleartext `ws://`, mDNS trust)<br>• M1 broadcast fallback<br>• Unpinned `FRIDAY_EXTENSION_ID` (loopback only)<br>• §3.4 and §3.5<br>• End-to-end automation | `ISSUES.md` | IR-4, IR-13, R-7, R-8 |
| A16 | Run the manual device QA checklist on Android 13 and 14 (Health Connect, Accessibility, Notification Listener, voice, extension) | — | `ISSUES.md:16`, IR-5 |

### 🟢 Nits
- Use one file-reference style, and split links that point at several places (lines 141, 174).
- Fix the wording: "100%", "Traps Users", "stitched in", "eliminated", "cleanly", "Hygiene Nits", "P0", "Hub"/"hub", "Chrome app".
- Merge duplicates: N4 overlaps B4, N10 overlaps line 10, and M14 overlaps line 15. Move the disk cleanup (line 15) out of the release steps.
- Remove Nit 3 from the open list. `sensitiveApps` is used at `FRIDAYAccessibilityService.kt:37, 85`, so it is a false positive.
- `CryptoUtils.kt:148` formats numbers with `Number.toString()`, which can produce exponent notation (for example `1.0E10`) where Python's JSON does not. Covered by A13.

---

## 3. What is already fixed in the code (move to "Resolved")

| Item | Evidence |
|---|---|
| B3 | Auth, a 10 MB limit and a 60 s timeout on `/ws/voice` and `/api/transcribe`: `main.py:125-127, 1526-1538, 1787-1793` |
| B4 | Host check `main.py:84-90`; missing Origin rejected `main.py:103-104`; `drain_background_tasks` `orchestrator.py:42-50`; WAL TRUNCATE + VACUUM + key rotation `sqlite_store.py:594-615` |
| B5 | PBKDF2 fallback `CryptoUtils.kt:56, 92-95`; prefs migration `RoomDatabase.kt:116-125` |
| B6 (units) | Cadence is treated as milliseconds: `emotion.py:67-81` |
| B7 | `as_float`/`as_int` in `config.py:18-28`, used 46 times across 11 files |
| B8 | `isServiceStarted` guard: `FRIDAYForegroundService.kt:201` |
| B9 | `POST_NOTIFICATIONS` requested in onboarding: `OnboardingPermissionHandler.kt:46-47` |
| B12 | Host-style injection: `content.js:947-950` |
| B13 | New crisis phrases in `crisis.py:30-40` and `CrisisDetector.kt:29`; `BATCH_SUMMARY_REQUEST` handled at `main.py:1107-1114` |
| M2, M3, M4 | `main.py:1464-1474`; `background.js:95-105`; `content.js:1148-1154` |
| M8, M9, M14 | `DiscoveryManager.kt:64-73`; `MainActivity.kt:504, 758, 764`; `requirements.txt` |
| §3.1, §3.3 | `.github/workflows/ci.yml`; `build.gradle.kts:24-40` (still has the debug fallback, see A11) |
| N5, N6, N7, N10, N11 | `FRIDAYNotificationListener.kt:114`; `BatteryOptimizer.kt:45`; `DiscoveryManager.kt:126-130`; `main.py:54`; `main.py:20` |

## 4. Do not do

- **Do not "fix" M1 by returning `[]` from `_target_laptops`.** Android session IDs never match laptop IDs, so every handoff would break.
- **Do not add commit or PR references** to the status table yet. The fixes are uncommitted, so those references do not exist.
- **Do not build QR pairing or pinned TLS for the demo.** A1 + A2 closes the real gap for a trusted-LAN target.

---

## 5. Project Architecture


This file describes the code as it exists in the working tree (commit `a1ada29` plus uncommitted changes). It does not describe the README pitch or the `CHANGES.md` rewrite. Red nodes mark the areas covered by the `ISSUES.md` Blockers (B1–B13).

### 1. System topology

```mermaid
flowchart LR
    subgraph PHONE["Android node — com.friday.node"]
        direction TB
        UI["MainActivity + MainScreens<br/>Compose UI, ~970 lines"]
        ONB["Onboarding<br/>Screen / ViewModel / PermissionHandler"]
        FGS["FRIDAYForegroundService<br/>context push loop 30/60/120s"]
        NL["FRIDAYNotificationListener"]
        ACC["FRIDAYAccessibilityService<br/>page + media tracking"]
        COB["ContextObjectBuilder<br/>+ HMAC signing"]
        WSM["WebSocketManager<br/>OkHttp, offline cache flush"]
        VAM["VoiceAssistantManager<br/>MediaRecorder"]
        DM["DiscoveryManager<br/>mDNS _friday-hub._tcp"]
        LFE["LocalFallbackEngine<br/>Welford Z-score stress"]
        CD["CrisisDetector"]
        ROOM[("RoomDatabase<br/>friday_local.db<br/>CryptoUtils AES-GCM")]
        HK["HealthKitManager<br/>Health Connect"]
    end

    subgraph HUB["Python hub — FastAPI on 0.0.0.0:8000"]
        direction TB
        MAIN["main.py ~1,820 lines<br/>routes + WS handlers + ConnectionManager"]
        ORC["Orchestrator<br/>lazy agent chain + scoring"]
        SQL[("SQLiteStore<br/>Fernet-encrypted, WAL")]
        CHR[("ChromaStore<br/>memories")]
        CRS["crisis.py"]
        ZC["zeroconf announce<br/>discovery.py"]
    end

    subgraph EXT["Chrome MV3 extension — src/laptop"]
        BG["background.js<br/>service worker, alarms keepalive"]
        CS["content.js<br/>Shadow DOM sidebar, Focus Shield"]
    end

    subgraph EXTSVC["Local external processes"]
        OLL["Ollama<br/>llama3.1:8b / phi3:mini"]
        WHI["whisper.cpp CLI + ffmpeg"]
    end

    FGS --> COB --> WSM
    NL --> FGS
    ACC --> WSM
    UI --> VAM
    FGS --> LFE
    FGS --> HK
    LFE --> CD
    WSM <--> ROOM
    DM -- "resolved ip:port" --> WSM
    ZC -. "mDNS advert" .-> DM

    WSM <== "ws /ws/android<br/>ContextObject + X-Friday-Signature" ==> MAIN
    VAM <== "ws /ws/voice" ==> MAIN
    BG <== "ws /ws/laptop<br/>Origin pinned" ==> MAIN
    BG <-- "chrome.tabs.sendMessage" --> CS

    MAIN --> ORC
    MAIN --> SQL
    MAIN --> CHR
    MAIN --> CRS
    ORC --> SQL
    ORC --> CHR
    ORC --> OLL
    MAIN --> OLL
    MAIN --> WHI

    classDef blocker fill:#fde2e2,stroke:#c0392b,color:#000
    class MAIN,WSM,DM,COB,ROOM,FGS,ACC,ONB,CS,CRS,CD,LFE blocker
```

### 2. Hub HTTP and WebSocket surface (`src/backend/main.py`)

```mermaid
flowchart TB
    subgraph GUARDS["Request guards"]
        G1["_is_local_connection<br/>+ Host header check (B4)"]
        G2["_is_allowed_ws_origin<br/>pinned FRIDAY_EXTENSION_ID (B4)"]
        G3["HMAC verify<br/>before any handler (B2)"]
        G4["10 MB limit + 60 s timeout (B3)"]
        G5["DEBUG flag"]
    end

    H1["GET /health"]
    H2["GET /api/status"]
    H3["GET /api/logs"]
    H4["GET /api/my-data"]
    H5["DELETE /api/my-data<br/>cancel _bg_tasks, wipe Chroma,<br/>WAL TRUNCATE + VACUUM, rotate key"]
    H6["POST /api/onboarding/complete"]
    H7["POST /api/handoff/simulate_disconnect"]
    H8["GET /api/telemetry"]
    H9["POST /api/transcribe"]
    W1["WS /ws/android"]
    W2["WS /ws/laptop"]
    W3["WS /ws/voice"]

    G1 --> H2 & H3 & H4 & H5 & H6 & H8
    G1 --> G5 --> H7
    G1 --> G4 --> H9
    G3 --> W1
    G2 --> W2
    G3 --> G4 --> W3
```

### 3. Orchestrator agent chain (`validation/orchestrator.py`)

```mermaid
flowchart LR
    IN["ContextObject from Android<br/>sensor_data + user_state"] --> NULL["as_float / as_int<br/>null-safe coercion (B7)"]
    NULL --> DET{"condition detect<br/>notification_overload,<br/>stress ≥ 65, ..."}
    DET --> E["EmotionAgent<br/>typing_cadence ms curve (B6)"]
    E -- "stress_score propagated mid-chain" --> M["MemoryAgent<br/>Chroma query"]
    M --> T["TaskAgent"]
    T --> W["WellbeingAgent<br/>crisis check"]
    W --> D["DecisionAgent<br/>Ollama candidates"]
    D --> A["_assemble<br/>ScoringWeights pick best"]
    A --> OUT["FRIDAY_CARD / handoff<br/>to Android + laptops"]
    E -.-> B["BurnoutAgent"]
    E -.-> C["ContextAgent"]
    E -.-> N["NotifAgent"]
    A --> BG["_bg_tasks<br/>_store_memory → Chroma"]
```

### 4. Cross-device handoff flow

```mermaid
sequenceDiagram
    autonumber
    participant ACC as Android AccessibilityService
    participant WSM as WebSocketManager
    participant HUB as Hub main.py
    participant BG as Extension background.js
    participant CS as content.js tab

    ACC->>WSM: AMBIENT_CONTEXT_UPDATE (page / media, video_id)
    WSM->>HUB: /ws/android signed JSON
    HUB->>HUB: verify HMAC, store last_phone_page/media
    Note over HUB: Android disconnects
    HUB->>BG: PENDING_HANDOFF / PAGE_HANDOFF / MEDIA_HANDOFF
    BG->>CS: broadcast to tabs
    CS->>BG: HANDOFF_ITEM_RESTORED / DISMISSED / IGNORED
    BG->>HUB: forward → handoff_states RESOLVED
    CS->>BG: LAPTOP_PAGE_UPDATE (query stripped)
    BG->>HUB: /ws/laptop
    HUB->>WSM: SHOW_CONTINUITY / LAPTOP_STATUS
    WSM->>ACC: notification → HandoffNotificationReceiver
```

### 5. Stress scoring paths (B6: three scorers)

```mermaid
flowchart TB
    S1["Android LocalFallbackEngine<br/>Welford Z-score, offline"] --> T1{"≥75 Critical<br/>≥50 Elevated"}
    S2["Hub EmotionAgent<br/>overwrites incoming score"] --> T2{"≥65 Focus Shield"}
    S3["Hub BurnoutAgent<br/>reads fields Android never sends"] --> T3["model_score unclamped"]
    T1 --> UIX["Android notification + UI"]
    T2 --> SH["INTERRUPTION_SHIELD → extension"]
    SH --> CE{"content.js threshold"}
```

### 6. Critical change areas and their status

```mermaid
flowchart LR
    subgraph SEC["Security / privacy"]
        B2["B2 cleartext + mDNS + HMAC"]
        B3["B3 /ws/voice + /api/transcribe open"]
        B4["B4 DNS rebinding + erasure"]
    end
    subgraph DATA["Data integrity"]
        B5["B5 CryptoUtils key migration"]
        B7["B7 JSON null crashes"]
    end
    subgraph RT["Runtime / Android"]
        B8["B8 onStartCommand starvation"]
        B9["B9 POST_NOTIFICATIONS"]
        B10["B10 onboarding trap"]
        B11["B11 a11y 5 s throttle"]
    end
    subgraph LOGIC["Logic / safety"]
        B6["B6 split-brain stress"]
        B12["B12 Shadow DOM desaturation"]
        B13["B13 crisis regex gaps"]
    end
    B1["B1 three architectures<br/>README vs CHANGES vs code"] --> SEC & DATA & RT & LOGIC
    SEC & DATA & RT & LOGIC --> QA["Open: physical-device E2E QA,<br/>release keystore, .env secrets"]
```

---

## Appendix A: Stage 5, Initial Zoom Out


- **Target:** `ISSUES.md` (full file, 188 lines)
- **Baseline context:** the 43 workspace files linked from `ISSUES.md`
- **Reviewers:** `egm-zoom-out` (zoom-out standard) and `egm-inventive-catalyst` (Mode: REVIEW), each in a fresh context
- **Verdict:** **Fail.** The document cannot be used to make release decisions until it is restructured.

Checked again in the main session against the code:
- Both sides share the default secret `"friday-dev-secret-change-in-prod"` (`config.py:51`, `CryptoUtils.kt:33`).
- `ENFORCE_HMAC` defaults to `false` (`config.py:53`).
- `DiscoveryManager.kt:91` builds a `ws://` URL from any resolved mDNS service.
- `_target_laptops` still falls back to every laptop (`orchestrator.py:52-56`).
- There is no pydantic `BaseModel` in the backend.

---

### Part A — Zoom Out (simplicity and scope)

#### ZO-1 🔴 Blocker — The document contradicts itself, so a reader cannot tell what is still open
- **Scope:** `ISSUES.md:7-16` vs `ISSUES.md:20-188`
- **Problem:** The summary says that B1–B13, Majors 1–15, CI/signing and the Nits are fixed. The body describes every item as open, cites pre-fix line numbers, and line 27 still says the codebase "requires resolving all Blockers".
- **Items the code shows as fixed but the body still lists as open:**
  - B4 / Nit 10: `main.py:54`, `75-90`, `101-105`; `sqlite_store.py:611-612`; `orchestrator.py:42-50`
  - B5: `CryptoUtils.kt:30-32`, `55-57`, `92-95`
  - B6 cadence: `emotion.py:67-80`
  - B7: `config.py:18-28`
  - B8: `FRIDAYForegroundService.kt:201`
  - Major 2: `main.py:1464-1474`
  - Major 14: `requirements.txt`
  - §3 #1: `.github/workflows/ci.yml`
  - §3 #3: `build.gradle.kts:24-40`
  - Nit 4: `main.py:745`
- **Stale facts:** the document puts `_is_allowed_ws_origin` at L83-86, but it is now at `main.py:101`. It says `main.py` has 1,674 lines; it now has about 1,820.
- **Fix:** Replace sections 1–4 with a status table: ID | component | status (Open / Partly fixed / Fixed / Verified / Won't fix) | evidence (a symbol plus a test name). Move the original audit text to an appendix or leave it in git history.

#### ZO-2 🔴 Blocker — The summary claims more is fixed than the code shows
- **Scope:** `ISSUES.md:9`, `ISSUES.md:13-16`
- **Still open or only partly fixed:**
  - **Major 1:** `_target_laptops` looks up the Android `session_id` in `laptop_connections` and broadcasts to every laptop (`orchestrator.py:52-56`).
  - **B2, mDNS trust:** the phone does not pin the hub's identity (`DiscoveryManager.kt:91`). The summary skips this part of B2.
  - **B1:** `CHANGES.md:5, 11, 24, 55` still describe the Gemma/MediaPipe local-first system.
  - **B6:** the "three independent scorers" problem is untouched. Only the threshold literals changed (see IC-2).
  - **§3 #2, #4, #5:** test coverage, secret rotation/revocation and health probes are missing from both the "done" list and the "remaining" list.
- **Fix:** Only mark an item Fixed when a named test or code location backs it, and list every remaining open item explicitly.

#### ZO-3 🟡 Major — The root problem (three conflicting descriptions of the system) is still unresolved
- **Scope:** `ISSUES.md:20-27`, `33-36`, `182-184`; Nits 12–13
- **Problem:** README, CHANGES.md and the code each describe a different system. The summary implies Track A was chosen, but no decision is recorded, Track B is still offered (line 184), and CHANGES.md still claims Track B shipped.
- **Fix:** Add a decision record at the top. Remove Track B from §5, or mark it deferred and give the reason. Promote "rewrite CHANGES.md and README.md to match the code" from Nits 12–13 to a top blocker.

#### ZO-4 🟡 Major — Contract bugs are listed one at a time instead of traced to their shared cause
- **Scope:** B2 (canonical JSON), B6 (units), B7 (nulls), Major 6 (`memory_alignment` default 50 vs 0), Major 7 (metadata location)
- **Problem:** All of these come from one gap: Android and the hub share no typed `ContextObject` contract. The B7 fix spreads `as_float`/`as_int` across about 10 modules. `validate_context_object` (`main.py:541-559`) only checks that keys exist, and pydantic, which FastAPI already ships, is not used.
- **Fix:** Name the root cause in the document. Define one pydantic model at the ingest boundary that handles units, defaults, null coercion and clamping, and pass agents typed data. Android mirrors the same spec.

#### ZO-5 🟡 Major — The level of detail is too low to stay accurate
- **Scope:** sections 1–4 (for example lines 41-42, 64-65, 75-78, 126, 172)
- **Problem:** About 50 items are anchored to exact line ranges and literals. They went stale after one remediation pass, and the flat list hides which items matter most.
- **Fix:** Group items by component (Hub auth boundary, Android↔Hub contract, Android services, Extension, Docs/Release). Write one line per root cause and point to symbols, not line numbers.

#### ZO-6 🟢 Nit, 🟡 if the target is a hackathon demo — The release target is never stated
- **Scope:** §3 #4-#5, the document title
- **Problem:** The repo is under `hackathons/` and the README is a pitch. Yet §3 asks for rotation tooling, revocation lists, readiness probes and rate limiting. Without a stated release target and threat model, these are speculative.
- **Fix:** State the target (a single-LAN demo or a distributed product). Defer §3 #4-#5 unless that target requires them.

#### ZO-7 🟢 Nit — Smaller accuracy problems
- `ISSUES.md:132` uses an absolute `file:///home/nirvik/...` link, while every other link is relative.
- Major 6 bundles five separate defects, so they cannot be closed one at a time.

**Limits of this review:** the reviewer did not check B9–B13, Majors 3–5 and 7–13, or most Nits against the code item by item.

---

### Part B — Inventive Catalyst (Mode: REVIEW)

False compromises were found. Full text follows.


#### IC-1 (Major): Track A / Track B is a false either/or
- **Scope:** `ISSUES.md:182-184`
- **Problem:** Each track bundles three independent decisions: (a) where inference runs (hub Ollama vs on-device Gemma), (b) device trust (HMAC over `ws://` vs QR+PIN ECDH pairing), (c) code structure (monolithic `main.py` / 971-line `MainActivity` vs split routes + `MainViewModel`). Picking Track A gives up (b) and (c), which the document itself lists as gaps (`ISSUES.md:157`, `ISSUES.md:137`). Only (a) is a real fork.
- **Resolution (Segmentation + Intermediary):** Make pairing, the route split and `MainViewModel` architecture-neutral workstreams. Put inference behind one scoring/decision interface so hub or on-device engines are a deployment choice.
- **Secondary liabilities:** versioned interface contract; two inference paths to test; extra indirection.

#### IC-2 (Major): "Unified" stress thresholds are hand-synced literals that already drifted
- **Scope:** B6 (`ISSUES.md:62-65`) vs Track A claim (`ISSUES.md:12`)
- **Evidence:** `MainScreens.kt:585` (`>= 70` "High Arousal"), `MainScreens.kt:878` (`> 65`), `MainScreens.kt:1410` (`> 75` / `> 45`), `content.js:331` (`>= 70` "High Load") vs `content.js:959` (`>= 65` Shield), hub 65 (`orchestrator.py:216`, `wellbeing.py:101,114`), Android 75/50 (`FRIDAYForegroundService.kt:280-299`, `LocalFallbackEngine.kt:169-170`).
- **Resolution (Extraction + Beforehand Cushioning):** One versioned scoring spec with named bands. The authoritative scorer emits `stress_band` + `score_source`; clients render bands instead of comparing raw numbers. `LocalFallbackEngine` becomes a labeled offline fallback (`score_source=local`), not a peer scorer.
- **Secondary liabilities:** spec versioning/migration; visible labeling of offline scores; one more artifact to sync.

#### IC-3 (Major): B2 marked fixed while confidentiality and hub identity were traded away
- **Scope:** B2 (`ISSUES.md:38-42`), claim at `ISSUES.md:10`
- **Evidence:**
  - `network_security_config.xml:3` accepts authenticated `ws://`.
  - The handshake signs only `friday-auth:{ts}` (`main.py:122`) with a 300 s window (`main.py:120`), so a LAN sniffer can replay it.
  - Telemetry and audio stay readable in transit.
  - `DiscoveryManager.kt:91` still trusts any mDNS advert.
  - Both sides ship the same default secret, `"friday-dev-secret-change-in-prod"` (`CryptoUtils.kt:33`, `config.py:51`).
  - `ENFORCE_HMAC` still defaults to false (`config.py:53`).
- **Resolution (Preliminary Action):** One-time QR pairing. The hub issues a self-signed cert fingerprint plus a per-device secret; the phone pins it and uses `wss://`. mDNS becomes only an address hint. Refuse to start with the default secret.
- **Secondary liabilities:** extra pairing step; rotation/revocation tooling (`ISSUES.md:157`); re-pair on hub reinstall; matching trust path for the extension.

#### IC-4 (Major): "Resolved" summary and "open" inventory coexist with no per-item status
- **Scope:** `ISSUES.md:7-16` vs `ISSUES.md:20-27, 31-187`
- **Evidence:** Line 9 says all Blockers are addressed. Lines 22 and 27 say the codebase still needs them resolved, and line 185 still orders "Fix P0 (B2–B13)". B1 cannot be resolved without a docs sync, which the summary does not list. IC-2 shows at least one "fixed" claim fails in code.
- **Resolution (Self-Service):** Give each issue a status field (Open / Fixed / Verified) plus an evidence pointer. Back each "Verified" item with a regression test.
- **Secondary liabilities:** upkeep; the status column goes stale unless CI enforces the test links.

#### IC-5 (Nit): Foreground-service start commands used as an event bus
- **Scope:** B8 (`ISSUES.md:73-78`), Major 11 (`ISSUES.md:137`)
- **Evidence:** `FRIDAYNotificationListener.kt:187` (`startForegroundService` on each notification); `TRIGGER_CONTEXT_PUSH` broadcasts at `FRIDAYAccessibilityService.kt:63,206,239,249,273`.
- **Resolution (Intermediary):** An in-process `SharedFlow` or bound-service channel. Keep `onStartCommand` for real lifecycle starts only; debounce in the subscriber.
- **Secondary liabilities:** assumes a single process; needs buffering while the service is down; harder to trace.

---

### Cross-reviewer overlap
| Theme | Zoom Out | Catalyst |
|---|---|---|
| "Fixed" summary vs "open" body | ZO-1, ZO-2 | IC-4 |
| Architecture decision not recorded / false fork | ZO-3 | IC-1 |
| Shared contract and spec missing (units, thresholds, nulls) | ZO-4 | IC-2 |
| B2 overstated (mDNS trust, default secret) | ZO-2 | IC-3 |

---

## Appendix B: Stage 6, Comprehension Test


- **Reviewer:** `egm-comprehension`, in a fresh context. It read only `ISSUES.md`, with no baseline files and no document standard.
- **FeatureRange:** lines 1–179
- **DetailedRange:** lines 180–188

### What this proposes (DetailedRange, lines 180–188)

The document recommends a remediation order:
1. Pick one canonical architecture. There are two options:
   - **Track A** hardens the current hub-centric design: a Python hub running Ollama, an Orchestrator, SQLite and Chroma, plus the Android app and the Chrome extension.
   - **Track B** finishes the local-first rewrite in CHANGES.md: on-device MediaPipe Gemma, Kotlin rules, QR+PIN ECDH pairing, `MainViewModel`, and a split `main.py`.
2. Fix the security, data-loss and crash blockers B2–B13.
3. Fix Majors 1–15.
4. Add CI, tests, release signing and docs, and fix the Nits.

Lines 3 and 7–16 suggest that Track A was chosen and has already been done. Section 5 does not say so and still presents the choice as open.

### How the existing system works, per this document (FeatureRange, lines 1–179)

FRIDAY has three parts:
- **Android app.** Collects phone signals: notifications, accessibility and app usage, typing cadence, and Health Connect data. It computes a local stress score and sends "ContextObjects" over WebSocket to a hub on the laptop. It finds the hub over mDNS.
- **Hub.** A FastAPI `main.py` that runs a chain of agents (Emotion, Burnout, Memory, Wellbeing, Decision). It stores data in SQLite and ChromaDB, calls local LLMs through Ollama, and handles voice through whisper.cpp.
- **Chrome MV3 extension.** Shows a sidebar, applies a "Focus Shield" desaturation, and offers "handoff" cards that resume a page or video moving between phone and laptop.

The document lists 13 blockers, 15 majors, 5 release gaps and 13 nits against this system. The top summary says all of them are fixed, but the body describes each one as a current defect.

---

### Findings

#### C-1 🔴 Blocker — The reader cannot tell what state the code is in now
- **Scope:** lines 7–16 vs line 27, sections 1–4 and section 5
- **The contradiction:** line 9 says everything "has been addressed". Line 27 says everything still "requires resolving", and the body is in the present tense.
- **Contradicting pairs inside the document:**
  - §3 #1 says `ci.yml` does not exist, and §3 #3 says there is no signing config. Line 9 says CI/signing was addressed.
  - Line 12 says the PyTorch/ONNX loaders were removed. Major 14 says `requirements.txt` still pulls `torch`, `peft` and `onnxruntime`.
  - Major 11 (no `MainViewModel`) and B1 (files claimed by CHANGES.md are missing) belong to Track B. The document does not say how they count as "addressed" under Track A.
  - Line 12 says thresholds are "unified" at 65/75/50. B6 still lists a Chrome threshold of 70 and gives no status.
- **Fix:** Give each item a status (Fixed / Open / Won't fix under Track A), or label the inventory as the pre-remediation snapshot.

#### C-2 🟡 Major — "Track A" is used about 175 lines before it is defined, and the decision is never recorded
- **Scope:** lines 3, 7, 9 vs lines 183–184
- **Fix:** Define both tracks at the top. State which one was chosen, why, and what happens to Track B and CHANGES.md.

#### C-3 🟡 Major — The document does not say which revision its line numbers refer to
- **Scope:** every `#Lxx` link in sections 1–4
- **Problem:** Line 3 says the document was updated after the fixes, so the line references have probably moved.
- **Fix:** State the revision the line numbers refer to, or point to symbols instead of line numbers.

#### C-4 🟡 Major — Project terms are never defined
- **Undefined terms:**
  - "FRIDAY" itself: the document never says in one sentence what the product does.
  - "Hub".
  - "handoff", and `PAGE_HANDOFF` / `MEDIA_HANDOFF`.
  - "ContextObject".
  - "Ghost mode" (line 90).
  - "Focus Shield" and "Interruption Shield".
  - "Critical Overload" and "Elevated".
  - `FLOW_STATE` and "Optimal Flow".
  - "Sense pane" and "GRANT SENSES".
  - "FRIDAY Memories" and "Synced Devices".
  - `app_items` v3.
  - The agent chain and the Orchestrator's role.
- **Fix:** Add a short glossary, or link to `project_architecture.md`.

#### C-5 🟡 Major — The operational steps are not actionable
- **Scope:** lines 13–16
- **Problem:** `FRIDAY_KEYSTORE_PATH`, `FRIDAY_EXTENSION_ID` and `FRIDAY_HMAC_SECRET` first appear here. The document does not say which component reads each one, where the deployment `.env` lives, or what fails if they are missing. Setting up an "Ollama/whisper.cpp hub" has no steps or link.

#### C-6 🟢 Nit — B1 is left out of "B2–B13" (line 185) without a reason

#### C-7 🟢 Nit — "partial … edits stitched in" (line 25) is vague
- It does not say which edits, or how they relate to the Track A fixes.

#### C-8 🟢 Nit — Absolute `file:///home/...` link at line 132
- Every other link is relative, so this one breaks for any other reader or machine.

#### C-9 🟢 Nit — "P0" (line 185) is not mapped to the Blocker / Major / Nit scale

**Reviewer summary:** Every section could be paraphrased, so none is unreadable. C-1 is still a blocker, because the document's main question, which issues are still open, has no consistent answer.

---

## Appendix C: Stage 7, Critic Review


- **Reviewers:** `egm-design` and `egm-structural` (both against the feature-spec standard) and `egm-style`. Each ran in a fresh context with the 43 linked files as baseline.
- **Round:** 1, single pass. Every reviewer completed; none failed.
- **Verdict:** **Not ready.** There are 5 unique Blockers after deduplication. Two of them are **new code-level security gaps** that earlier stages did not report.

The main session checked the new security findings against the code:
- `setHubHmacSecret` is defined at `CryptoUtils.kt:111` and called nowhere.
- `network_security_config.xml:4` sets `<base-config cleartextTrafficPermitted="true">`, which allows cleartext traffic to every destination.
- `build.gradle.kts:40` falls back to the debug signing key.
- Correction to the reviewer: `src/backend/.env` exists only on this machine and is **not** committed. It still sets `ENFORCE_HMAC=false`.

---

### Consolidated findings (deduplicated)

| ID | Sev | Finding | Raised by |
|---|---|---|---|
| CR-1 | 🔴 | The "all fixed" summary (lines 7–16) contradicts the body (lines 20–176), which still lists every item as open with stale line anchors. Items the code shows as fixed: B4, B5, B13 crisis phrases (`CrisisDetector.kt:29`, `crisis.py:40`), Major 3 heartbeat (`background.js:95-105`), Major 14, §3 #1, §3 #3, Nit 10. README no longer mentions RoBERTa or Coqui (line 23). | design-1, structural-1-1, style-1-1 |
| CR-2 | 🔴 | **Android has no way to receive the HMAC secret.** `CryptoUtils.setHubHmacSecret` is never called, so the phone always signs with the public default `friday-dev-secret-change-in-prod` (`CryptoUtils.kt:33,105-108`). If an operator follows line 14 and sets a strong secret, every Android frame and every voice/transcribe call fails `verify_hmac` (`main.py:1054`, `108-127`). If they keep the default, the HMAC check protects nothing. | design-2 (verified) |
| CR-3 | 🔴 | **B2 is presented as fixed but is still open.** `network_security_config.xml:4` permits cleartext app-wide. `DiscoveryManager.kt:91` trusts any `_friday-hub._tcp` advert. Hub-to-phone `PAGE_HANDOFF`/`MEDIA_HANDOFF` messages are not signed, so a rogue hub on the LAN can still intercept data or inject URLs. | design-3 (verified); matches Stage 5 IC-3/ZO-2 |
| CR-4 | 🔴 | The line-9 "addressed" claim has no evidence: no commits, no test names, and no device QA (line 16). §3 #2 (weak tests) is unchanged. Still open: B1, Major 1, Major 11, Major 15, Nit 3 (`sensitiveApps` is still referenced at `FRIDAYAccessibilityService.kt:18,37,85`). | design-M2, style-1-2 |
| CR-5 | 🔴 / ⚪ | The sections required by the feature-spec standard are missing: Goals/Non-Goals, Alternatives Considered (missing it is a hard fail), Proposed Architecture, Risks. **This is a genre mismatch:** `ISSUES.md` is an issue inventory, not a spec. The part that does apply is that no Track A vs Track B decision record or threat model exists. | structural-1-2, design-M3 |
| CR-6 | 🟡 | Required release settings fail open: `ENFORCE_HMAC` defaults to `false` (`config.py:53`); the release build falls back to the debug key when `FRIDAY_KEYSTORE_PATH` is unset (`build.gradle.kts:40`); an unset `FRIDAY_EXTENSION_ID` allows any extension ID (`config.py:61-65`). Line 14 tells the operator to do none of this. | design-M1 |
| CR-7 | 🟡 | B1 is unresolved but counted as fixed. CHANGES.md still describes MediaPipe/Gemma. `routes_voice.py`, `pairing.py`, `study.py` and `MainViewModel.kt` are still missing. `.env.example:18` still lists the Ollama variables. | design-M4 |
| CR-8 | 🟡 | "Track A" is used at lines 7, 9 and 12 but only defined at line 183. The section order is backwards: the status summary comes before the problem statement, which describes the repository before the fixes. | structural-1-3, 1-4 |
| CR-9 | 🟡 | IDs are inconsistent. Blockers use B# headings, Majors are numbered list items, and §3 and §4 both restart at 1. §3 has no severity, and line 27 makes every severity level a release blocker. | structural-1-5, 1-6 |
| CR-10 | 🟡 | Line anchors point into a working tree that keeps changing ("a1ada29 + working-tree", line 3). `main.py` has grown to about 1,820 lines, so anchors such as L83–86, L936–1105 and L1394–1481 point at the wrong code. | structural-1-7, style-1-7 |
| CR-11 | 🟡 | The summary bullets (lines 10–12) run to about 100–150 words each, with no B/M IDs, and mix finished work with pending steps. | style-1-3, structural-1-13 |
| CR-12 | 🟡 | Overclaiming or emotive wording: "eliminated … crashes", "cleanly", "heavy", "100%", "Traps Users", "stitched in". | style-1-4, 1-6 |
| CR-13 | 🟡 | Section 1 heading "Must Fix Before Any Release" plus "P0" (line 185) give the same category two names. | style-1-5 |
| CR-14 | 🟢 | The "removed ONNX runtime" claim: `chromadb==0.5.0` still pulls in `onnxruntime` as a dependency. | design-N1 |
| CR-15 | 🟢 | Thresholds on line 12 give no `>` / `>=` operator, which was the original B6 complaint. | design-N3 |
| CR-16 | 🟢 | Absolute `file:///` link (line 132); local path and username exposed (line 3). | all three; structural-1-11 |
| CR-17 | 🟢 | Five different file-reference styles; links that cover only one of the places their text names (lines 141, 174). | structural-1-8, 1-10, style-1-10 |
| CR-18 | 🟢 | Duplicates: Nit 4 vs B4 / line 10; Nit 10 vs line 10; Major 14 vs line 15. | structural-1-12 |
| CR-19 | 🟢 | Title "Complete …" cannot be verified; disk cleanup (line 15) is not a release step; "Hygiene Nits" is a second name for §4; units and arrows are written inconsistently. | style-1-8, 1-9, 1-11, 1-12 |

---

### Raw reviewer reports

#### egm-design
- 🔴 D-1: summary vs body contradiction, with code evidence → CR-1
- 🔴 D-2: the Android HMAC secret cannot be provisioned → CR-2
- 🔴 D-3: cleartext and unauthenticated mDNS are not fixed → CR-3
- 🟡 D-M1: release settings fail open → CR-6
- 🟡 D-M2: no evidence for the Track A claims → CR-4
- 🟡 D-M3: no goals, alternatives or residual risks → CR-5
- 🟡 D-M4: B1 unresolved → CR-7
- 🟢 D-N1 → CR-14; D-N2 → CR-16; D-N3 → CR-15; D-N4 (B5 already fixed) → CR-1

### egm-structural (standard: feature-spec-standard; 2 Blockers, 5 Majors, 6 Nits)

#### structural-1-1 🔴 No status per item, so the summary and the body contradict each other
- **Lines:** 7–16 vs 20–176
- **Spot checks showing the body is out of date:**
  - Line 39: `AndroidManifest.xml:32` now sets `networkSecurityConfig`.
  - Lines 34 and 151: `ci.yml` exists.
  - Line 173: `main.py:54` already has `::ffff:127.0.0.1`.
  - Line 50: `_is_allowed_ws_origin` is now at `main.py:101`.
- **Fix:** Give each item a status, a commit or PR reference, and a verification note. Alternatively, move fixed items to a "Resolved" section.

#### structural-1-2 🔴 The sections required by the standard are missing, and the standard does not fit this document
- **Missing:** Problem Statement, Goals/Non-Goals, Proposed Architecture, Alternatives Considered (missing it is a hard fail), and Risks & Mitigations.
- **Note:** This is an issue inventory, not a feature spec. Either use a standard written for audits or issue inventories, or accept that it will never pass this one. The only discussion of alternatives (Track A vs Track B) is outside the reviewed range and gives no reason for rejecting either track.

#### structural-1-3 🟡 "Track A" is never defined in the reviewed range (lines 7, 9, 12)
- It is only defined at line 183.

#### structural-1-4 🟡 The section order is backwards (lines 7–18 vs 20–27)
- The status summary comes before the Executive Summary, which then describes the repository as it was before the fixes.

#### structural-1-5 🟡 The sections use different ID schemes
- Blockers use H3 headings with IDs.
- Majors are numbered list items with no ID and no anchor.
- §3 and §4 both restart at 1.
- **Fix:** Use one scheme throughout: B#, M#, R#, N#, each at the same heading level.

#### structural-1-6 🟡 §3 has no severity, and line 27 makes every severity level a release blocker (lines 27, 149–158)

#### structural-1-7 🟡 Line links point into a working tree that keeps changing
- Line 3 says "a1ada29 + working-tree changes". The `main.py` L83–86 link is already wrong.
- **Fix:** Pin links to a commit, or refresh them after the fixes.

#### structural-1-8 🟢 File references are written in five different ways
- Lines 65, 120, 122, 137, 139, 170, 172.

#### structural-1-9 🟢 Absolute `file:///` link (line 132)

#### structural-1-10 🟢 Some links cover only one of the places their text names
- Line 141 ("288 & 647") goes only to `#L288`.
- Line 174 ("881, 1488") goes only to `#L881`, and `#L61-L468` spans about 400 lines.

#### structural-1-11 🟢 Local absolute path and username at line 3

#### structural-1-12 🟢 Duplicate items
- Nit 4 overlaps B4 and conflicts with line 10.
- Nit 10 repeats a fix already listed on line 10.
- Major 14 and line 15 both cover `phi3-mini-onnx/`.

#### structural-1-13 🟢 Summary bullets are too long and mix finished work with pending work (lines 10–16)
- **Fix:** Give the remaining steps their own H2.

### egm-style (persona rules; 2 Blockers, 5 Majors, 5 Nits)

#### style-1-1 🔴 Summary and issue sections contradict each other (lines 9, 22-27, 31-176)
- **Problem:** Line 9 says everything was addressed, but the body is in the present tense and line 27 still says everything needs resolving.
- **The code agrees with the summary:**
  - `ci.yml` exists, yet lines 34 and 151 call it missing.
  - `signingConfigs` exists at `build.gradle.kts:24-40`, yet line 156 says there is none.
  - `::ffff:127.0.0.1` is at `main.py:54`, yet line 173 says it is missing.
  - `requirements.txt` has dropped torch, transformers, peft and onnxruntime, yet line 143 says it still pulls them.
  - `wal_checkpoint(TRUNCATE)` runs at `sqlite_store.py:611`, yet line 55 says it does not.
  - `network_security_config.xml` exists, and `FRIDAY_NGROK_URL` is gone from the Android sources (lines 39 and 128).
- **Stale anchors:** `ENFORCE_HMAC` handling now sits at `main.py:648, 998, 1046`.
- **Fix:** Choose one model:
  - Option A: rename the file to "Track A Audit Findings and Resolution Status", add a status marker to every item, and write the problems in the past tense.
  - Option B: keep only the items still open, for example Nit 3, where `sensitiveApps` is still referenced at `FRIDAYAccessibilityService.kt:18,37,85`.

#### style-1-2 🔴 Blanket "addressed" claim without verification (line 9; CALIBRATE)
- **Problem:** The claim conflicts with the document itself. Line 16 says physical-device QA is still pending, and line 155 says there are no end-to-end tests. Nit 3 is still present in code. B1, Major 1, Major 11 and Major 15 have no matching remediation text.
- **Fix:** Replace the blanket sentence with a status for each item, plus an explicit "Still open: B1, M1, M11, M15, Nit 3".

#### style-1-3 🟡 Summary bullets are too dense to read (lines 10-12)
- **Problem:** Each bullet chains 8–12 changes into a sentence of about 100 words, with no B/M IDs.
- **Fix:** A table with the columns Issue | Change | File | Verified by.

#### style-1-4 🟡 Overclaiming verbs (lines 11-12; CALIBRATE)
- **Examples:** "eliminated … crashes", "migrated … cleanly", "heavy".
- **Fix:** Describe the mechanism and its scope instead, for example "replaced direct `dict.get` numeric reads with `as_float`/`as_int` at the call sites listed in B7".

#### style-1-5 🟡 Section 1 heading still says "Must Fix Before Any Release" (line 31)
- **Problem:** The heading contradicts line 9. "P0" (line 185) and "Blocker" are also used for the same category.
- **Fix:** Use one name for the category, and add "(Resolved in Track A)" if you choose Option A.

#### style-1-6 🟡 Unmeasured or emotive wording (lines 25, 41, 85)
- **Examples:** "100%", "Traps Users", "stitched in".
- **Fix:**
  - Line 41: "the hub rejects every Android `ContextObject`".
  - Line 85: "Cannot Advance with Default-Off Modules; Permission Intents Stack".

#### style-1-7 🟡 The three-versions statement may be out of date (lines 22-25; CALIBRATE)
- **Problem:** The "1,674 lines" figure and the list of missing files are not tied to a commit.
- **Fix:** "At commit `a1ada29`, three incompatible descriptions existed…", or re-measure.

#### style-1-8 🟢 Overlong title (line 1)
- **Problem:** "Complete" cannot be verified, and the title joins two purposes.
- **Fix:** "FRIDAY Audit Findings and Track A Status".

#### style-1-9 🟢 Disk-space cleanup listed as a release step (line 15)
- **Fix:** Drop it, or move it to a "Local housekeeping" note.

#### style-1-10 🟢 Inconsistent link formats
- **Problem:** Line 132 uses an absolute `file:///` link. Lines 65, 120, 122, 137, 139 and 170 use bare `file:NN` references where nearby items use links.

#### style-1-11 🟢 Mixed spacing in units and arrows
- **Examples:** "60s" vs "10 MB", and "->" vs "–" (lines 10, 11, 75).

#### style-1-12 🟢 "Hygiene Nits" (line 9) is a second name for section 4 "Nits & Dead Code"

---

## Appendix D: Stage 8, Intermediate Zoom Out


- **Target:** the full `ISSUES.md`, unchanged since Stage 5.
- **Context:** the 43 linked files, plus `zoom_out_report.md`, `comprehension_report.md` and `critic_report.md`.
- **Reviewer:** `egm-zoom-out` (zoom-out standard), running in a fresh context.
- **Verdict:** **Fail.** The Stage 5 diagnosis still holds. Several fixes proposed in Stages 5–7 go beyond what a hackathon project running one demo on a trusted LAN needs. The fix that actually resolves the problem is smaller.

**Checked in the main session:**
- `README.md:23` links to `ISSUES.md`, so the local path in the document is public.
- The hub binds to `0.0.0.0` (`main.py:1816`).
- `sensitiveApps` is used at `FRIDAYAccessibilityService.kt:37`, so Nit 3 is a false positive.

**Correction to the Stage 7 report:** its header says two of its security findings are new. In fact CR-3 (cleartext traffic and trusting any mDNS announcement) and the `ENFORCE_HMAC` default were already raised in Stage 5 (ZO-2, IC-3). Only two Stage 7 findings are new:
- CR-2: the Android app has no way to set the HMAC secret.
- The fallback to the debug signing key at `build.gradle.kts:40`.

---

### Part 1: Are the proposed fixes the right size?

#### Keep
| ID | Sev | Proposal | Ruling |
|---|---|---|---|
| R-1 | 🟢 | Show a status for each item (ZO-1, IC-4, C-1, CR-1) | **Keep, in the lightest form.** The body lists only open items. Fixed items go in one short "Resolved" table, each with one pointer: a symbol plus a test name. Use three statuses: Open, Fixed, Accepted for demo. **Do not add** commit or PR references: the fixes are uncommitted, so those references would not exist. **Do not add** a "CI enforces test links" rule. |
| R-3 | 🟢 | Record the architecture decision (ZO-3, C-2) | **Keep, at three lines:** Track A was chosen; Track B is deferred; `CHANGES.md` describes an unmerged branch. |
| R-7 | 🟢 | Make the hub fail closed (CR-6) | **Keep, but only for the hub secret.** Refuse non-loopback authentication while `HMAC_SECRET` is still the default (`config.py:50-52`), and default `ENFORCE_HMAC` to on (`config.py:53`). For a sideloaded demo, a note that the APK is debug-signed is enough; there is no need to fail the build. The open `FRIDAY_EXTENSION_ID` fallback (`config.py:61-65`) is an accepted risk, because only loopback clients can reach `/ws/laptop`. |
| R-6 | 🔴 | Let the Android app receive the HMAC secret (CR-2) | **This is a real gap with a small fix.** Add a "Hub secret" field in Settings that calls the existing `CryptoUtils.setHubHmacSecret` (`CryptoUtils.kt:111`), or set the secret through a Gradle `BuildConfig` field. That is about 20 lines. |

#### Too much for this project
| ID | Sev | Proposal | Ruling |
|---|---|---|---|
| R-2 | 🟡 | Glossary of about 15 terms (C-4) | **Reject.** Add one sentence saying what FRIDAY is, plus a link to `docs/architecture.md` / `project_architecture.md`. |
| R-3b | 🟡 | Feature-spec sections: Goals, Alternatives, Risks (CR-5) | **Reject.** This is a genre mismatch: `ISSUES.md` is an issue list, not a feature spec. |
| R-3c | 🟡 | IC-1: put inference behind a strategy interface | **Reject.** It adds an abstraction for a need that does not exist yet. |
| R-4 | 🟡 | Pydantic `ContextObject` contract (ZO-4) | **Defer.** `as_float`/`as_int` already appear 46 times across 11 backend files, and the cadence-units fix has landed. Name the root cause in one line and leave the refactor for later. |
| R-5 | 🟡 | Versioned scoring spec with `stress_band` (IC-2) | **Defer.** Change the thresholds that drifted instead: `content.js:331` and `MainScreens.kt:585`, `:878`, `:1410`. Alternatively, drop the claim that the thresholds are "unified". |
| R-6b | 🟡 | QR pairing, pinned certificate, `wss://`, per-device keys (IC-3) | **Too much for a demo on a trusted LAN.** It also brings in rotation and revocation tooling (§3 #4). |
| R-8 | 🟡 | §3 #4 and #5 (rotation, revocation, readiness probes, rate limiting) and full end-to-end tests | **Mark as "Won't fix for demo".** Keep the manual device QA checklist (`ISSUES.md:16`). |
| R-9 | 🟢 | IC-5: `SharedFlow` event bus | **Defer.** The B8 symptom is already fixed (`FRIDAYForegroundService.kt:201`). |
| R-10 | 🟢 | Style fixes CR-11 to CR-19 | Rewriting the document removes most of them. No separate pass is needed. |

---

### Part 2: The smallest set of changes that makes the inventory accurate and the demo safe

| # | Sev | Where | Change |
|---|---|---|---|
| S-1 | 🔴 | Document | Remove `/home/nirvik/...` (`ISSUES.md:3`) and the `file:///` link (`ISSUES.md:132`). `README.md:23` publishes this file, so this is a privacy leak, not a nit. |
| S-2 | 🔴 | Document | Rewrite lines 1–27 and §5: one sentence on what FRIDAY is, plus a link; the three-line decision record; the target and threat model in one line ("single user, trusted home Wi-Fi, hub on the user's laptop"); and remove Track B from line 184. |
| S-3 | 🔴 | Document | The body lists **open items only**, grouped by component, citing symbols rather than line numbers. It must include:<br>• CR-2: the Android app cannot receive the secret.<br>• B2: cleartext traffic and trusting any mDNS announcement, marked *Accepted for trusted-LAN demo*.<br>• Major 1: `_target_laptops` sends to every laptop (`orchestrator.py:52-56`), marked *Accepted for single-user demo*. Do **not** "fix" this by returning `[]`: Android session IDs never match laptop IDs, so every handoff would break.<br>• The drifted thresholds.<br>• B1 / `CHANGES.md`.<br>• The weak test suites (§3 #2).<br>• Physical-device QA. |
| S-4 | 🔴 | Code: hub | Close the open-LAN default. The hub binds to `0.0.0.0` and the default secret is public. Two consequences:<br>• `_is_authorized_voice_conn` (`main.py:125-127`) accepts any LAN client signed with that default secret, which opens `/ws/voice` and `/api/transcribe`; these return memories and logs.<br>• With `ENFORCE_HMAC=false`, `/ws/android` (`main.py:998`, `1021-1030`) sends the current laptop page and media to any LAN client.<br>**Fix:** refuse non-loopback authentication while the secret is the default, and default `ENFORCE_HMAC` to on. |
| S-5 | 🔴 | Code: Android | Add a Settings field that calls `CryptoUtils.setHubHmacSecret`. **Without it, S-4 breaks every phone connection.** |
| S-6 | 🟡 | Docs | Add a banner at the top of `CHANGES.md`: "Describes the unmerged local-first branch; not the current code." |
| S-7 | 🟢 | Code | Make the stress thresholds match (`content.js:331`, `MainScreens.kt:585/878/1410`), or drop the "unified" claim. |

Everything else from Stages 5–7 can be deferred or marked *Won't fix for demo*.

---

### Part 3: Where later findings contradict Stage 5

| ID | Sev | Finding |
|---|---|---|
| X-1 | 🟡 | **ZO-3 overstates the problem.** README now matches the code (`README.md:14,18,31`); only `CHANGES.md` is wrong. B1 therefore comes down to adding the banner in S-6, and the Executive Summary (`ISSUES.md:22-25`) is out of date. |
| X-2 | 🟡 | **Stage 5 contradicts itself.** ZO-6 calls pairing and rotation speculative, while IC-3 recommends QR pairing. The ruling follows ZO-6, plus the small Settings-field fix in R-6. |
| X-3 | 🟢 | ZO-5 asks for a shorter document, while C-4 (glossary) and CR-5 (spec sections) would make it longer. ZO-5 wins. |
| X-4 | 🟢 | Nit 3 is a false positive: `sensitiveApps` is used at `FRIDAYAccessibilityService.kt:37,85` (confirmed). CR-4 and style-1-1 listed it as open by mistake. |
| X-5 | 🟢 | The Stage 7 header overstated which findings were new (see the correction above). |
| X-6 | 🟢 | ZO-4 (pydantic) is downgraded from a fix-now item to a deferred one (see R-4). |

No later stage contradicts ZO-1 or ZO-2. CR-1 and CR-4 add more confirmed fixes to them: the new crisis phrases in B13 and the extension heartbeat in Major 3.

---

## Appendix E: Stage 9, Implementation Readiness


- **Target:** `## 5. Recommended Production Remediation Order`.
- **Reviewers:** `egm-implementation-readiness` and `egm-codebase-details`, both against the implementation-readiness standard, plus `egm-style`. Each ran in a fresh context with the same baseline files as earlier stages.
- **Status:** all 3 reviewers completed; none failed.
- **Verdict:** **Not ready.** An engineer cannot carry out Section 5 without asking questions.
  - It orders work that is mostly finished.
  - It reopens an architecture decision that has already been made.
  - It has no file lists, no acceptance criteria and no verification commands.

**Checked against the code in the main session:**
- `setHubHmacSecret` is never called.
- `<base-config cleartextTrafficPermitted="true">`.
- Release builds fall back to the debug key (`build.gradle.kts:40`).
- `src/backend/scripts/train_model.py` and `src/backend/models/roberta-burnout-lora/` exist on disk. Neither is tracked by git.
- `LocalFallbackEngine.kt:22` still names `phi3_mini_int4.onnx`.
- `onSimulateJourney` has no `DEBUG` guard.
- `CryptoUtils.kt:148` writes numbers with `Number.toString()`.

---

### Consolidated findings

| ID | Sev | Finding | Raised by |
|---|---|---|---|
| IR-1 | 🔴 | **The plan is stale.** Steps 2–4 order work the code shows as done. Done: B3, B4, B5, B6 (units), B7, B8, B9, B12, B13, M2, M3, M4, M8, M9, M14, §3.1 CI, §3.3 signing, and Nits 5, 6, 7, 10 and 11. Section 5 never mentions the work that is actually left (lines 14–16). | ir-9-1, cd-6/7/"already done", style-9-1 |
| IR-2 | 🔴 | **Step 1 leaves an architecture decision open that has already been made** (Zero-Decision Rule). Track A is built. Track B was never started: no `MainViewModel.kt`, `LocalRules.kt`, `routes_voice.py` or `pairing.py`, and no MediaPipe. M11 is listed under both tracks. | ir-9-2, cd-4, cd-14 |
| IR-3 | 🔴 | **The B2/HMAC fix does not work in practice.** Android always signs with the public default secret because `setHubHmacSecret` is never called. The release steps (`ISSUES.md:14`, `.env.example:5-6`) therefore break every phone connection and every voice call, or leave the HMAC check protecting nothing. **Reuse** the existing `CryptoUtils.setHubHmacSecret` behind a Settings field or QR flow. Refuse to start with the default secret when HMAC is enforced. | cd-1 (confirms CR-2) |
| IR-4 | 🔴 | **B2 is still open:** cleartext is allowed app-wide (`network_security_config.xml:4`), and the phone trusts any mDNS responder (`DiscoveryManager.kt:83-91`). HMAC is symmetric and only checked on the hub, so the phone never verifies who is pushing `PAGE_HANDOFF` URLs to it. `ENFORCE_HMAC` defaults to off (`config.py:53`, `main.py:998`). The plan should record either the fix or an explicit "accepted for trusted LAN" decision. | cd-2, cd-3 (confirms CR-3, S-3) |
| IR-5 | 🔴 | **No step has acceptance criteria or verification commands.** The commands already exist in `ci.yml`: `python -m unittest discover -s src/backend/test -v`, `node --check src/laptop/*.js`, `./gradlew :app:testDebugUnitTest`. Tie each step to named tests and add a manual device QA checklist. | ir-9-3 |
| IR-6 | 🟡 | **Steps are not atomic.** There are no file lists and no build checkpoints. Step 2 alone covers 12 Blockers across three codebases. | ir-9-4 |
| IR-7 | 🟡 | **CI and tests are ordered last,** after the security fixes they should guard. Require a test with every fix. | ir-9-5 |
| IR-8 | 🟡 | **Related items are split across steps:** N10 and N4 belong with B4; M6 bullet 3 with B6; M7 with B5 (the same cache flush path). B1 has no owning step. | ir-9-6 |
| IR-9 | 🟡 | **Track A contradicts M14:** Track A keeps Chroma, while M14 removes `chromadb`. Narrow M14 to the packages already removed. | ir-9-7 |
| IR-10 | 🟡 | **Step 4 holds design work with no spec:** pairing/rotation/revocation (§3.4), probes/rate limits/draining (§3.5), N1 percentage formulas, "comprehensive tests". | ir-9-8 |
| IR-11 | 🟡 | **"Remove dead LoRA/ONNX" is only partly done.** Still present: `scripts/train_model.py` (imports `peft`, `torch`), `models/roberta-burnout-lora/`, and `LocalFallbackEngine.kt:22-23` (`MODEL_FILENAME`), which still points at the deleted asset. | cd-5, ir-9-9 |
| IR-12 | 🟡 | **Signing has gaps:** it falls back to the debug key without failing (`build.gradle.kts:40`). `proguard-rules.pro:1-10` has no keep rules for Health Connect or AndroidKeyStore, although the comment on line 5 claims it does. CI runs no lint, no `assembleRelease`/R8 and no end-to-end tests. | cd-6, cd-7 |
| IR-13 | 🟡 | **M1 is open, not done:** `_target_laptops` still broadcasts to every laptop (`orchestrator.py:52-56`). Decide whether that is intended for single-user use. Do not change it to return `[]`, which would break every handoff (Stage 8 S-3). | cd-8 |
| IR-14 | 🟡 | **M10 is only partly fixed.** Health Connect is still gated on "Location & Environment" (`FRIDAYForegroundService.kt:219-221`), and no `PACKAGE_USAGE_STATS` intent is ever launched. | cd-9 |
| IR-15 | 🟡 | **N4 is only partly fixed.** The hub endpoint is gated, but Android `onSimulateJourney` (`MainActivity.kt:847-859`) has no `BuildConfig.DEBUG` check. | cd-10 |
| IR-16 | 🟡 | **The §3.2 test list is stale.** Still missing: BurnoutAgent, NotifAgent and MemoryAgent tests, the `/api/transcribe` size limit, and a Kotlin↔Python `canonicalJson` parity test. | cd-11 |
| IR-17 | 🟡 | **Step labels do not match the items they cite.** Step 2's "security, data-loss and crash" does not describe B6/B9/B10/B12. Step 3's "state/routing/UX" leaves out M4/M6/M13/M14/M15. "P0" is undefined. | style-9-2, 9-3, ir-9-10 |
| IR-18 | 🟢 | **Canonical-JSON number formatting can differ between sides.** `CryptoUtils.kt:148` uses `Number.toString()`, which writes `1.0E10` where Python writes `10000000000.0`, so the HMAC fails for very large or very small floats. | cd-12 |
| IR-19 | 🟢 | Step 4 lists Nits 1–13 as if all were open; list only the open ones by ID. Major numbers have no stable IDs. | cd-13, ir-9-10 |
| IR-20 | 🟢 | Wording: vague verbs ("Harden", "Move intelligence"), an undefined "dialog stubs", long slash chains, "Hub"/"hub" and "Chrome app"/"Chrome extension" used interchangeably, and "Production" in the heading adds nothing. | style-9-5…9-9 |

---

### Proposed replacement for Section 5 (only the open work, combining Stages 5–9)

1. **Decision record:** Track A is canonical. Track B is deferred, and `CHANGES.md` describes an unmerged branch. The target is a single user on trusted home Wi-Fi.
2. **Hub secret (IR-3, IR-4):**
   - **Files:** `CryptoUtils.kt` (reuse `setHubHmacSecret`), a Settings field in `MainScreens.kt`/`MainActivity.kt`, `config.py`, and `main.py` startup.
   - **Change:** the hub refuses non-loopback authentication with the default secret, and `ENFORCE_HMAC` defaults to on.
   - **Verify with:**
     - the backend test suite, plus a new test that a default secret with a non-loopback client gets a 401/403;
     - a Kotlin↔Python canonical-JSON parity test (IR-18);
     - pairing on a real device.
3. **Leftover cleanup (IR-11, IR-15):**
   - Delete `scripts/train_model.py` and `models/roberta-burnout-lora/`.
   - Remove `MODEL_FILENAME` and its loader from `LocalFallbackEngine.kt`.
   - Put `onSimulateJourney` behind `BuildConfig.DEBUG`.
   - **Verify with:** `./gradlew :app:testDebugUnitTest` and `assembleRelease`.
4. **Thresholds (Stage 5 IC-2):** align `content.js:331` and `MainScreens.kt:585/878/1410` to 65/75/50, or drop the claim that they are "unified".
5. **Release build (IR-12):** fail `assembleRelease` when `FRIDAY_KEYSTORE_PATH` is unset (or document that demo builds are debug-signed). Add ProGuard keep rules. Add lint and `assembleRelease` to `ci.yml`.
6. **M10 remainder (IR-14):** ungate Health Connect, and add the `PACKAGE_USAGE_STATS` intent to onboarding.
7. **Tests (IR-16):** BurnoutAgent, NotifAgent, MemoryAgent, and the transcribe size limit.
8. **Accepted for the demo, not fixed:** cleartext ws:// and mDNS trust (B2 remainder), the M1 broadcast, §3.4/§3.5, and end-to-end automation.
9. **Manual QA:** run a device checklist on Android 13/14 (`ISSUES.md:16`).

---

### Raw reviewer findings

#### egm-implementation-readiness (implementation-readiness-standard; 3 Blockers, 5 Majors, 2 Nits)

**ir-9-1 🔴 The plan is out of date: steps 2–4 point at work that is already done** (lines 185–187 vs lines 9–12)

The code shows these items as fixed:

| Item | Evidence in the code |
|---|---|
| B2 | Network security config at `AndroidManifest.xml:32`; HMAC is checked before any handler runs at `main.py:998,1046` |
| B3 | `MAX_VOICE_AUDIO_BYTES` limit and a 60 s `wait_for` at `main.py:1526,1530`; size limit on `/api/transcribe` at `main.py:1787` |
| B4 | Host check at `main.py:76`; requests without an Origin are rejected at `main.py:103`; `EXTENSION_ID` at `config.py:54`; `wal_checkpoint(TRUNCATE)` and `VACUUM` at `sqlite_store.py:611-612` |
| B5 | PBKDF2 fallback at `CryptoUtils.kt:30,56,92` |
| B6 | Typing cadence measured in ms at `emotion.py:67-81` |
| B7 | `as_float` / `as_int` at `config.py:18,28` |
| B13 | New phrases at `crisis.py:30,32`, tested at `test_audit_fixes.py:57-59` |
| M10 | `app_items` at `RoomDatabase.kt:22` |
| §3.1 | `ci.yml` exists |
| §3.3 | Release signing config at `build.gradle.kts:24-40` |
| N10 | `main.py:54` |

Section 5 never mentions the work that is actually left (lines 14–16).

**Fix:** Rewrite Section 5 so it lists only what is left, and cite where each finished item was fixed.

**ir-9-2 🔴 Step 1 asks for an architecture decision that has already been made** (lines 182–184)
- This breaks the Zero-Decision Rule: a plan step should not leave a decision to the engineer.
- Track B is not built: `MainViewModel.kt` does not exist.
- Steps 2–4 never branch by track. Under Track B, B6 and B13 would change because their hub agents would be gone.

**Fix:** Write "Track A chosen". Delete Track B or move it to a separate future plan.

**ir-9-3 🔴 No step has acceptance criteria or a verification command** (lines 182–187)

The commands already exist in `.github/workflows/ci.yml:19,30-32,45`:
- `python -m unittest discover -s src/backend/test -v`
- `node --check src/laptop/{config,background,content}.js`
- `cd src/android && ./gradlew :app:testDebugUnitTest`

**Fix:** Attach these commands and named tests to each step (for example, the Host-header test at `test_audit_fixes.py:293`). Add a manual QA checklist for the items on line 16.

**ir-9-4 🟡 Steps are not atomic** (lines 185–187)
- They have no file lists and no build checkpoints.
- Step 2 alone bundles 12 Blockers spread across 3 codebases.

**ir-9-5 🟡 Tests and CI come last**
- CI and tests are step 4, after the security and data-loss fixes in steps 2–3, so those fixes have no regression check while they are made.

**Fix:** Set up CI first, or require every fix to ship with its own test.

**ir-9-6 🟡 Related items are split across different steps**

| Item | Belongs with | Problem |
|---|---|---|
| N10 (loopback) | B4 | Scheduled for step 4 instead of with B4 |
| N4 (simulate endpoint) | B4 | Scheduled for step 4 instead of with B4 |
| M6 bullet 3 (when the score is passed along) | B6 | Sits in a later step |
| M7 (cache metadata) | B5 (same flush path) | Should be fixed together |
| B1 | — | Excluded from step 2, and "sync docs" appears in both step 1 and step 4 |

**ir-9-7 🟡 Step 1 contradicts Major 14 on chromadb** (line 183 vs line 143)
- Track A says to keep Chroma, but M14 lists `chromadb==0.5.0` for removal.

**Fix:** Narrow M14 to the packages already removed.

**ir-9-8 🟡 Step 4 includes design work with no spec**
- §3.4: pairing, rotation and revocation.
- §3.5: readiness probes, rate limits and shutdown draining.
- N1: formulas for the percentages.
- "Comprehensive tests" and "synced docs" are not defined.

**Fix:** Write a spec for each, or move them to a design document.

**ir-9-9 🟢 `src/backend/models/roberta-burnout-lora/` is still on disk**
- The plan should say whether to delete it or add it to `.gitignore`.

**ir-9-10 🟢 "P0" is undefined, and "Majors 1–15" has no stable IDs**

#### egm-codebase-details (implementation-readiness-standard; 3 Blockers, 8 Majors, 3 Nits)
- **cd-1 🔴** HMAC does not work in practice: Android always uses the default secret (`CryptoUtils.kt:33,105-108,111`) → IR-3
- **cd-2 🔴** Cleartext is allowed app-wide and mDNS responders are not authenticated (`network_security_config.xml:4`, `DiscoveryManager.kt:83-91`) → IR-4
- **cd-3 🔴** `ENFORCE_HMAC` defaults to off (`config.py:53`, `main.py:998`) → IR-4
- **cd-4 🟡** Step 1 is out of date, and Track B was never started → IR-2
- **cd-5 🟡** LoRA/ONNX leftovers remain → IR-11
- **cd-6 🟡** CI exists but runs no lint, R8 or end-to-end tests → IR-1, IR-12
- **cd-7 🟡** Release builds fall back to the debug key; ProGuard keep rules are missing → IR-12
- **cd-8 🟡** M1 is still open → IR-13
- **cd-9 🟡** M10 is only partly fixed → IR-14
- **cd-10 🟡** N4 is only partly fixed (Android) → IR-15
- **cd-11 🟡** The §3.2 test list is out of date → IR-16
- **cd-12 🟢** Canonical-JSON number format → IR-18
- **cd-13 🟢** Nits 1–13 are not all open → IR-19
- **cd-14 🟢** M11 is owned by both tracks → IR-2
- **Already done:** B3, B4, B5, B6 (units), B7, B8, B9, B12, B13, M2, M3, M4, M8, M9, M14, and Nits 5, 6, 7, 10, 11. Evidence is listed in IR-1 and in the reviewer's file:line citations.

#### egm-style (persona audit vectors; 1 Blocker, 3 Majors, 5 Nits)

**style-9-1 🔴 Section 5 contradicts the status summary on line 9** (lines 180–187)
- **Problem:** Section 5 still says "choose the architecture" and "fix B2–B13 / M1–15 / §3 / Nits". Line 9 says that work is done.
- **Action:** CALIBRATE or RELOCATE.
- **Rewrite:** "## 5. Remediation Order (Historical). The team selected Track A and completed steps 1–4 … remaining steps are listed under 'Remaining Operational / Release Steps'. Track B remains unimplemented."

**style-9-2 🟡 Step 2 label does not match B2–B13** (line 185)
- **Problem:** B6 (score divergence), B9 (notification permission), B10 (onboarding) and B12 (CSS) are not security, data-loss or crash defects. "P0" is never defined.
- **Rewrite:** "Fix remaining Blockers (B2–B13; B1 is resolved by step 1)."

**style-9-3 🟡 Step 3 label does not match its items** (line 186)
- **Problem:** "state/routing/UX" leaves out M4 (privacy), M6 (event-loop blocking), M13 (contrast), M14 (dependencies) and M15 (performance).
- **Rewrite:** "Fix Major Issues 1–15 (Section 2)."

**style-9-4 🟡 Step 4 cannot be measured and groups unrelated work** (line 187)
- **Problem:** "Comprehensive tests" has no pass/fail criterion, "synced docs" repeats line 183, and infrastructure work is mixed with cosmetic Nits.
- **Fix:** Split into "Close production gaps (§3)" and "Clear Nits".

**style-9-5 🟢 Vague verbs** (lines 183–184)
- **Examples:** "Harden", "Move intelligence onto Android", "UI persistence", "privacy filters". The slash in "strip hub LLMs/`Orchestrator`" is ambiguous.

**style-9-6 🟢 "dialog stubs" is undefined** (line 183)
- **Problem:** It matches no item in Sections 1–4. Cite M14 or N2 instead.

**style-9-7 🟢 Long slash chains** (line 183)
- **Examples:** "Ollama/Orchestrator/SQLite/Chroma" and "auth/HMAC/TLS/WAL/crash bugs".

**style-9-8 🟢 Inconsistent capitalisation and naming**
- "Hub" and "hub" are both used, and "Chrome app" appears where the rest of the document says "Chrome extension".

**style-9-9 🟢 "Production" in the heading adds nothing** (line 180)
