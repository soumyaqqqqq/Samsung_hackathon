# Stage 6 — Comprehension Test: `ISSUES.md`

- **Reviewer:** `egm-comprehension`, in a fresh context. It read only `ISSUES.md`, with no baseline files and no document standard.
- **FeatureRange:** lines 1–179
- **DetailedRange:** lines 180–188

## What this proposes (DetailedRange, lines 180–188)

The document recommends a remediation order:
1. Pick one canonical architecture. There are two options:
   - **Track A** hardens the current hub-centric design: a Python hub running Ollama, an Orchestrator, SQLite and Chroma, plus the Android app and the Chrome extension.
   - **Track B** finishes the local-first rewrite in CHANGES.md: on-device MediaPipe Gemma, Kotlin rules, QR+PIN ECDH pairing, `MainViewModel`, and a split `main.py`.
2. Fix the security, data-loss and crash blockers B2–B13.
3. Fix Majors 1–15.
4. Add CI, tests, release signing and docs, and fix the Nits.

Lines 3 and 7–16 suggest that Track A was chosen and has already been done. Section 5 does not say so and still presents the choice as open.

## How the existing system works, per this document (FeatureRange, lines 1–179)

FRIDAY has three parts:
- **Android app.** Collects phone signals: notifications, accessibility and app usage, typing cadence, and Health Connect data. It computes a local stress score and sends "ContextObjects" over WebSocket to a hub on the laptop. It finds the hub over mDNS.
- **Hub.** A FastAPI `main.py` that runs a chain of agents (Emotion, Burnout, Memory, Wellbeing, Decision). It stores data in SQLite and ChromaDB, calls local LLMs through Ollama, and handles voice through whisper.cpp.
- **Chrome MV3 extension.** Shows a sidebar, applies a "Focus Shield" desaturation, and offers "handoff" cards that resume a page or video moving between phone and laptop.

The document lists 13 blockers, 15 majors, 5 release gaps and 13 nits against this system. The top summary says all of them are fixed, but the body describes each one as a current defect.

---

## Findings

### C-1 🔴 Blocker — The reader cannot tell what state the code is in now
- **Scope:** lines 7–16 vs line 27, sections 1–4 and section 5
- **The contradiction:** line 9 says everything "has been addressed". Line 27 says everything still "requires resolving", and the body is in the present tense.
- **Contradicting pairs inside the document:**
  - §3 #1 says `ci.yml` does not exist, and §3 #3 says there is no signing config. Line 9 says CI/signing was addressed.
  - Line 12 says the PyTorch/ONNX loaders were removed. Major 14 says `requirements.txt` still pulls `torch`, `peft` and `onnxruntime`.
  - Major 11 (no `MainViewModel`) and B1 (files claimed by CHANGES.md are missing) belong to Track B. The document does not say how they count as "addressed" under Track A.
  - Line 12 says thresholds are "unified" at 65/75/50. B6 still lists a Chrome threshold of 70 and gives no status.
- **Fix:** Give each item a status (Fixed / Open / Won't fix under Track A), or label the inventory as the pre-remediation snapshot.

### C-2 🟡 Major — "Track A" is used about 175 lines before it is defined, and the decision is never recorded
- **Scope:** lines 3, 7, 9 vs lines 183–184
- **Fix:** Define both tracks at the top. State which one was chosen, why, and what happens to Track B and CHANGES.md.

### C-3 🟡 Major — The document does not say which revision its line numbers refer to
- **Scope:** every `#Lxx` link in sections 1–4
- **Problem:** Line 3 says the document was updated after the fixes, so the line references have probably moved.
- **Fix:** State the revision the line numbers refer to, or point to symbols instead of line numbers.

### C-4 🟡 Major — Project terms are never defined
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

### C-5 🟡 Major — The operational steps are not actionable
- **Scope:** lines 13–16
- **Problem:** `FRIDAY_KEYSTORE_PATH`, `FRIDAY_EXTENSION_ID` and `FRIDAY_HMAC_SECRET` first appear here. The document does not say which component reads each one, where the deployment `.env` lives, or what fails if they are missing. Setting up an "Ollama/whisper.cpp hub" has no steps or link.

### C-6 🟢 Nit — B1 is left out of "B2–B13" (line 185) without a reason

### C-7 🟢 Nit — "partial … edits stitched in" (line 25) is vague
- It does not say which edits, or how they relate to the Track A fixes.

### C-8 🟢 Nit — Absolute `file:///home/...` link at line 132
- Every other link is relative, so this one breaks for any other reader or machine.

### C-9 🟢 Nit — "P0" (line 185) is not mapped to the Blocker / Major / Nit scale

**Reviewer summary:** Every section could be paraphrased, so none is unreadable. C-1 is still a blocker, because the document's main question, which issues are still open, has no consistent answer.
