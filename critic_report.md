# Stage 7 — Critic Review: `ISSUES.md` (FeatureRange, lines 1–179)

- **Reviewers:** `egm-design` and `egm-structural` (both against the feature-spec standard) and `egm-style`. Each ran in a fresh context with the 43 linked files as baseline.
- **Round:** 1, single pass. Every reviewer completed; none failed.
- **Verdict:** **Not ready.** There are 5 unique Blockers after deduplication. Two of them are **new code-level security gaps** that earlier stages did not report.

The main session checked the new security findings against the code:
- `setHubHmacSecret` is defined at `CryptoUtils.kt:111` and called nowhere.
- `network_security_config.xml:4` sets `<base-config cleartextTrafficPermitted="true">`, which allows cleartext traffic to every destination.
- `build.gradle.kts:40` falls back to the debug signing key.
- Correction to the reviewer: `src/backend/.env` exists only on this machine and is **not** committed. It still sets `ENFORCE_HMAC=false`.

---

## Consolidated findings (deduplicated)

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

## Raw reviewer reports

### egm-design
- 🔴 D-1: summary vs body contradiction, with code evidence → CR-1
- 🔴 D-2: the Android HMAC secret cannot be provisioned → CR-2
- 🔴 D-3: cleartext and unauthenticated mDNS are not fixed → CR-3
- 🟡 D-M1: release settings fail open → CR-6
- 🟡 D-M2: no evidence for the Track A claims → CR-4
- 🟡 D-M3: no goals, alternatives or residual risks → CR-5
- 🟡 D-M4: B1 unresolved → CR-7
- 🟢 D-N1 → CR-14; D-N2 → CR-16; D-N3 → CR-15; D-N4 (B5 already fixed) → CR-1

## egm-structural (standard: feature-spec-standard; 2 Blockers, 5 Majors, 6 Nits)

### structural-1-1 🔴 No status per item, so the summary and the body contradict each other
- **Lines:** 7–16 vs 20–176
- **Spot checks showing the body is out of date:**
  - Line 39: `AndroidManifest.xml:32` now sets `networkSecurityConfig`.
  - Lines 34 and 151: `ci.yml` exists.
  - Line 173: `main.py:54` already has `::ffff:127.0.0.1`.
  - Line 50: `_is_allowed_ws_origin` is now at `main.py:101`.
- **Fix:** Give each item a status, a commit or PR reference, and a verification note. Alternatively, move fixed items to a "Resolved" section.

### structural-1-2 🔴 The sections required by the standard are missing, and the standard does not fit this document
- **Missing:** Problem Statement, Goals/Non-Goals, Proposed Architecture, Alternatives Considered (missing it is a hard fail), and Risks & Mitigations.
- **Note:** This is an issue inventory, not a feature spec. Either use a standard written for audits or issue inventories, or accept that it will never pass this one. The only discussion of alternatives (Track A vs Track B) is outside the reviewed range and gives no reason for rejecting either track.

### structural-1-3 🟡 "Track A" is never defined in the reviewed range (lines 7, 9, 12)
- It is only defined at line 183.

### structural-1-4 🟡 The section order is backwards (lines 7–18 vs 20–27)
- The status summary comes before the Executive Summary, which then describes the repository as it was before the fixes.

### structural-1-5 🟡 The sections use different ID schemes
- Blockers use H3 headings with IDs.
- Majors are numbered list items with no ID and no anchor.
- §3 and §4 both restart at 1.
- **Fix:** Use one scheme throughout: B#, M#, R#, N#, each at the same heading level.

### structural-1-6 🟡 §3 has no severity, and line 27 makes every severity level a release blocker (lines 27, 149–158)

### structural-1-7 🟡 Line links point into a working tree that keeps changing
- Line 3 says "a1ada29 + working-tree changes". The `main.py` L83–86 link is already wrong.
- **Fix:** Pin links to a commit, or refresh them after the fixes.

