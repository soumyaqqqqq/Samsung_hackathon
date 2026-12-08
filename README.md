# FRIDAY : An Ambient Intelligence

* **Problem Number** — 5
* **Problem Statement** — Designing Empathetic Intelligence User Experience for Everyday Life
* **Team name** — Team Stack Overflow
* **Team members** — Soumya Gupta, Nirvik Goswami
* **Institute** — Vellore Institute of Technology Chennai
* **Final Presentation** — https://drive.google.com/file/d/1SHavfFVWFOdMEpJ8ktXQreIBMSdtjZbs/view?usp=sharing
* **Demo Video** — https://www.youtube.com/watch?v=_jL1IqCfOOw
* **Setup & Reproducibility Video** — https://youtu.be/uFKSZyt4N3U

## Project Overview

**FRIDAY** is an ambient intelligence layer spanning Android, a local Python FastAPI Compute Hub, and a Chrome extension. It detects cognitive overload and stress signals in real time — and responds by reducing interruptions rather than adding another alert. When urgency scores fall below threshold, the hub enforces **empathetic silence**; when scores rise above threshold, FRIDAY surfaces focused cards or activates the browser Focus Shield.

### Key technical differentiator

Real-time behavioral scoring pairs an on-device Android statistical Welford baseline + rule evaluator (`LocalFallbackEngine`) with deterministic multi-agent orchestration on the user's local Compute Hub. Crisis language (`crisis.py` / `CrisisDetector.kt`) is intercepted deterministically before any LLM call and immediately surfaces Tele-MANAS `14416` / emergency `112`.

## Project Artefacts

* **Source Code** — [src/](./src/) — Android app (`src/android/`), FastAPI Compute Hub (`src/backend/`), Chrome Extension (`src/laptop/`)
* **Audit & Issue Tracker** — [docs/reviews/ISSUES.md](./docs/reviews/ISSUES.md)
* **Technical Documentation** — [docs/README.md](./docs/README.md)

### Models & Engines Used

| Component | Role |
|---|---|
| On-Device Welford + Heuristic Evaluator (`LocalFallbackEngine`) | Offline/low-latency Android cognitive load scoring and flow-state detection |
| Ollama (`llama3.1:8b` / `phi3:mini`, local LAN hub) | Empathetic text generation when stressed and local voice assistant replies |
| whisper.cpp (`whisper-cli`) | Local C++ voice transcription (`Audio` -> `text`) with immediate staging cleanup |
| ChromaDB | Local semantic workspace & episode memory store |

## Architecture

FRIDAY runs on the user's own hardware (Android device + local Wi-Fi/loopback Compute Hub + Chrome Extension). See [docs/architecture/project_architecture.md](./docs/architecture/project_architecture.md) for detailed sequence diagrams and security boundaries.

