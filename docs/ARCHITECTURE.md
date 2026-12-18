# Kiến trúc — LiveVoice v2

Cập nhật: 2026-11-25 · Branch: `voice-plugin-v2`

## 1. Sơ đồ dự án (kiến trúc tổng thể)

```mermaid
flowchart TB
    subgraph PhoneA["ĐIỆN THOẠI A — nơi duy nhất cài đặt"]
        subgraph UI["Lớp UI (Jetpack Compose)"]
            Setup["Setup App<br/>• App Monitor config<br/>• Phòng Lab (mic/loa/sweep/tốc độ/loopback)"]
            Overlay["Plugin Overlay<br/>• Tay nắm cạnh màn hình (kiểu Game Turbo)<br/>• Vuốt mở: ngôn ngữ vào/ra, Start/Stop,<br/>khử ồn, 1 chiều / 2 chiều"]
        end
        subgraph Core["Lớp Core (Foreground Service, type=microphone"]
            Cap["AudioCapture<br/>AudioRecord 16kHz mono"]
            PB["PlaybackCapture<br/>AudioPlaybackCapture (tuỳ app cho phép)"]
            VAD["Silero VAD (ONNX)<br/>phát hiện cụm nói"]
            Play["AudioTrack Player<br/>phát bản dịch"]
            WS["WebSocket Client<br/>+ Adaptive Client"]
            DB[("SQLite<br/>config · session · metrics")]
        end
        subgraph Route["Lớp định tuyến audio"]
            SIP["SIP/WebRTC Client (dự án kiểm soát)<br/>full-duplex, kiểm soát được mic/loa"]
            Ovf["Overlay best-effort<br/>cho app bên thứ ba"]
        end
    end

    subgraph Engine["MÁY CỦA A (engine) — LAN hoặc cloud"]
        API["FastAPI + /ws/session"]
        SM["SessionManager"]
        subgraph Pipe["Pipeline dịch"]
            V2["VAD gate"] --> ASR["ASR<br/>Faster-Whisper (CTranslate2)"]
            ASR --> NMT["NMT<br/>NLLB-200 (distilled)"]
            NMT --> TTS["TTS<br/>Google Cloud TTS / Voice-clone"]
        end
        AC["Adaptive Controller<br/>ngân sách độ trễ/chất lượng"]
        MET[("Metrics store")]
    end

    Setup --> Core
    Overlay --> Core
    Cap --> VAD --> WS
    PB --> WS
    WS <-->|"ws:// (JSON + PCM base64)"| API
    API --> SM --> Pipe
    Pipe --> AC
    Pipe --> MET
    API -->|"tts.chunk (PCM)"| WS
    WS --> Play
    Play --> Route
    Cap --> Route
    Route --> SIP
    Route --> Ovf
    Core --> DB
```

## 2. Deployment / component

```mermaid
flowchart LR
    subgraph A["Bên A"]
        APK["LiveVoice APK<br/>(Kotlin + Compose + AudioRecord + Silero VAD)"]
        ENG["LiveVoice Engine<br/>(FastAPI + Faster-Whisper + NLLB + TTS)"]
        APK <-->|WebSocket LAN| ENG
    end
    subgraph B["Bên B — KHÔNG cài gì"]
        Peer["Điện thoại B / app VoIP"]
    end
    APK <-->|"Audio 2 chiều (SIP/WebRTC hoặc app bên thứ ba)"| Peer
```

## 3. Luồng 1 chiều (B → A: dịch lời bên kia trước khi phát ra loa của A)

```mermaid
sequenceDiagram
    autonumber
    participant B as Bên B
    participant Srv as Service A
    participant Eng as Engine A
    participant Spk as Loa A

    B->>Srv: giọng nói (tới qua thoại / playback capture)
    Srv->>Srv: AudioRecord/AudioPlaybackCapture 16k mono
    Srv->>Srv: Silero VAD → cụm nói
    Srv->>Eng: audio.frame (PCM base64, seq)
    Eng->>Eng: ASR (Faster-Whisper)
    Eng->>Eng: NMT (NLLB-200) → tiếng Việt
    Eng->>Eng: TTS → PCM
    Eng-->>Srv: asr.final / mt.final / tts.chunk / metrics
    Srv->>Spk: AudioTrack phát bản dịch
```

