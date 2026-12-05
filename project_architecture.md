# FRIDAY: Project Architecture

These diagrams show the code as it is in the working tree on branch `fix/critical-bugs`. They include the changes from 2026-12-05: the hub secret, the default-secret gate, and the unified stress bands. They do not describe the README pitch or the `CHANGES.md` local-first branch.

**Colour key**
- 🟥 **Red:** open security gaps that were accepted for the trusted-LAN demo.
- 🟩 **Green:** changes made today.

## 1. System topology

```mermaid
flowchart LR
    subgraph PHONE["📱 Android node: com.friday.node"]
        direction TB
        UI["MainActivity + MainScreens<br/>Compose UI"]
        SET["Settings › Hub secret<br/>(new)"]
        ONB["Onboarding<br/>Screen / ViewModel / PermissionHandler"]
        FGS["FRIDAYForegroundService<br/>context push loop 30/60/120 s"]
        NL["FRIDAYNotificationListener"]
        ACC["FRIDAYAccessibilityService<br/>page + media tracking"]
        COB["ContextObjectBuilder"]
        CRY["CryptoUtils<br/>AES-GCM at rest · HMAC signing"]
        WSM["WebSocketManager<br/>OkHttp · offline cache flush"]
        VAM["VoiceAssistantManager<br/>MediaRecorder"]
        DM["DiscoveryManager<br/>mDNS _friday-hub._tcp"]
        LFE["LocalFallbackEngine<br/>Welford baselines → features"]
        MLA["ml/ StressModel · ModelStore<br/>on-device logistic model + SGD (new)"]
        MLDB[("ml_samples · ml_models<br/>DB v4 (new)")]
        CD["CrisisDetector"]
        ROOM[("RoomDatabase<br/>friday_local.db")]
        PREF[("SharedPreferences<br/>friday_settings")]
        HK["HealthKitManager<br/>Health Connect"]
    end

    subgraph HUB["💻 Python hub: FastAPI 0.0.0.0:8000"]
        direction TB
        GATE{"Auth gate<br/>loopback · Host · Origin<br/>default-secret refusal (new)"}
        MAIN["main.py<br/>routes · WS handlers · ConnectionManager"]
        ORC["Orchestrator<br/>lazy agent chain + scoring"]
        MLH["ml/ features · train · store<br/>same model + numpy retrain (new)"]
        SQL[("SQLiteStore<br/>Fernet-encrypted · WAL")]
        CHR[("ChromaStore<br/>memories")]
        CRS["crisis.py"]
        ZC["zeroconf announce"]
        ENV[/".env<br/>FRIDAY_HMAC_SECRET · ENFORCE_HMAC=true"/]
    end

    SPEC[/"src/shared/friday_model_spec.json<br/>features · bands · default weights"/]

    subgraph EXT["🌐 Chrome MV3 extension: src/laptop"]
        BG["background.js<br/>service worker · alarms keepalive"]
        CS["content.js<br/>Shadow DOM sidebar · Focus Shield"]
    end

    subgraph LOCAL["Local processes"]
        OLL["Ollama<br/>llama3.1:8b / phi3:mini"]
        WHI["whisper.cpp + ffmpeg"]
    end

    SET -- "setHubHmacSecret" --> PREF
    PREF -- "getHubHmacSecret" --> CRY
    FGS --> COB --> CRY --> WSM
    NL --> FGS
    ACC --> WSM
    UI --> VAM
    FGS --> LFE --> CD
    LFE --> MLA --> MLDB
    SPEC -. "bundled" .-> MLA
    SPEC -. "loaded" .-> MLH
    MAIN --> MLH
    FGS --> HK
    WSM <--> ROOM
    ZC -. "mDNS advert" .-> DM
    DM -- "ws://ip:port" --> WSM
    ENV --> GATE

    WSM == "ws /ws/android<br/>signed ContextObject · ML_SAMPLES_SYNC<br/>· ML_RESET<br/>⇐ ML_SAMPLES_ACK · MODEL_UPDATE · ML_RESET_ACK" ==> GATE
    VAM == "ws /ws/voice<br/>X-Friday-Signature" ==> GATE
    BG == "ws /ws/laptop<br/>Origin pinned" ==> GATE
    GATE --> MAIN
    BG <-- "tabs.sendMessage" --> CS

    MAIN --> ORC
    MAIN --> SQL & CHR & CRS
    ORC --> SQL & CHR & OLL
    MAIN --> OLL & WHI

    classDef new fill:#dcfce7,stroke:#15803d,color:#000
    classDef risk fill:#fde2e2,stroke:#c0392b,color:#000
    class SET,GATE,ENV,MLA,MLDB,MLH,SPEC new
    class DM risk
```

## 2. Hub secret: how a phone gets authorized

```mermaid
sequenceDiagram
    autonumber
    actor U as User
    participant HUB as Hub (.env)
    participant APP as Android Settings
    participant CRY as CryptoUtils
    participant WS as /ws/android gate

    U->>HUB: set FRIDAY_HMAC_SECRET (token_hex 24)
    Note over HUB: empty or default secret ⇒<br/>loopback-only mode, warning logged
    U->>APP: paste the same secret, tap Save
    APP->>CRY: setHubHmacSecret() (min 16 chars)
    APP->>WS: reconnect
    alt hub secret is still the default AND client is on the LAN
        WS-->>APP: {"error":"hub_secret_not_configured"} + close 1008
    else secret configured
        WS-->>APP: LAPTOP_STATUS (timestamp = hub clock)
        Note over APP: clock offset learned; cache flush + ML sync start only now
        CRY->>WS: every frame: hmac_signature + sig_ts (≤ 300 s old, ≤ 30 s ahead, never reused)
        WS->>WS: verify_hmac (ENFORCE_HMAC=true)
        WS-->>APP: LAPTOP_STATUS, FRIDAY_CARD …
        APP->>WS: ML_SAMPLES_SYNC (labelled windows, ≤ 200)
        WS-->>APP: ML_SAMPLES_ACK (ids stored)
        WS-->>APP: MODEL_UPDATE (signed; ≥ 20 labels, ≥ 5 new)
        Note over APP: accept only if not worse on hub holdout + newer labels
        APP->>WS: ML_RESET (after "Reset model"; retried until acknowledged)
        WS-->>APP: ML_RESET_ACK (only after the device's data is deleted)
    end
```

