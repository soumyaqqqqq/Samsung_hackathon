# Stage 5 — Initial Zoom Out Review: `ISSUES.md`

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

## Part A — Zoom Out (simplicity and scope)

### ZO-1 🔴 Blocker — The document contradicts itself, so a reader cannot tell what is still open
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

### ZO-2 🔴 Blocker — The summary claims more is fixed than the code shows
- **Scope:** `ISSUES.md:9`, `ISSUES.md:13-16`
- **Still open or only partly fixed:**
  - **Major 1:** `_target_laptops` looks up the Android `session_id` in `laptop_connections` and broadcasts to every laptop (`orchestrator.py:52-56`).
  - **B2, mDNS trust:** the phone does not pin the hub's identity (`DiscoveryManager.kt:91`). The summary skips this part of B2.
  - **B1:** `CHANGES.md:5, 11, 24, 55` still describe the Gemma/MediaPipe local-first system.
  - **B6:** the "three independent scorers" problem is untouched. Only the threshold literals changed (see IC-2).
  - **§3 #2, #4, #5:** test coverage, secret rotation/revocation and health probes are missing from both the "done" list and the "remaining" list.
- **Fix:** Only mark an item Fixed when a named test or code location backs it, and list every remaining open item explicitly.

### ZO-3 🟡 Major — The root problem (three conflicting descriptions of the system) is still unresolved
- **Scope:** `ISSUES.md:20-27`, `33-36`, `182-184`; Nits 12–13
- **Problem:** README, CHANGES.md and the code each describe a different system. The summary implies Track A was chosen, but no decision is recorded, Track B is still offered (line 184), and CHANGES.md still claims Track B shipped.
- **Fix:** Add a decision record at the top. Remove Track B from §5, or mark it deferred and give the reason. Promote "rewrite CHANGES.md and README.md to match the code" from Nits 12–13 to a top blocker.

### ZO-4 🟡 Major — Contract bugs are listed one at a time instead of traced to their shared cause
- **Scope:** B2 (canonical JSON), B6 (units), B7 (nulls), Major 6 (`memory_alignment` default 50 vs 0), Major 7 (metadata location)
- **Problem:** All of these come from one gap: Android and the hub share no typed `ContextObject` contract. The B7 fix spreads `as_float`/`as_int` across about 10 modules. `validate_context_object` (`main.py:541-559`) only checks that keys exist, and pydantic, which FastAPI already ships, is not used.
- **Fix:** Name the root cause in the document. Define one pydantic model at the ingest boundary that handles units, defaults, null coercion and clamping, and pass agents typed data. Android mirrors the same spec.

### ZO-5 🟡 Major — The level of detail is too low to stay accurate
- **Scope:** sections 1–4 (for example lines 41-42, 64-65, 75-78, 126, 172)
- **Problem:** About 50 items are anchored to exact line ranges and literals. They went stale after one remediation pass, and the flat list hides which items matter most.
- **Fix:** Group items by component (Hub auth boundary, Android↔Hub contract, Android services, Extension, Docs/Release). Write one line per root cause and point to symbols, not line numbers.

### ZO-6 🟢 Nit, 🟡 if the target is a hackathon demo — The release target is never stated
- **Scope:** §3 #4-#5, the document title
- **Problem:** The repo is under `hackathons/` and the README is a pitch. Yet §3 asks for rotation tooling, revocation lists, readiness probes and rate limiting. Without a stated release target and threat model, these are speculative.
- **Fix:** State the target (a single-LAN demo or a distributed product). Defer §3 #4-#5 unless that target requires them.

### ZO-7 🟢 Nit — Smaller accuracy problems
- `ISSUES.md:132` uses an absolute `file:///home/nirvik/...` link, while every other link is relative.
- Major 6 bundles five separate defects, so they cannot be closed one at a time.

**Limits of this review:** the reviewer did not check B9–B13, Majors 3–5 and 7–13, or most Nits against the code item by item.

---

## Part B — Inventive Catalyst (Mode: REVIEW)

