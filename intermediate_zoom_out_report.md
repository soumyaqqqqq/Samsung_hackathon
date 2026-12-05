# Stage 8: Intermediate Zoom Out Review of `ISSUES.md`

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

## Part 1: Are the proposed fixes the right size?

### Keep
| ID | Sev | Proposal | Ruling |
|---|---|---|---|
| R-1 | 🟢 | Show a status for each item (ZO-1, IC-4, C-1, CR-1) | **Keep, in the lightest form.** The body lists only open items. Fixed items go in one short "Resolved" table, each with one pointer: a symbol plus a test name. Use three statuses: Open, Fixed, Accepted for demo. **Do not add** commit or PR references: the fixes are uncommitted, so those references would not exist. **Do not add** a "CI enforces test links" rule. |
| R-3 | 🟢 | Record the architecture decision (ZO-3, C-2) | **Keep, at three lines:** Track A was chosen; Track B is deferred; `CHANGES.md` describes an unmerged branch. |
| R-7 | 🟢 | Make the hub fail closed (CR-6) | **Keep, but only for the hub secret.** Refuse non-loopback authentication while `HMAC_SECRET` is still the default (`config.py:50-52`), and default `ENFORCE_HMAC` to on (`config.py:53`). For a sideloaded demo, a note that the APK is debug-signed is enough; there is no need to fail the build. The open `FRIDAY_EXTENSION_ID` fallback (`config.py:61-65`) is an accepted risk, because only loopback clients can reach `/ws/laptop`. |
| R-6 | 🔴 | Let the Android app receive the HMAC secret (CR-2) | **This is a real gap with a small fix.** Add a "Hub secret" field in Settings that calls the existing `CryptoUtils.setHubHmacSecret` (`CryptoUtils.kt:111`), or set the secret through a Gradle `BuildConfig` field. That is about 20 lines. |

### Too much for this project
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

## Part 2: The smallest set of changes that makes the inventory accurate and the demo safe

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

## Part 3: Where later findings contradict Stage 5

| ID | Sev | Finding |
|---|---|---|
| X-1 | 🟡 | **ZO-3 overstates the problem.** README now matches the code (`README.md:14,18,31`); only `CHANGES.md` is wrong. B1 therefore comes down to adding the banner in S-6, and the Executive Summary (`ISSUES.md:22-25`) is out of date. |
| X-2 | 🟡 | **Stage 5 contradicts itself.** ZO-6 calls pairing and rotation speculative, while IC-3 recommends QR pairing. The ruling follows ZO-6, plus the small Settings-field fix in R-6. |
| X-3 | 🟢 | ZO-5 asks for a shorter document, while C-4 (glossary) and CR-5 (spec sections) would make it longer. ZO-5 wins. |
| X-4 | 🟢 | Nit 3 is a false positive: `sensitiveApps` is used at `FRIDAYAccessibilityService.kt:37,85` (confirmed). CR-4 and style-1-1 listed it as open by mistake. |
| X-5 | 🟢 | The Stage 7 header overstated which findings were new (see the correction above). |
| X-6 | 🟢 | ZO-4 (pydantic) is downgraded from a fix-now item to a deferred one (see R-4). |

No later stage contradicts ZO-1 or ZO-2. CR-1 and CR-4 add more confirmed fixes to them: the new crisis phrases in B13 and the extension heartbeat in Major 3.