## 4. Luồng 2 chiều (vừa dịch bên kia, vừa dịch mình gửi ngược)

```mermaid
sequenceDiagram
    autonumber
    participant B as Bên B
    participant A as A (Service)
    participant Eng as Engine A
    participant Mic as Mic A
    participant Spk as Loa A

    par Lane IN (B → A)
        B->>A: giọng B
        A->>Eng: audio.frame (lane=in)
        Eng-->>A: tts.chunk (lane=in, tiếng của A)
        A->>Spk: phát bản dịch cho A nghe
    and Lane OUT (A → B)
        Mic->>A: giọng A (đã trừ echo tham chiếu loa)
        A->>Eng: audio.frame (lane=out)
        Eng-->>A: tts.chunk (lane=out, tiếng của B)
        A->>B: phát bản dịch cho B nghe
    end
    Note over A,Eng: Adaptive Controller điều tiết<br/>barge-in · turn-taking · ngân sách độ trễ
```

## 5. Sơ đồ Use-Case

```mermaid
flowchart LR
    ActorA(("Người dùng A<br/>(chủ cài đặt)"))
    ActorB(("Người dùng B<br/>(không cài gì)"))
    subgraph LV["LiveVoice"]
        UC1["Cấu hình theo dõi ứng dụng"]
        UC2["Chạy phòng Lab<br/>(mic · loa · tần số · tốc độ · loopback)"]
        UC3["Chọn ngôn ngữ nguồn/đích"]
        UC4["Start / Stop dịch"]
        UC5["Bật/tắt khử ồn"]
        UC6["Chọn chế độ 1 chiều / 2 chiều"]
        UC7["Dịch lời bên đối diện (IN)"]
        UC8["Dịch lời của mình gửi đi (OUT)"]
        UC9["Giữ nguyên giọng nói"]
        UC10["Xem số đo độ trễ / chất lượng"]
        UC11["Nói và nghe bằng tiếng của mình"]
    end
    ActorA --> UC1 & UC2 & UC3 & UC4 & UC5 & UC6 & UC9 & UC10
    ActorA --> UC7 & UC8
    ActorB --> UC11
    UC7 -.->|<<include>>| UC4
    UC8 -.->|<<include>>| UC4
    UC11 -.->|<<include>>| UC7
    UC11 -.->|<<include>>| UC8
```

## 6. Use-Case luồng — vòng đời Plugin Overlay

```mermaid
stateDiagram-v2
    [*] --> Hidden: service chạy nền
    Hidden --> Handle: hiện tay nắm mờ ở cạnh
    Handle --> Expanded: người dùng vuốt mở
    Expanded --> Handle: vuốt thu lại
    Expanded --> Choosing: chạm ngôn ngữ vào/ra
    Choosing --> Expanded: chốt ngôn ngữ
    Expanded --> Idle: Start
    Idle --> Translating: có tiếng nói (VAD)
    Translating --> Idle: hết cụm nói
    Idle --> Stopped: Stop
    Translating --> Stopped: Stop (dừng ngay)
    Stopped --> Idle: Start lại
    Stopped --> Hidden: đóng plugin
```

## 7. Máy trạng thái phiên (engine)

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Ready: session.start
    Ready --> Streaming: audio.frame đầu tiên
    Streaming --> Streaming: asr.partial / asr.final / mt.final / tts.chunk
    Streaming --> Degraded: vượt ngân sách độ trễ
    Degraded --> Streaming: Adaptive hạ cấu hình
    Streaming --> Ready: utterance kết thúc
    Ready --> Closed: session.stop
    Streaming --> Closed: session.stop / error không phục hồi
    Closed --> [*]
```
