# Stage 9 — Implementation Readiness Test: `ISSUES.md` DetailedRange (lines 180–188)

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

## Consolidated findings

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

## Proposed replacement for Section 5 (only the open work, combining Stages 5–9)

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

## Raw reviewer findings

### egm-implementation-readiness (implementation-readiness-standard; 3 Blockers, 5 Majors, 2 Nits)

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

### egm-codebase-details (implementation-readiness-standard; 3 Blockers, 8 Majors, 3 Nits)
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

### egm-style (persona audit vectors; 1 Blocker, 3 Majors, 5 Nits)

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