### structural-1-8 🟢 File references are written in five different ways
- Lines 65, 120, 122, 137, 139, 170, 172.

### structural-1-9 🟢 Absolute `file:///` link (line 132)

### structural-1-10 🟢 Some links cover only one of the places their text names
- Line 141 ("288 & 647") goes only to `#L288`.
- Line 174 ("881, 1488") goes only to `#L881`, and `#L61-L468` spans about 400 lines.

### structural-1-11 🟢 Local absolute path and username at line 3

### structural-1-12 🟢 Duplicate items
- Nit 4 overlaps B4 and conflicts with line 10.
- Nit 10 repeats a fix already listed on line 10.
- Major 14 and line 15 both cover `phi3-mini-onnx/`.

### structural-1-13 🟢 Summary bullets are too long and mix finished work with pending work (lines 10–16)
- **Fix:** Give the remaining steps their own H2.

## egm-style (persona rules; 2 Blockers, 5 Majors, 5 Nits)

### style-1-1 🔴 Summary and issue sections contradict each other (lines 9, 22-27, 31-176)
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

### style-1-2 🔴 Blanket "addressed" claim without verification (line 9; CALIBRATE)
- **Problem:** The claim conflicts with the document itself. Line 16 says physical-device QA is still pending, and line 155 says there are no end-to-end tests. Nit 3 is still present in code. B1, Major 1, Major 11 and Major 15 have no matching remediation text.
- **Fix:** Replace the blanket sentence with a status for each item, plus an explicit "Still open: B1, M1, M11, M15, Nit 3".

### style-1-3 🟡 Summary bullets are too dense to read (lines 10-12)
- **Problem:** Each bullet chains 8–12 changes into a sentence of about 100 words, with no B/M IDs.
- **Fix:** A table with the columns Issue | Change | File | Verified by.

### style-1-4 🟡 Overclaiming verbs (lines 11-12; CALIBRATE)
- **Examples:** "eliminated … crashes", "migrated … cleanly", "heavy".
- **Fix:** Describe the mechanism and its scope instead, for example "replaced direct `dict.get` numeric reads with `as_float`/`as_int` at the call sites listed in B7".

### style-1-5 🟡 Section 1 heading still says "Must Fix Before Any Release" (line 31)
- **Problem:** The heading contradicts line 9. "P0" (line 185) and "Blocker" are also used for the same category.
- **Fix:** Use one name for the category, and add "(Resolved in Track A)" if you choose Option A.

### style-1-6 🟡 Unmeasured or emotive wording (lines 25, 41, 85)
- **Examples:** "100%", "Traps Users", "stitched in".
- **Fix:**
  - Line 41: "the hub rejects every Android `ContextObject`".
  - Line 85: "Cannot Advance with Default-Off Modules; Permission Intents Stack".

### style-1-7 🟡 The three-versions statement may be out of date (lines 22-25; CALIBRATE)
- **Problem:** The "1,674 lines" figure and the list of missing files are not tied to a commit.
- **Fix:** "At commit `a1ada29`, three incompatible descriptions existed…", or re-measure.

### style-1-8 🟢 Overlong title (line 1)
- **Problem:** "Complete" cannot be verified, and the title joins two purposes.
- **Fix:** "FRIDAY Audit Findings and Track A Status".

### style-1-9 🟢 Disk-space cleanup listed as a release step (line 15)
- **Fix:** Drop it, or move it to a "Local housekeeping" note.

### style-1-10 🟢 Inconsistent link formats
- **Problem:** Line 132 uses an absolute `file:///` link. Lines 65, 120, 122, 137, 139 and 170 use bare `file:NN` references where nearby items use links.

### style-1-11 🟢 Mixed spacing in units and arrows
- **Examples:** "60s" vs "10 MB", and "->" vs "–" (lines 10, 11, 75).

### style-1-12 🟢 "Hygiene Nits" (line 9) is a second name for section 4 "Nits & Dead Code"