```mermaid
flowchart LR
    subgraph PHONE["Android Node (com.friday.node)"]
        direction TB
        UI["MainActivity + MainScreens<br/>Compose UI & Settings"]
        FGS["FRIDAYForegroundService<br/>30/60/120s context loop"]
        SENS["NotificationListener · AccessibilityService<br/>Privacy Guard & HealthKitManager"]
        COB["ContextObjectBuilder"]
        LFE["LocalFallbackEngine<br/>Welford baselines -> 14 features"]
        MLA["On-Device ML: StressModel + OnlineTrainer<br/>14->16->8->1 MLP + Rank-4 LoRA"]
        BRN["BurnoutLoraEngine (ONNX Runtime)<br/>RoBERTa-LoRA INT8"]
        CD["CrisisDetector"]
        CRY["CryptoUtils<br/>AES-256-GCM · HMAC-SHA256"]
        ROOM[("RoomDatabase + SharedPreferences<br/>Offline queue & ml_samples/models")]
        WSM["WebSocketManager + VoiceAssistant<br/>OkHttp + MediaRecorder"]
        DM["DiscoveryManager<br/>mDNS _friday-hub._tcp"]
    end

    SPEC[/"friday_model_spec.json<br/>features · bands · base MLP + LoRA"/]

    subgraph HUB["Local Compute Hub (FastAPI 0.0.0.0:8000)"]
        direction TB
        GATE{"Auth Gate<br/>Host · Origin · HMAC · default-secret check"}
        MAIN["main.py<br/>HTTP/WS routes · ConnectionManager"]
        ORC["Orchestrator<br/>Emotion · Memory · Context · Task<br/>Wellbeing · Burnout · Decision"]
        MLH["ml/ features · train · store<br/>NumPy LoRA backprop + ONNX hub sync"]
        CRS["crisis.py"]
        SQL[("SQLiteStore<br/>Fernet-encrypted · WAL")]
        CHR[("ChromaStore<br/>Semantic memory")]
        ZC["zeroconf"]
    end

    subgraph EXT["Chrome MV3 Extension (src/laptop)"]
        direction TB
        BG["background.js<br/>alarms keepalive · WS"]
        CS["content.js<br/>Shadow DOM · Focus Shield"]
    end

    subgraph LOCAL["Local Runtimes"]
        OLL["Ollama<br/>llama3.1:8b / phi3:mini"]
        WHI["whisper.cpp + ffmpeg"]
    end

    SENS --> FGS
    UI --> WSM
    FGS --> COB --> CRY --> WSM
    FGS --> LFE --> CD
    LFE --> MLA --> ROOM
    FGS --> BRN
    SPEC -. "bundled" .-> MLA
    SPEC -. "loaded" .-> MLH
    WSM <--> ROOM
    ZC -. "mDNS advert" .-> DM
    DM -- "ws://ip:port" --> WSM

    WSM == "WS /ws/android (HMAC)<br/>ContextObject · ML_SAMPLES_SYNC · ML_RESET<br/>MODEL_UPDATE · FRIDAY_CARD" ==> GATE
    WSM == "WS /ws/voice (X-Friday-Signature)" ==> GATE
    BG == "WS /ws/laptop (Origin pinned)" ==> GATE

    GATE --> MAIN
    BG <--> CS
    MAIN --> ORC & MLH & SQL & CHR & CRS & OLL & WHI
    ORC --> SQL & CHR & OLL
```

### Layer 1 — Signal capture & Privacy Guard (Android)
- **Privacy Sanitizer (`FRIDAYNotificationListener`)**: Banking/authenticator/medical packages are suppressed locally (`[Private Notification]`); OTPs and verification pins are redacted; raw notification body text stays on-device while only metadata is streamed.
- **Browser Privacy & App Context (`FRIDAYAccessibilityService`)**: Tracks switching cadence, typing inter-keystroke cadence, and non-incognito domain continuity while ignoring password fields and sensitive apps.
- **Personal Baseline Engine & Encrypted Local DB**: SQLite stores personal rolling Welford baselines (`μ`, `σ`) and AES-256-GCM (`AndroidKeyStore`, with PBKDF2 migration support) encrypted offline event buffers.
- **Health Connect & Battery Modes (`Ghost`, `Aware`, `Active`)**: Adapts polling/inference windows (120s / 60s / 30s) and disables heavy accessibility sensors under Ghost mode.

### Layer 2 — Intelligence & Security (FastAPI Compute Hub)
- **Deterministic Agent Orchestration (`Orchestrator`)**: Routes `ContextObject` frames through `EmotionAgent`, `MemoryAgent`, `TaskAgent`, `ContextAgent`, `WellbeingAgent`, `BurnoutAgent`, `NotifAgent`, and `DecisionAgent`.
- **Privacy & Integrity Controls**: Dedicated owner-only Fernet key encryption (`SQLiteStore`), HMAC-SHA256 canonical JSON frame signing (`ENFORCE_HMAC`), strict loopback/Host-validated local endpoints (`/api/my-data`, `/api/logs`, `/api/status`), bounded `/ws/voice` & `/api/transcribe` auth/size guards, and `DELETE /api/my-data` with WAL checkpoint + `VACUUM` + key rotation.

### Layer 3 — Cross-Device Experience (Chrome Extension)
- **Manifest V3 + Shadow DOM**: Isolates all sidebar and notification styling in a closed `shadowRoot`, synchronizes `MEDIA_HANDOFF`, `PAGE_HANDOFF`, `PENDING_HANDOFF`, and Focus Shield across active tabs via MV3 alarms keepalive, strips sensitive hosts and query tokens from continuity links, and validates all outbound URL schemes (`http`/`https`).

## Attribution

Built using open-source technologies:
* **FastAPI & Uvicorn** — async Python hub & WebSocket runtime
* **ChromaDB & SQLite** — local encrypted state & semantic memory
* **Ollama** — local LLM serving
* **whisper.cpp** — local C++ audio transcription
* **Jetpack Compose & Health Connect** — modern Android UI and physiological signals

## License

Apache License 2.0 — see [LICENSE](./LICENSE) for details.