## 3. Hub HTTP and WebSocket surface (`main.py`)

```mermaid
flowchart TB
    subgraph G["Guards"]
        G1["_is_local_connection<br/>loopback IP + Host header + no proxy headers"]
        G2["_is_allowed_ws_origin<br/>FRIDAY_EXTENSION_ID"]
        G3["_verify_auth_headers<br/>ts ±300 s · refuses LAN if default secret"]
        G4["frame HMAC<br/>ENFORCE_HMAC (default on)"]
        G5["10 MB limit · 60 s timeout"]
        G6["DEBUG flag"]
    end

    H1["GET /health"]
    H2["GET /api/status · /api/logs · /api/telemetry"]
    H3["GET · DELETE /api/my-data<br/>drain _bg_tasks · WAL TRUNCATE · VACUUM · key rotation"]
    H4["POST /api/onboarding/complete"]
    H5["POST /api/handoff/simulate_disconnect"]
    H6["POST /api/transcribe"]
    W1["WS /ws/android"]
    W2["WS /ws/laptop"]
    W3["WS /ws/voice"]

    G1 --> H2 & H3
    G1 -->|or| G3
    G3 --> H4
    G1 --> G6 --> H5
    G1 -->|or| G3 --> G5 --> H6 & W3
    G3 --> G4 --> W1
    G2 --> W2

    classDef new fill:#dcfce7,stroke:#15803d,color:#000
    class G3,G4 new
```

## 4. Orchestrator agent chain

```mermaid
flowchart LR
    IN["ContextObject<br/>sensor_data + user_state"] --> NULL["as_float / as_int<br/>null-safe coercion"]
    NULL --> DET{"condition<br/>notification_overload ·<br/>high_stress ≥ 65 · burnout ≥ 80"}
    DET --> E["EmotionAgent<br/>cadence in ms"]
    E -- "stress_score propagated mid-chain" --> M["MemoryAgent<br/>Chroma query"]
    M --> T["TaskAgent"] --> W["WellbeingAgent<br/>crisis check"] --> D["DecisionAgent<br/>Ollama candidates"]
    D --> A["_assemble<br/>ScoringWeights · SCORE_THRESHOLD 40"]
    A --> OUT["FRIDAY_CARD / handoff"]
    A --> BG["_bg_tasks → _store_memory"]
    E -.-> B["BurnoutAgent"] & C["ContextAgent"] & N["NotifAgent"]
```

## 5. Cross-device handoff

```mermaid
sequenceDiagram
    autonumber
    participant ACC as Android AccessibilityService
    participant WSM as WebSocketManager
    participant HUB as Hub
    participant BG as background.js
    participant CS as content.js

    ACC->>WSM: AMBIENT_CONTEXT_UPDATE (page / media)
    WSM->>HUB: signed frame on /ws/android
    HUB->>HUB: verify HMAC · store last_phone_page/media
    Note over HUB: phone disconnects
    HUB->>BG: PENDING_HANDOFF / PAGE_HANDOFF / MEDIA_HANDOFF<br/>(_target_laptops falls back to all laptops)
    BG->>CS: broadcast to tabs
    CS->>BG: HANDOFF_ITEM_RESTORED / DISMISSED / IGNORED
    BG->>HUB: forward → handoff_states RESOLVED
    CS->>BG: LAPTOP_PAGE_UPDATE (sensitive hosts + query stripped)
    BG->>HUB: /ws/laptop
    HUB->>WSM: SHOW_CONTINUITY / LAPTOP_STATUS
```

## 6. Stress bands (unified 2026-12-05)

```mermaid
flowchart LR
    S1["Android StressModel<br/>on-device, always available"] --> BANDS
    S3["Hub BurnoutAgent<br/>separate burnout scale"] -.-> BUR["burnout ≥ 80"]
    BANDS{"score"} -->|"≥ 75"| CRIT["Critical Overload<br/>Android alert"]
    BANDS -->|"≥ 65"| SHIELD["Focus Shield<br/>extension desaturate · High Load"]
    BANDS -->|"≥ 50"| ELEV["Elevated"]
    BANDS -->|"< 50"| OK["Stable / Balanced"]

    classDef new fill:#dcfce7,stroke:#15803d,color:#000
    class BANDS new
```

## 7. Remaining open items

```mermaid
flowchart LR
    subgraph ACCEPT["Accepted for trusted-LAN demo"]
        R1["Cleartext ws:// app-wide"]
        R2["mDNS: phone trusts any hub"]
        R3["_target_laptops broadcast"]
    end
    subgraph TODO["Still to do"]
        T1["A4–A7: rewrite ISSUES.md · CHANGES.md banner"]
        T2["A11: fail release without keystore · ProGuard rules · lint in CI"]
        T3["A12: Health Connect gating · usage-stats intent"]
        T4["A13: agent tests · canonical-JSON parity"]
        T5["A16: device QA Android 13/14"]
    end
    classDef risk fill:#fde2e2,stroke:#c0392b,color:#000
    class R1,R2,R3 risk
```