False compromises were found. Full text follows.


### IC-1 (Major): Track A / Track B is a false either/or
- **Scope:** `ISSUES.md:182-184`
- **Problem:** Each track bundles three independent decisions: (a) where inference runs (hub Ollama vs on-device Gemma), (b) device trust (HMAC over `ws://` vs QR+PIN ECDH pairing), (c) code structure (monolithic `main.py` / 971-line `MainActivity` vs split routes + `MainViewModel`). Picking Track A gives up (b) and (c), which the document itself lists as gaps (`ISSUES.md:157`, `ISSUES.md:137`). Only (a) is a real fork.
- **Resolution (Segmentation + Intermediary):** Make pairing, the route split and `MainViewModel` architecture-neutral workstreams. Put inference behind one scoring/decision interface so hub or on-device engines are a deployment choice.
- **Secondary liabilities:** versioned interface contract; two inference paths to test; extra indirection.

### IC-2 (Major): "Unified" stress thresholds are hand-synced literals that already drifted
- **Scope:** B6 (`ISSUES.md:62-65`) vs Track A claim (`ISSUES.md:12`)
- **Evidence:** `MainScreens.kt:585` (`>= 70` "High Arousal"), `MainScreens.kt:878` (`> 65`), `MainScreens.kt:1410` (`> 75` / `> 45`), `content.js:331` (`>= 70` "High Load") vs `content.js:959` (`>= 65` Shield), hub 65 (`orchestrator.py:216`, `wellbeing.py:101,114`), Android 75/50 (`FRIDAYForegroundService.kt:280-299`, `LocalFallbackEngine.kt:169-170`).
- **Resolution (Extraction + Beforehand Cushioning):** One versioned scoring spec with named bands. The authoritative scorer emits `stress_band` + `score_source`; clients render bands instead of comparing raw numbers. `LocalFallbackEngine` becomes a labeled offline fallback (`score_source=local`), not a peer scorer.
- **Secondary liabilities:** spec versioning/migration; visible labeling of offline scores; one more artifact to sync.

### IC-3 (Major): B2 marked fixed while confidentiality and hub identity were traded away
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

### IC-4 (Major): "Resolved" summary and "open" inventory coexist with no per-item status
- **Scope:** `ISSUES.md:7-16` vs `ISSUES.md:20-27, 31-187`
- **Evidence:** Line 9 says all Blockers are addressed. Lines 22 and 27 say the codebase still needs them resolved, and line 185 still orders "Fix P0 (B2–B13)". B1 cannot be resolved without a docs sync, which the summary does not list. IC-2 shows at least one "fixed" claim fails in code.
- **Resolution (Self-Service):** Give each issue a status field (Open / Fixed / Verified) plus an evidence pointer. Back each "Verified" item with a regression test.
- **Secondary liabilities:** upkeep; the status column goes stale unless CI enforces the test links.

### IC-5 (Nit): Foreground-service start commands used as an event bus
- **Scope:** B8 (`ISSUES.md:73-78`), Major 11 (`ISSUES.md:137`)
- **Evidence:** `FRIDAYNotificationListener.kt:187` (`startForegroundService` on each notification); `TRIGGER_CONTEXT_PUSH` broadcasts at `FRIDAYAccessibilityService.kt:63,206,239,249,273`.
- **Resolution (Intermediary):** An in-process `SharedFlow` or bound-service channel. Keep `onStartCommand` for real lifecycle starts only; debounce in the subscriber.
- **Secondary liabilities:** assumes a single process; needs buffering while the service is down; harder to trace.

---

## Cross-reviewer overlap
| Theme | Zoom Out | Catalyst |
|---|---|---|
| "Fixed" summary vs "open" body | ZO-1, ZO-2 | IC-4 |
| Architecture decision not recorded / false fork | ZO-3 | IC-1 |
| Shared contract and spec missing (units, thresholds, nulls) | ZO-4 | IC-2 |
| B2 overstated (mDNS trust, default secret) | ZO-2 | IC-3 |
