# FRIDAY Technical Documentation
## 1. Project Overview
FRIDAY (Focus, Resilience, Intelligence, Decision & Assistance for You) is a privacy-first multi-agent AI wellbeing assistant designed to help users manage cognitive overload, stress, and burnout. Unlike traditional assistants that rely solely on user commands, FRIDAY continuously analyzes behavioral and contextual signals such as notification activity, app switching patterns, screen usage, and historical interactions to provide proactive, context-aware support.

The system combines specialized AI agents for emotion analysis, memory retrieval, context understanding, burnout prediction, and decision-making. By leveraging local memory storage, on-device reasoning, and adaptive response scoring, FRIDAY delivers personalized interventions while maintaining user privacy and minimizing unnecessary interruptions.

## 2.System Architecture

![alt text](../images/image6.png)

## 3.Core Technical Innovation
Instead of relying on a single LLM prompt, FRIDAY decomposes reasoning into specialized agents.



![alt text](../images/image7.png)

## 4.Emotion Detection Engine

The Emotion Agent estimates a real-time stress score using behavioral signals collected from the device.

### Inputs are taken from :
1. App Switching Frequency
2. Notification Volume
3. Typing Cadence
4. Typographical Error Rate
5. Screen-On Duration
6. On-Device Stress Model Output

### Weighted Stress Formula:
Stress Score = 0.20 × App Switches + 0.20 × Notifications + 0.20 × Typo Rate + 0.15 × Typing Cadence + 0.15 × Screen Time + 0.10 × On-Device Model

### 4.1 Personal Baseline & Contextual Ambiguity Engine
Rather than relying solely on global static thresholds, FRIDAY continuously computes the user's personal baseline using **Welford's Algorithm**:
- **Rolling Mean ($\mu$) and Variance ($M2$) in $O(1)$ Space**:
  $$\mu_k = \mu_{k-1} + \frac{x_k - \mu_{k-1}}{k}, \quad M2_k = M2_{k-1} + (x_k - \mu_{k-1})(x_k - \mu_k), \quad \sigma_k = \sqrt{\frac{M2_k}{k-1}}$$
- **Z-Score Deviation Evaluation**:
  $$Z = \frac{x - \mu}{\sigma}$$
  Stress elevation is triggered only when metrics deviate significantly from personal baselines ($Z > +1.0$), eliminating false alarms for naturally fast typists or frequent app switchers.
- **Contextual Ambiguity (Flow State Detection)**:
  When active in `DEVELOPMENT` or `PRODUCTIVITY` categories with low external interruptions, rapid switching is classified as `FLOW_STATE`, preventing erroneous stress alerts.

### 4.2 Privacy Sanitizer Guard
- **Sensitive App Suppression**: Banking, UPI, 2FA authenticators, and medical notifications are completely suppressed (`[Private Notification]`).
- **OTP / Pin Redaction**: 4-8 digit security codes across all notifications are replaced with `[REDACTED_SECURITY_CODE]`.
- **Domain-Only Web Trimming**: All paths, session tokens, and query parameters are stripped; address bar searches are suppressed to protect user privacy.

![alt text](../images/image8.png)

## 5.Context Awareness Engine
The Context Agent enriches raw sensor information.

### Context Signals:
1. Location
2. Time of Day
3. Battery Status
4. Charging State
5. Device Usage Pattern
6. Active Domain Category (`DEVELOPMENT`, `PRODUCTIVITY`, `COMMUNICATION`, etc.)

![alt text](../images/image9.png)

## 6. Semantic Memory System
### Long-Term Memory Architecture

FRIDAY stores significant user episodes in a local ChromaDB vector database.

![alt text](../images/image10.png)

This allows FRIDAY to remember similar past situations and adapt recommendations accordingly.

## 7. Burnout Prediction Framework

The Burnout Agent predicts long-term fatigue risk.

### Inputs:
1. Historical Stress Logs
2. Screen Usage
3. Notification Load
4. App Switching Frequency (via `UsageStatsManager`)
5. Recovery Indicators

### Formula:
Burnout Score =0.40 × Sustained Stress+0.35 × Workload+0.15 × Social Pressure+0.10 × Recovery

![alt text](../images/image11.png)

## 8. Wellbeing Monitoring

The Wellbeing Agent performs longitudinal emotional analysis.

1. Detection Capabilities
2. Sustained High Stress
3. Self-Critical Language
4. Burnout Signals
5. Crisis Indicators

![alt text](../images/image12.png)

## 9. Decision Intelligence Layer

The Decision Agent is responsible for choosing the most useful intervention.

### Candidate responses are collected from:

1. Task Agent
2. Emotion Agent
3. Memory Agent
4. Notification Agent
5. LLM Generator
6. Candidate Evaluation

Each candidate is scored using:

### Formula:
Response Score = (E × 0.30) + (T × 0.25) + (M × 0.20) + (Q × 0.10) + (P × 0.15)

Where E = Emotional Relevance, T = Timing Context, M = Memory Alignment, Q = Action Quality, P = 100 − Intrusiveness. Weights are adjusted via RLHF and renormalized every 10 interactions.

## 10. Privacy & Security

FRIDAY is designed around privacy-first principles.

Local Components:

1. SQLite Database
2. ChromaDB Memory Store
3. Stress Detection Engine
4. Decision Engine

Privacy Features:

1. No cloud storage of personal data
2. Local memory retrieval
3. Offline operation
4. Device-side behavioral analysis
5. AccessibilityService uses ViewID-only lookups (browser URL bars, YouTube titles) — no recursive UI tree traversal
6. App usage tracked via system `UsageStatsManager` API
7. Thread-safe backend state with `asyncio.Lock()` guarded `ConnectionManager`

## 11. Performance Metrics

![alt text](../images/image13.jpeg)

## 12.AI Models & Datasets
Burnout Prediction Model<br>
Base Architecture: RoBERTa + LoRA Fine-Tuning<br>
Purpose: Burnout risk classification and wellbeing signal detection<br>
Model: https://huggingface.co/Rabbit-bot/FRIDAY-roberta-burnout-lora<br>
Training Dataset: https://huggingface.co/datasets/Rabbit-bot/burnout-telemetry<br>

## 13.On-Device AI Infrastructure
FRIDAY uses an on-device language model for offline reasoning and response generation.<br>

Model: https://huggingface.co/microsoft/Phi-3-mini-4k-instruct-onnx

## 14.Voice Processing Pipeline
Speech-to-Text Engine<br>
Voice interactions are processed locally using Whisper.cpp.<br>
Framework: https://github.com/ggml-org/whisper.cpp

## 15. Future Enhancements
Samsung Ecosystem Integration<br>
Galaxy Watch Integration<br>

FRIDAY can incorporate physiological signals from Galaxy Watch devices, including:

1. Heart Rate Variability (HRV)
2. Resting Heart Rate
3. Sleep Quality
4. Physical Activity
5. Stress Measurements

This would allow FRIDAY to combine behavioral and physiological indicators for more accurate wellbeing assessment.

### Samsung Health Integration

Future versions can leverage Samsung Health APIs to analyze:

1. Daily activity levels
2. Sleep patterns
3. Recovery metrics
4. Exercise consistency


